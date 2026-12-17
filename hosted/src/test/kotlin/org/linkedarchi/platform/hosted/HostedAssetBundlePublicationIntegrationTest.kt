package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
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

class HostedAssetBundlePublicationIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    @Tag("hosted-canonical-models")
    fun `an administrator publishes a generated metamodel set and the platform keeps and answers it`() {
        val codecEntry = Path.of(requiredEnvironment("LINKED_ARCHI_TEST_MODEL_CODEC")).toRealPath()
        val generated = Path.of(requiredEnvironment("LINKED_ARCHI_TEST_STUDIO_FIXTURE"))
        val fixture = json.readTree(Files.readAllBytes(generated.resolve("studio-qualification.json")))
        val publication = fixture.required("publication")
        val site = Site(publication.text("tenant"), publication.text("workspace"), publication.text("origin"))
        val namespace = publication.text("namespace")
        assertEquals("${site.root}operations/1.0.0/", namespace)
        fun documents(folder: String) = publication.required("documents").values().map {
            Document(it.text("iri"), it.text("name"), Files.readString(generated.resolve(folder).resolve(it.text("name"))))
        }
        val set = documents("published")
        // Later revisions of the set: one the platform takes, and changes it refuses under the same address.
        val revisions = publication.required("revisions").properties().associate { (name, folder) -> name to documents(folder.stringValue()) }
        val later = revisions.getValue("later")
        // Each document but the taxonomy declares a version IRI under its own address: the version of the extension.
        val versions = listOf("1.0.0" to set, "1.1.0" to later).flatMap { (version, documents) ->
            documents.filterNot { it.name.endsWith("-tax.ttl") }.map { "${path(it.iri, site)}/$version" to it.content }
        }.toMap()
        // The same extension at its author's own address: a set this installation does not answer.
        val elsewhere = json.readTree(Files.readAllBytes(generated.resolve("bundles/${fixture.text("bundleId")}.json")))
            .required("documents").values().map {
                Document(it.text("iri"), it.text("path"), Files.readString(generated.resolve("bundles").resolve(it.text("path"))))
            }
        val model = Files.readString(generated.resolve(publication.text("model")))
        val rdf4j = HostedRdf4jTestEndpoint(requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_SERVER"),
            requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_REPOSITORY"))
        val gitRoot = Files.createDirectory(temporary.resolve("git"))
        // The directory the codec reads starts without the set: publishing puts it there.
        val bundles = Files.createDirectory(temporary.resolve("bundles"))
        val settings = arrayOf("--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.rdf4j.server=${rdf4j.server}",
            "--linked-archi.models.rdf4j.repository=${rdf4j.repository}", "--linked-archi.models.codec=$codecEntry",
            "--linked-archi.web.public-origin=${site.origin}")

        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                lateinit var bundle: JsonNode
                lateinit var revised: JsonNode
                lateinit var models: Map<String, String>
                start(postgres, issuer, *settings, "--linked-archi.models.bundle-directory=$bundles").use { app ->
                    seed(postgres, issuer.issuerUri, site)
                    verifyAccess(app, issuer, site, set)
                    browser(app).use { admin ->
                        val csrf = admin.login(issuer, "admin")
                        verifyRefusals(admin, csrf, site, set, elsewhere)
                        assertEquals(0, admin.expect(200, site.sets).required("bundles").size())
                        assertEquals(emptyList<Path>(), files(bundles))
                        assertEquals(listOf(0, 0, 0, 0), stored(postgres))

                        bundle = publish(admin, csrf, site, set, publication, bundles)
                        assertEquals(listOf(5, 1, 5, 4), stored(postgres))
                        // The record names the bundled set the kernel loaded the set beside.
                        val bundledAssets = CanonicalModelCodec(codecEntry).describe().installed
                        fun record(published: JsonNode) = Triple("admin", "succeeded", json.readTree("""
                            {"bundle":"${published.text("id")}","sha256":"${published.text("sha256")}","namespace":"$namespace",
                             "revision":${published.required("revision").asInt()},"bundledAssetsSha256":"$bundledAssets"}
                        """.trimIndent()))
                        assertEquals(listOf(record(bundle)), audit(postgres, site))
                        // The same set again is the same bundle.
                        assertEquals(bundle, admin.expect(200, site.sets, "POST", body(set), csrf))
                        assertEquals(bundle, admin.expect(200, site.sets, "POST", body(set.reversed()), csrf))
                        assertEquals(listOf(5, 1, 5, 4), stored(postgres))
                        assertEquals(1, audit(postgres, site).size)

                        revised = verifyRevisions(admin, csrf, site, set, revisions, bundle, publication, bundles)
                        assertEquals(listOf(10, 2, 10, 8), stored(postgres))
                        assertEquals(listOf(record(bundle), record(revised)), audit(postgres, site))

                        // The installed kernel loads each revision as the database keeps it, and the check changes nothing.
                        assertTrue(admin.expect(200, site.sets).required("check").asBoolean())
                        for (published in listOf(bundle, revised))
                            assertEquals(checked(published, bundledAssets), admin.expect(200, site.check(published), "POST", null, csrf))
                        assertEquals(listOf(10, 2, 10, 8), stored(postgres))
                        assertEquals(listOf(record(bundle), record(revised)), audit(postgres, site))
                    }
                    browser(app).use { viewer ->
                        viewer.login(issuer, "viewer")
                        val listed = viewer.expect(200, site.sets)
                        assertFalse(listed.required("publish").asBoolean())
                        assertFalse(listed.required("check").asBoolean())
                        assertEquals(listOf(bundle, revised), listed.required("bundles").values().toList())
                    }
                    verifyOpenDocuments(app, site, later, versions, namespace)

                    // An operator stores a model on the first revision, as on a bundle of their own: the codec computes the
                    // pin the platform recorded. A later revision changes no model.
                    models = provision(gitRoot, rdf4j, codecEntry, bundles, site, model, bundle)
                    bind(postgres, site, models)
                    verifyModelOnPublishedSet(app, issuer, site, bundle, set, models, bundles)
                }

                // The database is the record: an installation that starts with another directory reads the sets from it.
                val replacement = Files.createDirectory(temporary.resolve("bundles-replaced"))
                start(postgres, issuer, *settings, "--linked-archi.models.bundle-directory=$replacement").use { app ->
                    assertEquals(emptyList<Path>(), files(replacement))
                    verifyOpenDocuments(app, site, later, versions, namespace)
                    browser(app).use { viewer ->
                        viewer.login(issuer, "viewer")
                        assertEquals(listOf(bundle, revised), viewer.expect(200, site.sets).required("bundles").values().toList())
                        for ((id, version) in models) verifySealedCopy(viewer, site, id, version, bundle, set, replacement)
                    }
                    assertEquals(bundleFiles(bundle), files(replacement))
                }
            }
        }
    }

    @Test
    fun `an installation without a public address publishes no set`() {
        val site = Site("acme", "architecture", "https://platform.qualification.example.org")
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer).use { app ->
                    seed(postgres, issuer.issuerUri, site)
                    browser(app).use { admin ->
                        val csrf = admin.login(issuer, "admin")
                        val listed = admin.expect(200, site.sets)
                        assertFalse(listed.required("publish").asBoolean())
                        // Without the codec no set is checked either.
                        assertFalse(listed.required("check").asBoolean())
                        assertFalse(listed.has("namespace"))
                        assertEquals(0, listed.required("bundles").size())
                        val document = Document("${site.root}operations/1.0.0/onto#", "onto.ttl", "# Nothing is read here.\n")
                        assertEquals("unavailable", admin.expect(503, site.sets, "POST", body(listOf(document)), csrf).text("code"))
                        val check = "${site.sets}/${"a".repeat(64)}/check"
                        assertEquals("unavailable", admin.expect(503, check, "POST", null, csrf).text("code"))
                        // The role is asked first: what an installation offers is not told to an account that may not use it.
                        browser(app).use { viewer ->
                            val viewerCsrf = viewer.login(issuer, "viewer")
                            assertEquals("forbidden", viewer.expect(403, site.sets, "POST", body(listOf(document)), viewerCsrf).text("code"))
                            assertEquals("forbidden", viewer.expect(403, check, "POST", null, viewerCsrf).text("code"))
                        }
                    }
                    browser(app).use { anonymous ->
                        anonymous.expectResponse(404, "/meta/${site.tenant}/${site.workspace}/operations/1.0.0/onto", headers = TURTLE)
                        anonymous.expectResponse(404, "/meta/${site.tenant}/${site.workspace}/operations/1.0.0/onto/1.0.0", headers = TURTLE)
                    }
                    assertEquals(listOf(0, 0, 0, 0), stored(postgres))
                }
            }
        }
    }

    /**
     * An administrator asks whether the installed kernel loads each stored set: the set as the database keeps it is
     * loaded as a version on it would be, one set at a time, and nothing changes. A stand-in codec answers as the
     * test says.
     */
    @Test
    fun `an administrator checks each stored set with the installed kernel`() {
        val site = Site("acme", "architecture", "https://platform.qualification.example.org")
        val codec = StandInCodec(Files.createDirectory(temporary.resolve("codec")))
        val bundles = Files.createDirectory(temporary.resolve("bundles"))
        val namespace = "${site.root}operations/1.0.0/"
        val set = listOf("metamodel#Operations", "onto#").map { iri ->
            Document("$namespace$iri", "operations-${iri.substringBefore('#')}.ttl", "<$namespace$iri> a <http://www.w3.org/2002/07/owl#Ontology> .\n")
        }
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer, "--linked-archi.models.codec=${codec.entry}", "--linked-archi.models.bundle-directory=$bundles",
                    "--linked-archi.web.public-origin=${site.origin}").use { app ->
                    seed(postgres, issuer.issuerUri, site)
                    val bundledAssets = CanonicalModelCodec(codec.entry).describe().installed
                    browser(app).use { admin ->
                        val csrf = admin.login(issuer, "admin")
                        val bundle = admin.expect(201, site.sets, "POST", body(set), csrf)
                        val check = site.check(bundle)
                        assertTrue(admin.expect(200, site.sets).required("check").asBoolean())
                        val before = Triple(stored(postgres), events(postgres), files(bundles))
                        assertEquals(checked(bundle, bundledAssets), admin.expect(200, check, "POST", null, csrf))

                        // The kernel's reason, as text, and the bundled set of the kernel that gave it.
                        codec.answer("refuses")
                        assertEquals(checked(bundle, bundledAssets, "The set could not load its metamodel ${namespace}metamodel#Operations."),
                            admin.expect(200, check, "POST", null, csrf))
                        // A kernel that computes another pin reads no version pinned to the set.
                        codec.answer("repins")
                        assertEquals(checked(bundle, bundledAssets, "The installed kernel computes another pin for this set than the one " +
                            "it was stored with, so no version pinned to it can be read."), admin.expect(200, check, "POST", null, csrf))

                        // The database is what is checked: the directory the codec reads versions from is neither read nor written.
                        codec.answer("loads")
                        Files.walk(bundles).use { paths -> paths.filter(Files::isRegularFile).forEach(Files::delete) }
                        assertEquals(checked(bundle, bundledAssets), admin.expect(200, check, "POST", null, csrf))

                        // One set at a time: while a check runs, another check and a publication are told to retry.
                        codec.answer("waits")
                        val running = CompletableFuture.supplyAsync { admin.expect(200, check, "POST", null, csrf) }
                        codec.awaitHeld()
                        for ((path, sent) in listOf(check to null, site.sets to body(set))) {
                            val refused = admin.expect(503, path, "POST", sent, csrf)
                            assertEquals(listOf("unavailable", "Another set is being published or checked. Retry shortly."),
                                listOf(refused.text("code"), refused.text("message")))
                        }
                        codec.release()
                        assertEquals(checked(bundle, bundledAssets), running.get(15, TimeUnit.SECONDS))
                        assertEquals(Triple(before.first, before.second, emptyList<Path>()), Triple(stored(postgres), events(postgres), files(bundles)))

                        // Only a set of this workspace, named by its identifier, and only with the session's CSRF token.
                        admin.expect(403, check, "POST")
                        for (missing in listOf("b".repeat(64), "B".repeat(64), "operations"))
                            assertEquals("not_found", admin.expect(404, "${site.sets}/$missing/check", "POST", null, csrf).text("code"))
                        assertEquals("forbidden", admin.expect(403, check.replace("/${site.workspace}/", "/other/"), "POST", null, csrf).text("code"))
                        browser(app).use { neighbour ->
                            val neighbourCsrf = neighbour.login(issuer, NEIGHBOUR)
                            assertEquals("not_found", neighbour.expect(404, check.replace("/${site.workspace}/", "/other/"), "POST", null, neighbourCsrf).text("code"))
                            assertEquals("not_found", neighbour.expect(404, check, "POST", null, neighbourCsrf).text("code"))
                        }
                    }
                    browser(app).use { viewer ->
                        val csrf = viewer.login(issuer, "viewer")
                        val bundle = viewer.expect(200, site.sets).required("bundles").values().single()
                        assertFalse(viewer.expect(200, site.sets).required("check").asBoolean())
                        assertEquals("forbidden", viewer.expect(403, site.check(bundle), "POST", null, csrf).text("code"))
                    }
                    browser(app).use { anonymous -> assertTrue(anonymous.status("${site.sets}/${"a".repeat(64)}/check", "POST") in setOf(401, 403)) }
                }
            }
        }
    }

    /** Members read the list of sets. Publishing takes an administrator of that workspace. */
    private fun verifyAccess(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, site: Site, set: List<Document>) {
        browser(app).use { anonymous ->
            anonymous.expect(401, site.sets)
            // Nothing is published yet: the address answers that, to anyone.
            val missing = anonymous.expectResponse(404, path(set.first().iri, site), headers = TURTLE)
            assertEquals("*", missing.headers().firstValue("Access-Control-Allow-Origin").orElseThrow())
        }
        val check = "${site.sets}/${"a".repeat(64)}/check"
        browser(app).use { outsider ->
            val csrf = outsider.login(issuer, "outsider")
            outsider.expect(404, site.sets)
            assertEquals("not_found", outsider.expect(404, site.sets, "POST", body(set), csrf).text("code"))
            assertEquals("not_found", outsider.expect(404, check, "POST", null, csrf).text("code"))
        }
        for (subject in listOf("viewer", "curator")) browser(app).use { member ->
            val csrf = member.login(issuer, subject)
            val listed = member.expect(200, site.sets)
            assertFalse(listed.required("publish").asBoolean())
            assertFalse(listed.required("check").asBoolean())
            assertEquals(site.root, listed.text("namespace"))
            assertEquals(0, listed.required("bundles").size())
            assertEquals("forbidden", member.expect(403, site.sets, "POST", body(set), csrf).text("code"))
            assertEquals("Checking a metamodel set requires an administrator of the workspace.",
                member.expect(403, check, "POST", null, csrf).text("message"))
            // Without the session's CSRF token no request changes anything.
            member.expect(403, site.sets, "POST", body(set))
        }
        browser(app).use { admin ->
            val csrf = admin.login(issuer, "admin")
            assertTrue(admin.expect(200, site.sets).required("publish").asBoolean())
            assertTrue(admin.expect(200, site.sets).required("check").asBoolean())
            assertEquals("not_found", admin.expect(404, check, "POST", null, csrf).text("code"))
            // The role is the one held in the workspace asked for: this administrator is a viewer of the other workspace.
            assertFalse(admin.expect(200, site.otherSets).required("publish").asBoolean())
            assertEquals("forbidden", admin.expect(403, site.otherSets, "POST", body(set), csrf).text("code"))
        }
        // The administrator of another workspace publishes under that workspace's address, and not in this workspace.
        browser(app).use { neighbour ->
            val csrf = neighbour.login(issuer, NEIGHBOUR)
            val listed = neighbour.expect(200, site.otherSets)
            assertTrue(listed.required("publish").asBoolean())
            assertEquals("${site.origin}/meta/${site.tenant}/other/", listed.text("namespace"))
            val refused = neighbour.expect(422, site.otherSets, "POST", body(set), csrf)
            assertEquals("invalid_asset_bundle", refused.text("code"))
            assertTrue(refused.text("message").contains("${site.origin}/meta/${site.tenant}/other/<extension>/<version>/<document>"))
            assertEquals("not_found", neighbour.expect(404, site.sets, "POST", body(set), csrf).text("code"))
        }
    }

    /** A request that is not a set, a set outside the workspace's address, and a set the kernel does not load. */
    private fun verifyRefusals(admin: HostedTestBrowser, csrf: HostedCsrf, site: Site, set: List<Document>, elsewhere: List<Document>) {
        val documents = json.writeValueAsString(set.map(Document::entry))
        for (request in listOf(
            """{"documents":$documents}""",
            """{"public":false,"documents":$documents}""",
            """{"public":"true","documents":$documents}""",
            """{"public":true,"documents":$documents,"name":"operations"}""",
            """{"public":true,"documents":{}}""",
            """{"public":true,"documents":["onto.ttl"]}""",
            """{"public":true,"documents":[{"iri":"${set.first().iri}","name":"onto.ttl"}]}""",
            """{"public":true,"documents":[{"iri":"${set.first().iri}","name":"onto.ttl","content":7}]}""",
            """{"public":true,"documents":[{"iri":"${set.first().iri}","name":"onto.ttl","content":"","path":"onto.ttl"}]}""",
            """{"public":true,"public":true,"documents":$documents}""",
            """{"public":true,"documents":$documents} trailing""",
            documents,
        )) assertEquals("invalid_request", admin.expect(400, site.sets, "POST", request, csrf).text("code"), request.take(120))

        fun refused(changed: List<Document>, reason: String) {
            val failure = admin.expect(422, site.sets, "POST", body(changed), csrf)
            assertEquals("invalid_asset_bundle", failure.text("code"))
            assertTrue(failure.text("message").contains(reason), "${failure.text("message")} does not say: $reason")
        }
        val first = set.first()
        val address = "under one address of the form ${site.root}<extension>/<version>/<document>"
        refused(emptyList(), "1 to 64 documents")
        refused(List(65) { first.copy(iri = "${first.iri}$it", name = "document-$it.ttl") }, "1 to 64 documents")
        for (name in listOf("onto.txt", "onto", ".onto.ttl", "folder/onto.ttl", "onto.TTL"))
            refused(set.drop(1) + first.copy(name = name), "Name each document as a Turtle file")
        refused(set.drop(1) + first.copy(name = set.last().name.uppercase().replace(".TTL", ".ttl")), "the same file name")
        refused(set.drop(1) + first.copy(content = ""), "1 byte to 4 MiB")
        refused(set.drop(1) + first.copy(content = " ".repeat(4 * 1024 * 1024 + 1)), "1 byte to 4 MiB")
        // The address of every document is this workspace's, one extension and one version.
        refused(elsewhere, address)
        for (iri in listOf(
            first.iri.replace("/${site.workspace}/", "/other/"),
            first.iri.replace(site.origin, "https://meta.linked.archi"),
            first.iri.replace("/operations/1.0.0/", "/operations/1.0.1/"),
            first.iri.replace("/operations/1.0.0/", "/Operations/1.0.0/"),
            first.iri.replace("/operations/1.0.0/", "/operations/"),
            first.iri.replace("/operations/1.0.0/", "/operations/1.0.0/onto/"),
            first.iri.replace("/1.0.0/", "/1.0.0/../1.0.0/"),
            first.iri.substringBefore('#') + "?version=1",
            first.iri + "#",
            first.iri + "<Type>",
            first.iri + "a\"b",
            first.iri + "a b",
            first.iri.replace("https://", "http://"),
        )) refused(set.drop(1) + first.copy(iri = iri), address)
        refused(set + first.copy(iri = first.iri + "Other", name = "other.ttl"), "the same address")

        // What the kernel makes of the set decides: it is loaded as a tool would load it, before anything is stored.
        val manifest = set.single { it.name.endsWith("-metamodel.ttl") }
        val shapes = set.single { it.name.endsWith("-shapes.ttl") }
        refused(set - manifest, "The set has no metamodel manifest.")
        refused(set - shapes, "names a document that could not be loaded")
        refused(set + Document("${site.root}operations/1.0.0/extra#", "extra.ttl", "<${site.root}operations/1.0.0/extra#> a <http://www.w3.org/2002/07/owl#Ontology> .\n"),
            "No metamodel of the set names the document")
        refused(set - shapes + shapes.copy(content = shapes.content + "\n<unterminated"), "is not valid Turtle")
    }

    /** The answer names the bundle by its entries, lists what was stored and what the kernel loaded from it. */
    private fun publish(admin: HostedTestBrowser, csrf: HostedCsrf, site: Site, set: List<Document>, publication: JsonNode,
                        bundles: Path, revision: Int = 1, earlier: List<JsonNode> = emptyList()): JsonNode {
        val bundle = admin.expect(201, site.sets, "POST", body(set), csrf)
        val id = digest(set.map { "${it.iri}\t${it.name}\t${digest(it.content.toByteArray())}\n" }.sorted().joinToString("").toByteArray())
        assertEquals(setOf("id", "sha256", "namespace", "revision", "documents", "metamodels", "publishedAt"), bundle.propertyNames().toSet())
        assertEquals(id, bundle.text("id"))
        assertTrue(bundle.text("sha256").matches(Regex("[a-f0-9]{64}")) && bundle.text("sha256") != id)
        assertEquals(publication.text("namespace"), bundle.text("namespace"))
        assertEquals(revision, bundle.required("revision").asInt())
        assertEquals(set.sortedBy { it.iri }.map { listOf(it.iri, "$id/${it.name}", digest(it.content.toByteArray())) },
            bundle.required("documents").values().map { entry -> listOf("iri", "path", "sha256").map { entry.text(it) } })
        assertEquals(json.readTree("""
            [{"iri":"${publication.text("manifestIri")}","name":"Service operations Metamodel","version":"1.0"}]
        """.trimIndent()), bundle.required("metamodels"))
        assertTrue(bundle.text("publishedAt").matches(Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ")))

        // The directory the codec reads has the bundle as the codec reads one: the index, then each document it lists.
        assertEquals((earlier + listOf(bundle)).flatMap(::bundleFiles).sorted(), files(bundles))
        assertEquals(json.readTree("""{"documents":${bundle.required("documents")}}"""), json.readTree(Files.readAllBytes(bundles.resolve("$id.json"))))
        for (document in set) assertEquals(document.content, Files.readString(bundles.resolve(id).resolve(document.name)))
        return bundle
    }

    /**
     * A later set under the address is its next revision when it keeps what the revision before it defines: the
     * same metamodels with their language versions, every type, field, viewpoint and concept, and each version IRI
     * on the bytes it named. A breaking change is refused, and the address keeps its revisions.
     */
    private fun verifyRevisions(admin: HostedTestBrowser, csrf: HostedCsrf, site: Site, set: List<Document>,
                                revisions: Map<String, List<Document>>, bundle: JsonNode, publication: JsonNode, bundles: Path): JsonNode {
        val namespace = publication.text("namespace")
        fun refused(changed: List<Document>, reason: String) {
            val failure = admin.expect(422, site.sets, "POST", body(changed), csrf)
            assertEquals("invalid_asset_bundle", failure.text("code"))
            assertTrue(failure.text("message").contains(reason), "${failure.text("message")} does not say: $reason")
        }
        val breaking = "This set would be revision 2 of $namespace, which keeps what revision 1 defines."
        refused(revisions.getValue("renamed"), "$breaking It no longer defines the field ${namespace}onto#supportTier. " +
            "Publish a breaking change under a new version.")
        refused(revisions.getValue("language"), "$breaking It gives the metamodel ${publication.text("manifestIri")} the language " +
            "version 2.0, where revision 1 has 1.0.")
        val shapes = set.single { it.name.endsWith("-shapes.ttl") }
        refused(revisions.getValue("sameVersion"), "The document ${shapes.name} declares the version IRI ${namespace}shapes/1.0.0, " +
            "which an earlier revision published with other content.")
        // A version IRI is under the address of the document that declares it.
        val later = revisions.getValue("later")
        val onto = later.single { it.name.endsWith("-onto.ttl") }
        refused(later - onto + onto.copy(content = onto.content.replace("${namespace}onto/1.1.0#", "${namespace}onto-1.1.0#")),
            "The document ${onto.name} declares a version IRI that is not under its own address, ${namespace}onto/<version>.")
        refused(later - onto + onto.copy(content = onto.content.replace("${namespace}onto/1.1.0#", "${namespace}onto/1.1.0/draft#")),
            "declares a version IRI that is not under its own address")
        assertEquals(listOf(bundle), admin.expect(200, site.sets).required("bundles").values().toList())

        val revised = publish(admin, csrf, site, later, publication, bundles, revision = 2, earlier = listOf(bundle))
        // Each revision stays the bundle it is: publishing either again answers it.
        assertEquals(revised, admin.expect(200, site.sets, "POST", body(later), csrf))
        assertEquals(bundle, admin.expect(200, site.sets, "POST", body(set), csrf))
        // A third revision keeps what the second defines: the field the second added stays, and so does the taxonomy
        // concept it classifies its type under.
        refused(revisions.getValue("renamed"), "This set would be revision 3 of $namespace, which keeps what revision 2 defines.")
        refused(revisions.getValue("unclassified"), "This set would be revision 3 of $namespace, which keeps what revision 2 " +
            "defines. It no longer defines the concept ${publication.text("conceptIri")}. Publish a breaking change under a new version.")
        assertEquals(listOf(bundle, revised), admin.expect(200, site.sets).required("bundles").values().toList())
        return revised
    }

    /**
     * Each document is answered at its IRI, without the fragment, to a reader who has no account (PD-16): as the
     * latest revision of its set has it. Each version IRI, without the fragment, answers the bytes published under it.
     */
    private fun verifyOpenDocuments(app: ConfigurableApplicationContext, site: Site, latest: List<Document>, versions: Map<String, String>,
                                    namespace: String) {
        browser(app).use { anonymous ->
            for ((address, content) in latest.associate { path(it.iri, site) to it.content } + versions) {
                val bytes = content.toByteArray()
                val tag = "\"${digest(bytes)}\""
                val answered = anonymous.expectResponse(200, address, headers = TURTLE)
                assertArrayEquals(bytes, answered.body(), address)
                assertEquals(listOf("text/turtle;charset=UTF-8", "*", tag, "no-cache"),
                    listOf("Content-Type", "Access-Control-Allow-Origin", "ETag", "Cache-Control").map { answered.headers().firstValue(it).orElseThrow() })
                assertTrue(answered.headers().allValues("Vary").any { it.contains("Accept") })
                assertFalse(answered.headers().firstValue("Set-Cookie").isPresent, "Reading a document starts no session")

                // A reader that has these bytes is told so. A reader that has others gets the document.
                for (held in listOf(tag, "W/$tag", "\"other\", $tag")) {
                    val unchanged = anonymous.expectResponse(304, address, headers = TURTLE + ("If-None-Match" to held))
                    assertEquals(0, unchanged.body().size)
                    assertEquals(listOf("*", tag), listOf("Access-Control-Allow-Origin", "ETag").map { unchanged.headers().firstValue(it).orElseThrow() })
                }
                assertArrayEquals(bytes, anonymous.expectResponse(200, address,
                    headers = TURTLE + ("If-None-Match" to "\"${"0".repeat(64)}\"")).body())

                val head = anonymous.expectResponse(200, address, "HEAD", headers = TURTLE)
                assertEquals(0, head.body().size)
                assertEquals(tag, head.headers().firstValue("ETag").orElseThrow())
            }
            val one = path(latest.first().iri, site)
            for (accepted in listOf("*/*", "text/*", "text/turtle;q=0.9, application/rdf+xml;q=0.5", "application/json, text/turtle"))
                anonymous.expectResponse(200, one, headers = mapOf("Accept" to accepted))
            for (other in listOf("application/json", "application/rdf+xml", "text/html", "not a media type")) {
                val refused = anonymous.expectResponse(406, one, headers = mapOf("Accept" to other))
                assertEquals(0, refused.body().size)
                assertEquals("*", refused.headers().firstValue("Access-Control-Allow-Origin").orElseThrow())
            }
            val root = namespace.removePrefix(site.origin)
            // A version no revision declared is unknown, and so is one of the taxonomy, which declares none.
            for (unknown in listOf("${root}unknown", "${root}onto.ttl", "${root}ONTO", root.replace("/1.0.0/", "/1.0.1/") + "onto",
                root.replace("/${site.workspace}/", "/other/") + "onto", root.replace("/${site.tenant}/", "/another/") + "onto",
                "${root}onto/1.2.0", "${root}onto/1.0.0.ttl", "${root}tax/1.0.0", "${root}unknown/1.0.0")) {
                val missing = anonymous.expectResponse(404, unknown, headers = TURTLE)
                assertEquals("*", missing.headers().firstValue("Access-Control-Allow-Origin").orElseThrow())
            }
            // Only the documents and their versions are open: the namespace, a longer path and the list of sets answer
            // no reader without an account.
            for (closed in listOf(root, root.trimEnd('/'), "${root}onto/1.0.0/more", "/meta", "/meta/"))
                assertTrue(anonymous.status(closed, headers = TURTLE) in setOf(401, 404), closed)
            anonymous.expect(401, site.sets)
            // Nothing is changed at an address.
            for (method in listOf("POST", "PUT", "DELETE")) assertTrue(anonymous.status(one, method) in setOf(401, 403, 405), method)
        }
    }

    private fun provision(gitRoot: Path, rdf4j: HostedRdf4jTestEndpoint, codecEntry: Path, bundles: Path, site: Site, model: String,
                          bundle: JsonNode): Map<String, String> {
        val codec = CanonicalModelCodec(codecEntry, bundles)
        return mapOf("git" to PublishedModelStore.git(gitRoot), "rdf4j" to PublishedModelStore.rdf4j(rdf4j.server, rdf4j.repository))
            .map { (backend, store) ->
                store.use {
                    // A pin that is not the one the codec computes for the directory's copy is refused.
                    val other = runCatching { it.provisionNormalized(site.tenant, "refused-$backend", model, "trig", codec, bundle.text("id"), "0".repeat(64)) }
                    assertTrue(other.isFailure, "A model was stored on a pin the codec did not compute")
                    val stored = it.provisionNormalized(site.tenant, "published-$backend", model, "trig", codec, bundle.text("id"), bundle.text("sha256"))
                    "published-$backend" to stored.getValue("headVersion") as String
                }
            }.toMap()
    }

    /** A version pinned to the published set answers it through the routes of any sealed bundle, and the codec reads it. */
    private fun verifyModelOnPublishedSet(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, site: Site, bundle: JsonNode,
                                          set: List<Document>, versions: Map<String, String>, bundles: Path) {
        val id = bundle.text("id")
        val index = bundles.resolve("$id.json")
        val folder = bundles.resolve(id)
        val shapes = set.single { it.name.endsWith("-shapes.ttl") }
        val shapesFile = folder.resolve(shapes.name)
        val shapesPath = "asset-bundle/documents/${digest(shapes.content.toByteArray())}"
        browser(app).use { viewer ->
            viewer.login(issuer, "viewer")
            for ((modelId, version) in versions) {
                val versionPath = "/api/v1/tenants/${site.tenant}/models/$modelId/versions/$version"
                assertFalse(viewer.expect(200, "/api/v1/tenants/${site.tenant}/models/$modelId/editing-access")
                    .required("assetBundles").required("publish").asBoolean())
                verifySealedCopy(viewer, site, modelId, version, bundle, set, bundles)

                // The directory is a copy: what it lacks is written again from the database when the bundle is read.
                Files.delete(shapesFile)
                assertArrayEquals(shapes.content.toByteArray(), viewer.expectResponse(200, "$versionPath/$shapesPath", headers = TURTLE).body())
                assertTrue(Files.isRegularFile(shapesFile))
                Files.delete(index)
                verifySealedCopy(viewer, site, modelId, version, bundle, set, bundles)
                clear(folder)
                Files.delete(index)
                verifySealedCopy(viewer, site, modelId, version, bundle, set, bundles)

                // A copy that differs is not sent, and is not taken for the record: removing it brings the stored bytes back.
                Files.writeString(shapesFile, shapes.content + "\n# Changed in the directory.\n")
                assertEquals("unavailable", viewer.expect(503, "$versionPath/$shapesPath").text("code"))
                Files.delete(shapesFile)
                verifySealedCopy(viewer, site, modelId, version, bundle, set, bundles)
            }
        }
        browser(app).use { admin ->
            admin.login(issuer, "admin")
            for ((modelId, version) in versions) {
                assertTrue(admin.expect(200, "/api/v1/tenants/${site.tenant}/models/$modelId/editing-access")
                    .required("assetBundles").required("publish").asBoolean())
                // The codec reads the bundle for an export. It is put back for the codec as for a reader, folder and all.
                clear(folder)
                Files.delete(folder)
                Files.delete(index)
                val turtle = admin.expectResponse(200, "/api/v1/tenants/${site.tenant}/models/$modelId/versions/$version/turtle", headers = TURTLE)
                assertTrue(turtle.body().decodeToString().contains("SupportedApplication"))
                assertEquals(bundleFiles(bundle), filesOf(bundle, bundles))
            }
        }
    }

    /** The version carries the pin the platform recorded, and its bundle is the published set byte for byte. */
    private fun verifySealedCopy(viewer: HostedTestBrowser, site: Site, modelId: String, version: String, bundle: JsonNode,
                                 set: List<Document>, bundles: Path) {
        val versionPath = "/api/v1/tenants/${site.tenant}/models/$modelId/versions/$version"
        val pin = viewer.expect(200, versionPath).required("assetBundle")
        assertEquals(listOf(bundle.text("id"), bundle.text("sha256")), listOf(pin.text("id"), pin.text("sha256")))
        val index = viewer.expectResponse(200, "$versionPath/asset-bundle")
        assertEquals(json.readTree("""{"documents":${bundle.required("documents")}}"""), json.readTree(index.body()))
        assertArrayEquals(Files.readAllBytes(bundles.resolve("${bundle.text("id")}.json")), index.body())
        for (document in set) {
            val bytes = document.content.toByteArray()
            assertArrayEquals(bytes, viewer.expectResponse(200, "$versionPath/asset-bundle/documents/${digest(bytes)}", headers = TURTLE).body())
        }
        assertEquals(bundleFiles(bundle), filesOf(bundle, bundles))
    }

    private fun seed(postgres: PostgreSQLContainer, issuer: String, site: Site) {
        db(postgres).use { db ->
            db.autoCommit = false
            mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", site.tenant, "Published sets")
            for (workspace in listOf(site.workspace, "other"))
                mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", site.tenant, workspace, workspace)
            val membership = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
            for ((subject, role) in mapOf("admin" to "administrator", "curator" to "curator", "viewer" to "viewer",
                "outsider" to null, NEIGHBOUR to null)) {
                mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
                if (role != null) mutate(db, membership, site.tenant, site.workspace, issuer, subject, role)
            }
            mutate(db, membership, site.tenant, "other", issuer, "admin", "viewer")
            mutate(db, membership, site.tenant, "other", issuer, NEIGHBOUR, "administrator")
            db.commit()
        }
    }

    private fun bind(postgres: PostgreSQLContainer, site: Site, versions: Map<String, String>) {
        db(postgres).use { db ->
            for (modelId in versions.keys) mutate(db,
                "INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend) VALUES (?, ?, ?, ?, ?)",
                site.tenant, modelId, site.workspace, "https://example.org/acme/shop/model", modelId.substringAfter('-'))
        }
    }

    /** The rows of the tables that keep published sets: documents, bundles, the entries of their indexes and version IRIs. */
    private fun stored(postgres: PostgreSQLContainer): List<Int> = db(postgres).use { db ->
        listOf("hosted_asset_documents", "hosted_asset_bundles", "hosted_asset_bundle_documents", "hosted_asset_document_versions").map { table ->
            db.prepareStatement("SELECT count(*) FROM $table").use { it.executeQuery().use { rows -> rows.next(); rows.getInt(1) } }
        }
    }

    private fun audit(postgres: PostgreSQLContainer, site: Site): List<Triple<String, String, JsonNode>> = db(postgres).use { db ->
        db.prepareStatement("""
            SELECT actor_subject, outcome, CAST(details AS text) FROM audit_events
             WHERE tenant_id = ? AND workspace_id = ? AND action = 'workspace.asset-bundle.publish' ORDER BY id
        """.trimIndent()).use { statement ->
            statement.setString(1, site.tenant)
            statement.setString(2, site.workspace)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(Triple(rows.getString(1), rows.getString(2), json.readTree(rows.getString(3)))) }
            }
        }
    }

    private data class Document(val iri: String, val name: String, val content: String) {
        fun entry() = mapOf("iri" to iri, "name" to name, "content" to content)
    }

    /** A workspace of an installation that knows its public address. */
    private class Site(val tenant: String, val workspace: String, val origin: String) {
        val root = "$origin/meta/$tenant/$workspace/"
        val sets = "/api/v1/tenants/$tenant/workspaces/$workspace/asset-bundles"
        val otherSets = "/api/v1/tenants/$tenant/workspaces/other/asset-bundles"
        fun check(bundle: JsonNode) = "$sets/${bundle.text("id")}/check"
    }

    /** All audit records: a check of a set writes none. */
    private fun events(postgres: PostgreSQLContainer): Int = db(postgres).use { db ->
        db.prepareStatement("SELECT count(*) FROM audit_events").use { it.executeQuery().use { rows -> rows.next(); rows.getInt(1) } }
    }

    /**
     * A model codec that reads a sealed bundle as the codec does, every document against the SHA-256 its index gives
     * it, and then answers as the test says: the set `loads`, the kernel `refuses` it, or it `repins` it, computing
     * another pin than the one it computed when the set was published. In the mode `waits`, the first set it reads
     * is held until the test releases it, and then loads; any other loads at once.
     */
    private class StandInCodec(folder: Path) {
        val entry: Path = folder.resolve("model-codec.cjs").also { Files.writeString(it, SCRIPT) }
        private val answer = folder.resolve("answer")
        private val held = folder.resolve("held")
        private val released = folder.resolve("released")

        init { answer("loads") }

        fun answer(mode: String) {
            Files.deleteIfExists(held)
            Files.deleteIfExists(released)
            Files.writeString(answer, mode)
        }

        /** Returns once a set is held in the mode `waits`. */
        fun awaitHeld() {
            val until = System.nanoTime() + Duration.ofSeconds(10).toNanos()
            while (!Files.exists(held)) {
                check(System.nanoTime() < until) { "The stand-in codec holds no set." }
                Thread.sleep(20)
            }
        }

        fun release() { Files.writeString(released, "") }

        private companion object {
            val SCRIPT = """
                'use strict';
                const fs = require('node:fs');
                const path = require('node:path');
                const crypto = require('node:crypto');
                const sha256 = bytes => crypto.createHash('sha256').update(bytes).digest('hex');
                const BUNDLED = sha256('stand-in bundled assets');

                function run() {
                  const request = JSON.parse(fs.readFileSync(process.argv[2], 'utf8'));
                  if (request.describe) return [{ bundledAssetsSha256: BUNDLED, earlierBundledAssetsSha256: [] }, 0];
                  const mode = fs.readFileSync(path.join(__dirname, 'answer'), 'utf8').trim();
                  const index = fs.readFileSync(path.join(request.bundleDirectory, request.bundleId + '.json'));
                  const documents = JSON.parse(index.toString('utf8')).documents;
                  for (const document of documents) {
                    if (sha256(fs.readFileSync(path.join(request.bundleDirectory, document.path))) !== document.sha256)
                      return [{ error: 'A sealed metamodel document failed its SHA-256 or size check.' }, 2];
                  }
                  const held = path.join(__dirname, 'held');
                  if (mode === 'waits' && !fs.existsSync(held)) {
                    fs.writeFileSync(held, '');
                    const pause = new Int32Array(new SharedArrayBuffer(4));
                    for (let waited = 0; !fs.existsSync(path.join(__dirname, 'released')); waited += 20) {
                      if (waited > 20000) return [{ error: 'The test released no set.' }, 1];
                      Atomics.wait(pause, 0, 0, 20);
                    }
                  }
                  if (mode === 'refuses') return [{ error: 'The set could not load its metamodel ' + documents[0].iri + '.' }, 2];
                  const pin = sha256((mode === 'repins' ? 'another formula' : 'stand-in') + '\n' + request.bundleId + '\n' + sha256(index));
                  return [{ assetBundle: { id: request.bundleId, sha256: pin }, bundledAssetsSha256: BUNDLED,
                    metamodels: [{ iri: documents[0].iri, name: 'Operations', version: '1.0' }] }, 0];
                }

                const [answer, code] = run();
                process.stdout.write(JSON.stringify(answer));
                process.exitCode = code;
            """.trimIndent() + "\n"
        }
    }

    private companion object {
        /** The account that administers the other workspace of the tenant, and is no member of this one. */
        const val NEIGHBOUR = "editor"
        val TURTLE = mapOf("Accept" to "text/turtle")
        val json: JsonMapper = JsonMapper.builder().build()

        fun requiredEnvironment(name: String): String = checkNotNull(System.getenv(name)) { "Set $name using scripts/qualify-hosted-models.py" }

        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())

        fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun body(documents: List<Document>): String = json.writeValueAsString(mapOf("public" to true, "documents" to documents.map(Document::entry)))

        /** The answer of a check of [bundle] beside the bundled set [bundledAssets]: it loads, or it does not for [reason]. */
        fun checked(bundle: JsonNode, bundledAssets: String, reason: String? = null): JsonNode = json.valueToTree(buildMap<String, Any> {
            put("id", bundle.text("id"))
            put("loads", reason == null)
            reason?.let { put("reason", it) }
            put("bundledAssetsSha256", bundledAssets)
        })

        /** Where a document is asked for: its IRI on this installation, without the fragment. */
        fun path(iri: String, site: Site): String = iri.removePrefix(site.origin).substringBefore('#')

        fun bundleFiles(bundle: JsonNode): List<Path> =
            (listOf("${bundle.text("id")}.json") + bundle.required("documents").values().map { it.text("path") }).map(Path::of).sorted()

        /** The regular files under [directory], relative to it. */
        fun files(directory: Path): List<Path> = Files.walk(directory).use { paths ->
            paths.filter { Files.isRegularFile(it) }.map(directory::relativize).sorted().toList()
        }

        /** The files of one bundle under [directory]: the directory holds the other revisions of its set beside it. */
        fun filesOf(bundle: JsonNode, directory: Path): List<Path> = bundle.text("id").let { id ->
            files(directory).filter { it.startsWith(id) || it == Path.of("$id.json") }
        }

        fun clear(folder: Path) = Files.list(folder).use { paths -> paths.forEach(Files::delete) }
    }
}
