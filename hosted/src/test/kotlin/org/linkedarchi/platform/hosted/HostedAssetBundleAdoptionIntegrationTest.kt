package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.linkedarchi.platform.editing.CanonicalModelCodec
import org.linkedarchi.platform.editing.PublishedModelStore
import org.linkedarchi.platform.hosted.HostedTestRuntime.browser
import org.linkedarchi.platform.hosted.HostedTestRuntime.db
import org.linkedarchi.platform.hosted.HostedTestRuntime.mutate
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * A model on the bundled assets takes a metamodel set its workspace published: by a change set that names the
 * set, reviewed and published as any change, after which the version pins the set.
 */
class HostedAssetBundleAdoptionIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    @Tag("hosted-canonical-models")
    fun `a model takes a published metamodel set by a reviewed change on Git and RDF4J`() {
        val codecEntry = Path.of(requiredEnvironment("LINKED_ARCHI_TEST_MODEL_CODEC")).toRealPath()
        val generated = Path.of(requiredEnvironment("LINKED_ARCHI_TEST_STUDIO_FIXTURE"))
        val publication = json.readTree(Files.readAllBytes(generated.resolve("studio-qualification.json"))).required("publication")
        val site = Site(publication.text("tenant"), publication.text("workspace"), publication.text("origin"))
        val namespace = publication.text("namespace")
        val terms = Terms(publication.text("manifestIri"), publication.text("typeIri"), publication.text("fieldIri"),
            publication.text("hoursIri"))
        fun documents(folder: String) = publication.required("documents").values().map {
            Document(it.text("iri"), it.text("name"), Files.readString(generated.resolve(folder).resolve(it.text("name"))))
        }
        val set = documents("published")
        // The next revision of the set, under the same address: it relabels a field and adds another.
        val revision = documents(publication.required("revisions").text("later"))
        // The same extension under a later version of this workspace's address, and under the other workspace's.
        val later = set.map { it.under(namespace, "${site.root}operations/1.0.1/") }
        val neighbouring = set.map { it.under(namespace, "${site.origin}/meta/${site.tenant}/other/operations/1.0.0/") }
        val rdf4j = HostedRdf4jTestEndpoint(requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_SERVER"),
            requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_REPOSITORY"))
        val gitRoot = Files.createDirectory(temporary.resolve("git"))
        val bundles = Files.createDirectory(temporary.resolve("bundles"))
        val models = provision(gitRoot, rdf4j, codecEntry, site)

        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer, "--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.rdf4j.server=${rdf4j.server}",
                    "--linked-archi.models.rdf4j.repository=${rdf4j.repository}", "--linked-archi.models.codec=$codecEntry",
                    "--linked-archi.models.bundle-directory=$bundles", "--linked-archi.web.public-origin=${site.origin}").use { app ->
                    seed(postgres, issuer.issuerUri, site, models)
                    Actors(app, issuer, listOf("admin", "curator", "editor", "scoped-editor", "viewer", "outsider", NEIGHBOUR)).use { actors ->
                        val bundle = actors["admin"].post(201, site.sets, body(set))
                        val revised = actors["admin"].post(201, site.sets, body(revision))
                        assertEquals(listOf(1, 2), listOf(bundle, revised).map { it.required("revision").asInt() })
                        val second = actors["admin"].post(201, site.sets, body(later))
                        val other = actors[NEIGHBOUR].post(201, site.otherSets, body(neighbouring))
                        assertEquals(4, listOf(bundle, revised, second, other).map { it.text("id") }.toSet().size)
                        verifyMemberReads(app, actors, site, bundle, other, set, bundles)

                        for (model in models) {
                            verifyWhoAdopts(actors, model)
                            verifyRefusals(actors, model, terms, bundle, other)
                            // A branch from before the adoption, with a change of its own.
                            val earlier = actors["editor"].post(201, model.branches, mapOf("name" to "earlier", "fromVersion" to model.seed)).text("id")
                            val earlierHead = publish(actors, model, actors["editor"].post(201, model.changes(earlier),
                                change(model.seed, label("web-shop", "Web shop"), label("web-shop", "Web storefront")))).text("id")

                            val adoption = adopt(actors, postgres, issuer.issuerUri, model, terms, bundle, bundles)
                            verifyCodecRules(actors, codecEntry, bundles, model, bundle, adoption.version)
                            val head = verifyAdoptedModel(actors, model, terms, bundle, second, set, adoption.version)
                            verifyMerges(actors, model, bundle, earlier, earlierHead, head)
                            verifyAudit(postgres, model, bundle, second, other, adoption)
                            verifyRecovery(app, postgres, model, bundle, adoption)
                            verifyRevisionMoves(actors, postgres, model, terms, bundle, revised)
                        }
                    }
                }
            }
        }
    }

    /**
     * A member of the workspace reads a set it published before any version pins it: the index byte for byte,
     * and each document by the SHA-256 the index gives it, from the database.
     */
    private fun verifyMemberReads(app: ConfigurableApplicationContext, actors: Actors, site: Site, bundle: JsonNode, other: JsonNode,
                                  set: List<Document>, bundles: Path) {
        val id = bundle.text("id")
        val stored = Files.readAllBytes(bundles.resolve("$id.json"))
        // The directory is the codec's copy. These routes do not read it, and do not write it.
        for (file in files(bundles)) Files.delete(bundles.resolve(file))
        for (subject in listOf("viewer", "editor", "admin")) {
            val member = actors[subject].browser
            val index = member.expectResponse(200, "${site.sets}/$id")
            assertArrayEquals(stored, index.body())
            assertEquals("application/json", index.headers().firstValue("Content-Type").orElseThrow())
            assertEquals(json.readTree("""{"documents":${bundle.required("documents")}}"""), json.readTree(index.body()))
            for (document in set) {
                val bytes = document.content.toByteArray()
                val answered = member.expectResponse(200, "${site.sets}/$id/documents/${digest(bytes)}", headers = TURTLE)
                assertArrayEquals(bytes, answered.body())
                assertEquals("text/turtle;charset=UTF-8", answered.headers().firstValue("Content-Type").orElseThrow())
            }
        }
        assertEquals(emptyList<Path>(), files(bundles))

        val viewer = actors["viewer"].browser
        val oneDocument = digest(set.first().content.toByteArray())
        val foreignDocument = other.required("documents").values().map { it.text("sha256") }.first { sha -> set.none { digest(it.content.toByteArray()) == sha } }
        for (missing in listOf("${site.sets}/${"0".repeat(64)}", "${site.sets}/${id.uppercase()}", "${site.sets}/la-gram-bundled",
            "${site.sets}/${other.text("id")}", "${site.sets}/$id/documents/${"0".repeat(64)}", "${site.sets}/$id/documents/$foreignDocument",
            "${site.sets}/$id/documents/onto.ttl", "${site.sets}/${other.text("id")}/documents/$foreignDocument"))
            assertEquals("not_found", viewer.expect(404, missing).text("code"), missing)
        // The set is read in the workspace that published it. This administrator is a viewer of the other workspace.
        val admin = actors["admin"].browser
        assertEquals("not_found", admin.expect(404, "${site.otherSets}/$id").text("code"))
        assertEquals("not_found", admin.expect(404, "${site.otherSets}/$id/documents/$oneDocument").text("code"))
        admin.expectResponse(200, "${site.otherSets}/${other.text("id")}")
        // An account that is no member of the workspace, and a reader without one.
        val outsider = actors["outsider"].browser
        assertEquals("not_found", outsider.expect(404, "${site.sets}/$id").text("code"))
        assertEquals("not_found", outsider.expect(404, "${site.sets}/$id/documents/$oneDocument").text("code"))
        browser(app).use { anonymous ->
            anonymous.expect(401, "${site.sets}/$id")
            anonymous.expect(401, "${site.sets}/$id/documents/$oneDocument")
        }
    }

    /** Whoever drafts and writes every graph of the model may submit an adoption. Publishing a set stays the administrator's. */
    private fun verifyWhoAdopts(actors: Actors, model: Model) {
        val flags = listOf("admin", "curator", "editor", "scoped-editor", "viewer").associateWith { subject ->
            val sets = actors[subject].browser.expect(200, model.access).required("assetBundles")
            assertEquals(setOf("publish", "adopt"), sets.propertyNames().toSet())
            sets.required("publish").asBoolean() to sets.required("adopt").asBoolean()
        }
        assertEquals(mapOf("admin" to (true to true), "curator" to (false to true), "editor" to (false to true),
            "scoped-editor" to (false to false), "viewer" to (false to false)), flags)
    }

    /** A request that is not an adoption this model may make. None of them leaves a review. */
    private fun verifyRefusals(actors: Actors, model: Model, terms: Terms, bundle: JsonNode, other: JsonNode) {
        val editor = actors["editor"]
        val changes = model.changes(model.main)
        val adoption = declares(terms.manifest) + supported(terms)
        val id = bundle.text("id")
        val pin = bundle.text("sha256")

        // A set is named by the identifier and the pin its publication answered, and by nothing else.
        for (malformed in listOf<Any>(id, listOf(id, pin), mapOf("id" to id), mapOf("sha256" to pin),
            mapOf("id" to id, "sha256" to pin, "namespace" to bundle.text("namespace")), mapOf("id" to "la-gram-bundled", "sha256" to pin),
            mapOf("id" to id.uppercase(), "sha256" to pin), mapOf("id" to id, "sha256" to "pin"), mapOf("id" to 7, "sha256" to pin)))
            editor.error(422, "invalid_change_set", changes, change(model.seed, "", adoption) + ("assetBundle" to malformed))

        // A set of the model's own workspace, with the pin the platform recorded for it.
        for (unpublished in listOf(mapOf("id" to "0".repeat(64), "sha256" to pin), mapOf("id" to id, "sha256" to "0".repeat(64)), pinOf(other))) {
            val refused = editor.post(422, changes, change(model.seed, "", adoption) + ("assetBundle" to unpublished))
            assertEquals("invalid_change_set", refused.text("code"))
            assertTrue(refused.text("message").contains("has not published that metamodel set"), refused.text("message"))
        }

        // The change declares what the version declares and the metamodels of the set: the reason is told.
        val rule = "An adoption declares the metamodels the version declares and every metamodel of the set, and no other."
        for ((removed, added) in listOf(
            label("payments", "Payments") to label("payments", "Payment engine"),
            declares(ARCHIMATE4) to adoption,
            "" to adoption + declares(ARCHIMATE32),
        )) {
            val refused = editor.post(422, changes, change(model.seed, removed, added, bundle))
            assertEquals(listOf("validation_failed", rule), listOf(refused.text("code"), refused.text("message")))
        }

        // Only an adoption changes what a model declares.
        val plain = editor.post(422, changes, change(model.seed, "", adoption))
        assertEquals(listOf("validation_failed", "The edit could not be validated against the pinned model."),
            listOf(plain.text("code"), plain.text("message")))

        // A set decides how every graph is read: an account that writes part of the model does not adopt one.
        actors["scoped-editor"].error(403, "forbidden_graph", changes, change(model.seed, "", "", bundle))
        actors["viewer"].error(403, "forbidden", changes, change(model.seed, "", adoption, bundle))
        actors["outsider"].error(404, "not_found", changes, change(model.seed, "", adoption, bundle))

        assertEquals(0, actors["curator"].browser.expect(200, model.reviews(model.main)).required("reviews").size())
        assertEquals(model.seed, actors["curator"].browser.expect(200, model.branch(model.main)).text("headVersion"))
    }

    /** The adoption is a review like any other, which names the set, and the version published from it pins the set. */
    private fun adopt(actors: Actors, postgres: PostgreSQLContainer, issuer: String, model: Model, terms: Terms, bundle: JsonNode,
                      bundles: Path): Adoption {
        val editor = actors["editor"]
        val curator = actors["curator"]
        val changes = model.changes(model.main)

        // The candidate is checked against the set it adopts: a type of the set without the field the set requires.
        val incomplete = editor.post(201, changes, change(model.seed, "",
            declares(terms.manifest) + statement("semantic", "payments", RDF_TYPE, "<${terms.type}>"), bundle))
        assertEquals("blocked", incomplete.text("state"))
        assertEquals(pinOf(bundle), json.convertValue(incomplete.required("assetBundle"), Map::class.java))
        assertTrue(incomplete.required("findings").values().any { it.text("message").contains("supportTier") }, incomplete.toString())
        assertFalse(incomplete.has("candidateSha256"))

        val review = editor.post(201, changes, change(model.seed, "", declares(terms.manifest) + supported(terms), bundle) +
            ("message" to "Adopt service operations"))
        assertEquals(listOf("ready", "workspace", "Adopt service operations"), listOf("state", "origin", "message").map { review.text(it) })
        assertEquals(pinOf(bundle), json.convertValue(review.required("assetBundle"), Map::class.java))
        // The codec read the set from the directory: its files were put there for it.
        assertTrue(files(bundles).containsAll(bundleFiles(bundle)), files(bundles).toString())
        // The stored review names the set, for the reviewer who publishes it.
        assertEquals(review, curator.browser.expect(200, model.review(review.text("id"))))

        // Whoever publishes an adoption writes every graph, as whoever submits it does.
        val scope = "UPDATE hosted_model_graph_grants SET write_roles = ?::text[] WHERE tenant_id = ? AND model_id = ? AND issuer = ? AND subject = 'curator'"
        db(postgres).use { mutate(it, scope, "{model,semantic}", model.tenant, model.id, issuer) }
        curator.error(403, "forbidden_graph", model.publish(review.text("id")), publishBody(review))
        db(postgres).use { mutate(it, scope, "{model,semantic,views,provenance}", model.tenant, model.id, issuer) }
        editor.error(403, "forbidden", model.publish(review.text("id")), publishBody(review))

        val version = curator.post(201, model.publish(review.text("id")), publishBody(review))
        assertEquals(pinOf(bundle), json.convertValue(version.required("assetBundle"), Map::class.java))
        assertEquals(listOf(model.seed), version.required("parents").values().map { it.asString() })
        assertEquals(version.text("id"), curator.browser.expect(200, model.branch(model.main)).text("headVersion"))
        // The version it was made from keeps the pin it had.
        assertEquals("la-gram-bundled", curator.browser.expect(200, model.version(model.seed)).required("assetBundle").text("id"))
        return Adoption(review.text("id"), incomplete.text("id"), version.text("id"))
    }

    /**
     * What the codec itself requires of an adoption. The service asks for one only of a version on the bundled
     * assets, so no request reaches these refusals: the codec is asked as the service asks it.
     */
    private fun verifyCodecRules(actors: Actors, codecEntry: Path, bundles: Path, model: Model, bundle: JsonNode, adopted: String) {
        val viewer = actors["viewer"].browser
        val before = viewer.expectResponse(200, model.rdf(model.seed), headers = TRIG).body().decodeToString()
        val after = viewer.expectResponse(200, model.rdf(adopted), headers = TRIG).body().decodeToString()
        val request = mapOf("input" to "input.trig", "output" to "output.trig", "inputFormat" to "trig", "outputFormat" to "trig",
            "bundleId" to bundle.text("id"), "bundleDirectory" to bundles.toString(), "expectedBundleSha256" to bundle.text("sha256"),
            "validate" to true, "reportValidation" to true, "baseline" to "baseline.trig", "adoption" to true)
        fun refusal(asked: Map<String, Any>, input: String, baseline: String): String {
            val work = Files.createTempDirectory(temporary, "codec")
            Files.writeString(work.resolve("input.trig"), input)
            Files.writeString(work.resolve("baseline.trig"), baseline)
            Files.writeString(work.resolve("request.json"), json.writeValueAsString(asked))
            val process = ProcessBuilder("node", codecEntry.toString(), "request.json").directory(work.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start()
            process.outputStream.close()
            val answer = process.inputStream.use { it.readAllBytes() }.decodeToString()
            assertTrue(process.waitFor(45, TimeUnit.SECONDS))
            assertEquals(2, process.exitValue(), answer)
            assertFalse(Files.exists(work.resolve("output.trig")))
            return json.readTree(answer).text("error")
        }

        // The request the service made for this adoption is one the codec takes: what follows differs from it in one thing.
        assertEquals("An adoption declares the metamodels the version declares and every metamodel of the set, and no other.",
            refusal(request, before, before))
        // A version that declares a metamodel of the set is on the set: the codec adopts nothing for it.
        assertEquals("The model declares a metamodel of this set already.", refusal(request, after, after))
        // The version an adoption changes is a version of the same model.
        val another = before.replace(SHOP, "https://example.org/acme/store/")
        assertTrue(another != before)
        assertEquals("An adoption must keep the published model and name a sealed metamodel bundle.", refusal(request, after, another))
        // An adoption names the set and the version: the bundled assets are no set to adopt.
        val incomplete = "An adoption names a sealed metamodel bundle and the version it changes."
        assertEquals(incomplete, refusal(request - "baseline", after, before))
        assertEquals(incomplete, refusal(request + ("bundleId" to "la-gram-bundled") - "expectedBundleSha256", after, before))
        assertEquals(incomplete, refusal(request + ("adoption" to "true"), after, before))
    }

    /** After the adoption the set is the model's metamodel: its bundle is answered, its shapes hold, and it is taken once. */
    private fun verifyAdoptedModel(actors: Actors, model: Model, terms: Terms, bundle: JsonNode, second: JsonNode, set: List<Document>,
                                   adopted: String): String {
        val editor = actors["editor"]
        val viewer = actors["viewer"].browser
        val changes = model.changes(model.main)

        // Whoever reads the version reads its metamodel, through the routes of any pinned bundle.
        val index = viewer.expectResponse(200, "${model.version(adopted)}/asset-bundle").body()
        assertEquals(json.readTree("""{"documents":${bundle.required("documents")}}"""), json.readTree(index))
        for (document in set) {
            val bytes = document.content.toByteArray()
            assertArrayEquals(bytes, viewer.expectResponse(200, "${model.version(adopted)}/asset-bundle/documents/${digest(bytes)}", headers = TURTLE).body())
        }
        assertTrue(viewer.expectResponse(200, model.rdf(adopted), headers = TRIG).body().decodeToString().contains("ServiceOperations"))

        // A set is taken once: the same one again, and another one.
        editor.error(409, "already_integrated", changes, change(adopted, "", "", bundle))
        val another = editor.post(422, changes, change(adopted, "", "", second))
        assertEquals("invalid_change_set", another.text("code"))
        assertTrue(another.text("message").contains("on a metamodel set already"), another.text("message"))

        // The shapes of the set hold for the changes that follow, and a change keeps what the model declares.
        val required = editor.post(201, changes, change(adopted, statement("semantic", "payments", terms.field, "\"Standard\""), ""))
        assertEquals("blocked", required.text("state"))
        assertTrue(required.required("findings").values().any { it.text("message").contains("supportTier") }, required.toString())
        assertFalse(required.has("assetBundle"))
        editor.error(422, "validation_failed", changes, change(adopted, declares(terms.manifest), ""))

        val renamed = editor.post(201, changes, change(adopted, label("payments", "Payments"), label("payments", "Payment engine")))
        assertEquals("ready", renamed.text("state"))
        assertFalse(renamed.has("assetBundle"))
        val head = publish(actors, model, renamed)
        // A change that adopts nothing keeps the pin of the version it changes.
        assertEquals(pinOf(bundle), json.convertValue(head.required("assetBundle"), Map::class.java))
        val turtle = actors["admin"].browser.expectResponse(200, "${model.version(head.text("id"))}/turtle", headers = TURTLE).body().decodeToString()
        assertTrue(turtle.contains("SupportedApplication") && turtle.contains("Payment engine"))
        return head.text("id")
    }

    /** A branch from before the adoption merges into the branch that adopted. The other way round, the set is adopted first. */
    private fun verifyMerges(actors: Actors, model: Model, bundle: JsonNode, earlier: String, earlierHead: String, head: String) {
        val editor = actors["editor"]
        val backwards = editor.post(409, model.merges(earlier),
            mapOf("sourceBranchId" to model.main, "sourceVersion" to head, "expectedHeadVersion" to earlierHead))
        assertEquals("merge_conflict", backwards.text("code"))
        assertTrue(backwards.text("message").contains("has not adopted"), backwards.text("message"))

        val merge = editor.post(201, model.merges(model.main),
            mapOf("sourceBranchId" to earlier, "sourceVersion" to earlierHead, "expectedHeadVersion" to head))
        assertEquals(listOf("ready", "merge"), listOf(merge.text("state"), merge.text("origin")))
        assertFalse(merge.has("assetBundle"))
        val merged = publish(actors, model, merge)
        assertEquals(listOf(head, earlierHead), merged.required("parents").values().map { it.asString() })
        assertEquals(pinOf(bundle), json.convertValue(merged.required("assetBundle"), Map::class.java))
        val rdf = actors["viewer"].browser.expectResponse(200, model.rdf(merged.text("id")), headers = TRIG).body().decodeToString()
        assertTrue(listOf("ServiceOperations", "Payment engine", "Web storefront").all(rdf::contains))
        // The branch that did not adopt is as it was.
        assertEquals("la-gram-bundled", actors["viewer"].browser.expect(200, model.version(earlierHead)).required("assetBundle").text("id"))
    }

    /** The audit names the set on every entry of a submission that named one, and on the outcome of the publication. */
    private fun verifyAudit(postgres: PostgreSQLContainer, model: Model, bundle: JsonNode, second: JsonNode, other: JsonNode,
                            adoption: Adoption) {
        val events = audit(postgres, model)
        val id = bundle.text("id")
        val submissions = events.filter { it.action == "model.change.submit" }
        // Each attempt is two entries, and both say the same of the set.
        for ((_, attempt) in submissions.groupBy { it.operation }) assertEquals(1, attempt.map { it.assetBundle }.toSet().size, attempt.toString())
        assertEquals(listOf(Triple("editor", "succeeded", id)),
            submissions.filter { it.review == adoption.review }.map { Triple(it.actor, it.outcome, it.assetBundle) })
        assertEquals(listOf(Triple("editor", "blocked", id)),
            submissions.filter { it.review == adoption.blocked }.map { Triple(it.actor, it.outcome, it.assetBundle) })
        // A refused request that named a set says which. One that named none, or no identifier of a set, says nothing.
        val rejected = submissions.filter { it.outcome == "rejected" }.groupingBy { it.assetBundle }.eachCount()
        assertEquals(mapOf(
            // Six values that hold no identifier of a set, and the two changes of a declaration that named no set.
            null to 6 + 2,
            // Three values that hold the identifier and are not a set's name, the other pin, the three changes that
            // break the rule, the two accounts that may not adopt, and the set taken a second time.
            id to 3 + 1 + 3 + 2 + 1,
            "0".repeat(64) to 1, other.text("id") to 1, second.text("id") to 1), rejected)
        assertEquals(setOf(id, null), submissions.filter { it.outcome in setOf("succeeded", "blocked") }.map { it.assetBundle }.toSet())

        val publications = events.filter { it.action == "model.review.publish" }
        assertEquals(listOf(Triple("curator", adoption.version, id)), publications.filter { it.outcome == "succeeded" && it.review == adoption.review }
            .map { Triple(it.actor, it.version, it.assetBundle) })
        // Nothing else was an adoption: not the refused attempts to publish it, and not the changes published after it.
        assertEquals(1, publications.count { it.assetBundle != null })
        assertTrue(publications.count { it.outcome == "succeeded" } >= 4)
        assertTrue(events.filter { it.action !in setOf("model.change.submit", "model.review.publish") }.all { it.assetBundle == null })
    }

    /** A publication whose outcome was not recorded is recovered from the stored version and review, with the set it adopted. */
    private fun verifyRecovery(app: ConfigurableApplicationContext, postgres: PostgreSQLContainer, model: Model, bundle: JsonNode, adoption: Adoption) {
        val live = audit(postgres, model).single { it.action == "model.review.publish" && it.outcome == "succeeded" && it.review == adoption.review }
        db(postgres).use { db ->
            mutate(db, "DELETE FROM audit_events WHERE tenant_id = ? AND operation_id = ?::uuid AND outcome = 'succeeded'", model.tenant, live.operation)
            mutate(db, """INSERT INTO audit_publication_pending (tenant_id, operation_id, audit_id)
                SELECT tenant_id, operation_id, id FROM audit_events WHERE tenant_id = ? AND operation_id = ?::uuid AND outcome = 'started'""",
                model.tenant, live.operation)
        }
        app.getBean(HostedPublicationRecovery::class.java).runBatch()
        val recovered = audit(postgres, model).filter { it.operation == live.operation }
        assertEquals(listOf("started" to null, "recovered" to bundle.text("id")), recovered.map { it.outcome to it.assetBundle })
        assertEquals(live.copy(outcome = "recovered"), recovered.last())
    }

    /**
     * A model on a set moves to another revision of it, later or earlier, by a reviewed change that names the
     * revision: only the pin changes. The revision a version is pinned to decides which terms of the set it uses,
     * and a branch on an earlier revision merges into one on a later revision, not the other way round.
     */
    private fun verifyRevisionMoves(actors: Actors, postgres: PostgreSQLContainer, model: Model, terms: Terms, bundle: JsonNode,
                                    revised: JsonNode) {
        val editor = actors["editor"]
        val viewer = actors["viewer"].browser
        val changes = model.changes(model.main)
        fun pin(node: JsonNode) = json.convertValue(node.required("assetBundle"), Map::class.java)
        val start = viewer.expect(200, model.branch(model.main)).text("headVersion")
        assertEquals(pinOf(bundle), pin(viewer.expect(200, model.version(start))))

        // The field the later revision adds is no term of the revision this version is on.
        val hours = statement("semantic", "payments", terms.hours, "\"Weekdays\"")
        val undefined = "The metamodel set this version is pinned to does not define ${terms.hours}."
        val early = editor.post(201, changes, change(start, "", hours))
        assertEquals("blocked", early.text("state"))
        assertTrue(early.required("findings").values().any { it.text("message") == undefined }, early.toString())

        // A branch that stays on the first revision, with a change of its own.
        val staying = editor.post(201, model.branches, mapOf("name" to "staying", "fromVersion" to start)).text("id")
        val stayingHead = publish(actors, model, editor.post(201, model.changes(staying),
            change(start, label("payments", "Payment engine"), label("payments", "Payment service")))).text("id")

        // The move is a review like any other, by whoever writes every graph.
        actors["scoped-editor"].error(403, "forbidden_graph", changes, change(start, "", "", revised))
        val move = editor.post(201, changes, change(start, "", "", revised) + ("message" to "Take revision 2"))
        assertEquals(listOf("ready", "Take revision 2"), listOf(move.text("state"), move.text("message")))
        assertEquals(pinOf(revised), pin(move))
        val moved = publish(actors, model, move)
        assertEquals(pinOf(revised), pin(moved))
        assertEquals(listOf(start), moved.required("parents").values().map { it.asString() })
        // No statement changed: the version is the one it moved from, on the later revision.
        assertEquals(viewer.expectResponse(200, model.rdf(start), headers = TRIG).body().decodeToString(),
            viewer.expectResponse(200, model.rdf(moved.text("id")), headers = TRIG).body().decodeToString())
        editor.error(409, "already_integrated", changes, change(moved.text("id"), "", "", revised))
        val withHours = publish(actors, model, editor.post(201, changes, change(moved.text("id"), "", hours)))
        assertEquals(pinOf(revised), pin(withHours))

        // A branch on the earlier revision merges into this one. This one merges into it once it has moved too.
        val merge = editor.post(201, model.merges(model.main),
            mapOf("sourceBranchId" to staying, "sourceVersion" to stayingHead, "expectedHeadVersion" to withHours.text("id")))
        assertEquals(listOf("ready", "merge"), listOf(merge.text("state"), merge.text("origin")))
        val merged = publish(actors, model, merge)
        assertEquals(pinOf(revised), pin(merged))
        val ahead = editor.post(409, model.merges(staying),
            mapOf("sourceBranchId" to model.main, "sourceVersion" to merged.text("id"), "expectedHeadVersion" to stayingHead))
        assertEquals("merge_conflict", ahead.text("code"))
        assertTrue(ahead.text("message").contains("later revision of this branch's metamodel set"), ahead.text("message"))
        val caughtUp = publish(actors, model, editor.post(201, model.changes(staying), change(stayingHead, "", "", revised)))
        assertEquals("ready", editor.post(201, model.merges(staying),
            mapOf("sourceBranchId" to model.main, "sourceVersion" to merged.text("id"), "expectedHeadVersion" to caughtUp.text("id"))).text("state"))

        // Back to the first revision: not while the model uses what only the later one defines. The change that stops
        // using it moves back.
        val blocked = editor.post(201, changes, change(merged.text("id"), "", "", bundle))
        assertEquals(listOf("blocked", pinOf(bundle)), listOf(blocked.text("state"), pin(blocked)))
        assertTrue(blocked.required("findings").values().any { it.text("message") == undefined }, blocked.toString())
        val back = publish(actors, model, editor.post(201, changes, change(merged.text("id"), hours, "", bundle)))
        assertEquals(pinOf(bundle), pin(back))
        val turtle = actors["admin"].browser.expectResponse(200, "${model.version(back.text("id"))}/turtle", headers = TURTLE).body().decodeToString()
        assertTrue(turtle.contains("Payment service") && !turtle.contains("Weekdays"), turtle)

        // Each move is recorded as an adoption is: its publication names the revision the version is pinned to.
        val published = audit(postgres, model).filter { it.action == "model.review.publish" && it.outcome == "succeeded" }
        assertEquals(listOf(revised.text("id"), revised.text("id"), bundle.text("id")),
            listOf(moved, caughtUp, back).map { version -> published.single { it.version == version.text("id") }.assetBundle })
    }

    private fun publish(actors: Actors, model: Model, review: JsonNode): JsonNode {
        assertEquals("ready", review.text("state"), review.toString())
        return actors["curator"].post(201, model.publish(review.text("id")), publishBody(review))
    }

    private fun provision(gitRoot: Path, rdf4j: HostedRdf4jTestEndpoint, codecEntry: Path, site: Site): List<Model> {
        val shop = generateSequence(Path.of("").toAbsolutePath(), Path::getParent)
            .map { it.resolve("contracts/qualification/branch-interop/shop.trig") }.first(Files::isRegularFile).let(Files::readString)
        val codec = CanonicalModelCodec(codecEntry)
        return mapOf("git" to PublishedModelStore.git(gitRoot), "rdf4j" to PublishedModelStore.rdf4j(rdf4j.server, rdf4j.repository))
            .map { (backend, store) ->
                store.use {
                    val main = it.provisionNormalized(site.tenant, "adopting-$backend", shop, "trig", codec, "la-gram-bundled")
                    Model(site.tenant, "adopting-$backend", backend, main.getValue("id") as String, main.getValue("headVersion") as String)
                }
            }
    }

    private fun seed(postgres: PostgreSQLContainer, issuer: String, site: Site, models: List<Model>) {
        db(postgres).use { db ->
            db.autoCommit = false
            mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", site.tenant, "Adopted sets")
            for (workspace in listOf(site.workspace, "other"))
                mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", site.tenant, workspace, workspace)
            val membership = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
            val roles = mapOf("admin" to "administrator", "curator" to "curator", "editor" to "editor", "scoped-editor" to "editor",
                "viewer" to "viewer")
            for (subject in roles.keys + "outsider" + NEIGHBOUR) mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
            for ((subject, role) in roles) mutate(db, membership, site.tenant, site.workspace, issuer, subject, role)
            mutate(db, membership, site.tenant, "other", issuer, "admin", "viewer")
            mutate(db, membership, site.tenant, "other", issuer, NEIGHBOUR, "administrator")
            val all = "{model,semantic,views,provenance}"
            for (model in models) {
                mutate(db, """INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
                    VALUES (?, ?, ?, ?, ?, true, true)""", site.tenant, model.id, site.workspace, SHOP + "model", model.backend)
                for ((subject, role) in roles) mutate(db, """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
                    VALUES (?, ?, ?, ?, ?::text[], ?::text[])""", site.tenant, model.id, issuer, subject, all,
                    when { subject == "scoped-editor" -> "{semantic}"; role == "viewer" -> "{}"; else -> all })
            }
            db.commit()
        }
    }

    private fun audit(postgres: PostgreSQLContainer, model: Model): List<AuditEvent> = db(postgres).use { db ->
        db.prepareStatement("""
            SELECT operation_id, action, outcome, actor_subject, branch_id, review_id, version_id,
                   details->>'assetBundle', details->>'reviewPolicy', details->>'mode'
              FROM audit_events WHERE tenant_id = ? AND model_id = ? ORDER BY id
        """.trimIndent()).use { statement ->
            statement.setString(1, model.tenant)
            statement.setString(2, model.id)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(AuditEvent(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4),
                    rows.getString(5), rows.getString(6), rows.getString(7), rows.getString(8), rows.getString(9), rows.getString(10))) }
            }
        }
    }

    private data class AuditEvent(val operation: String, val action: String, val outcome: String, val actor: String, val branch: String?,
                                  val review: String?, val version: String?, val assetBundle: String?, val policy: String?, val mode: String?)

    /** The review that adopted the set, the one the set's shapes blocked, and the version published from the first. */
    private class Adoption(val review: String, val blocked: String, val version: String)

    /** The terms of the set: its manifest, a type, the field its form requires and the field its next revision adds. */
    private class Terms(val manifest: String, val type: String, val field: String, val hours: String)

    private data class Document(val iri: String, val name: String, val content: String) {
        fun entry() = mapOf("iri" to iri, "name" to name, "content" to content)
        fun under(from: String, to: String) = copy(iri = iri.replace(from, to), content = content.replace(from, to))
    }

    private class Site(val tenant: String, val workspace: String, val origin: String) {
        val root = "$origin/meta/$tenant/$workspace/"
        val sets = "/api/v1/tenants/$tenant/workspaces/$workspace/asset-bundles"
        val otherSets = "/api/v1/tenants/$tenant/workspaces/other/asset-bundles"
    }

    private class Model(val tenant: String, val id: String, val backend: String, val main: String, val seed: String) {
        private val path = "/api/v1/tenants/$tenant/models/$id"
        val access = "$path/editing-access"
        val branches = "$path/branches"
        fun branch(id: String) = "$branches/$id"
        fun changes(branch: String) = "$branches/$branch/change-sets"
        fun merges(branch: String) = "$branches/$branch/merges"
        fun reviews(branch: String) = "$branches/$branch/reviews"
        fun version(id: String) = "$path/versions/$id"
        fun rdf(id: String) = "${version(id)}/rdf"
        fun review(id: String) = "$path/reviews/$id"
        fun publish(id: String) = "${review(id)}/publish"
    }

    private class Actors(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, subjects: List<String>) : AutoCloseable {
        private val actors: Map<String, Actor> = subjects.associateWith { subject ->
            val client = browser(app)
            Actor(client, client.login(issuer, subject))
        }
        operator fun get(subject: String): Actor = actors.getValue(subject)
        override fun close() = actors.values.forEach { it.browser.close() }
    }

    private class Actor(val browser: HostedTestBrowser, private val csrf: HostedCsrf) {
        fun post(status: Int, path: String, body: Map<String, Any>): JsonNode =
            browser.expect(status, path, "POST", json.writeValueAsString(body), csrf)
        fun error(status: Int, code: String, path: String, body: Map<String, Any>) =
            assertEquals(code, post(status, path, body).text("code"))
    }

    private companion object {
        /** The account that administers the other workspace of the tenant, and is no member of this one. */
        const val NEIGHBOUR = "git-editor"
        const val SHOP = "https://example.org/acme/shop/"
        const val CORE = "https://meta.linked.archi/core#"
        const val RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type"
        const val LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel"
        const val ARCHIMATE4 = "https://meta.linked.archi/archimate4/metamodel#ArchiMate4"
        const val ARCHIMATE32 = "https://meta.linked.archi/archimate32/metamodel#ArchiMate32"
        val TURTLE = mapOf("Accept" to "text/turtle")
        val TRIG = mapOf("Accept" to "application/trig")
        val json: JsonMapper = JsonMapper.builder().build()

        fun requiredEnvironment(name: String): String = checkNotNull(System.getenv(name)) { "Set $name using scripts/qualify-hosted-models.py" }

        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())

        fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun body(documents: List<Document>): Map<String, Any> = mapOf("public" to true, "documents" to documents.map(Document::entry))

        /** A set as a change set names it: the identifier and the pin its publication answered. */
        fun pinOf(bundle: JsonNode): Map<String, String> = mapOf("id" to bundle.text("id"), "sha256" to bundle.text("sha256"))

        fun statement(role: String, entity: String, predicate: String, obj: String) =
            "<${SHOP}graph/$role> { <$SHOP$entity> <$predicate> $obj . }\n"

        fun label(entity: String, text: String) = statement("semantic", entity, LABEL, "\"$text\"@en")

        /** The statement by which a model declares a metamodel. */
        fun declares(metamodel: String) = statement("model", "model", CORE + "modelConformsToMetamodel", "<$metamodel>")

        /** Payments as a type of the set, with the field the set's shape requires of it. */
        fun supported(terms: Terms) = statement("semantic", "payments", RDF_TYPE, "<${terms.type}>") +
            statement("semantic", "payments", terms.field, "\"Standard\"")

        fun change(base: String, removed: String, added: String, adopt: JsonNode? = null): Map<String, Any> = buildMap {
            put("baseVersion", base)
            put("origin", "workspace")
            put("removed", mapOf("trig" to removed, "sha256" to digest(removed.toByteArray())))
            put("added", mapOf("trig" to added, "sha256" to digest(added.toByteArray())))
            if (adopt != null) put("assetBundle", pinOf(adopt))
        }

        fun publishBody(review: JsonNode): Map<String, Any> =
            mapOf("expectedHeadVersion" to review.text("targetVersion"), "candidateSha256" to review.text("candidateSha256"))

        fun bundleFiles(bundle: JsonNode): List<Path> =
            (listOf("${bundle.text("id")}.json") + bundle.required("documents").values().map { it.text("path") }).map(Path::of).sorted()

        /** The regular files under [directory], relative to it. */
        fun files(directory: Path): List<Path> = Files.walk(directory).use { paths ->
            paths.filter { Files.isRegularFile(it) }.map(directory::relativize).sorted().toList()
        }
    }
}
