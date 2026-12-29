package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.linkedarchi.platform.editing.CanonicalModelCodec
import org.linkedarchi.platform.editing.EditingFailure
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
 * An installation takes a newer kernel. Models, a published metamodel set and an open review are stored by a
 * codec on one kernel; the same registry and stores are then served by a codec built from the same sources on a
 * later kernel, whose bundled set has another digest.
 */
@Tag("kernel-upgrade")
class HostedKernelUpgradeIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `models and a set stored on one kernel are read, changed and merged on the next on Git and RDF4J`() {
        val before = Path.of(requiredEnvironment("LINKED_ARCHI_TEST_MODEL_CODEC")).toRealPath()
        val after = Path.of(requiredEnvironment("LINKED_ARCHI_TEST_NEXT_MODEL_CODEC")).toRealPath()
        val earlier = CanonicalModelCodec(before).describe()
        val installed = CanonicalModelCodec(after).describe()
        assertNotEquals(earlier.installed, installed.installed, "The second codec must be built on a kernel with another bundled set")
        assertTrue(earlier.installed in installed.earlier, "The later codec must know the bundled set of the earlier one")
        assertFalse(installed.installed in earlier.earlier)
        val sets = Sets(earlier.installed, installed.installed)

        val generated = Path.of(requiredEnvironment("LINKED_ARCHI_TEST_STUDIO_FIXTURE"))
        val publication = json.readTree(Files.readAllBytes(generated.resolve("studio-qualification.json"))).required("publication")
        val site = Site(publication.text("tenant"), publication.text("workspace"), publication.text("origin"))
        val terms = Terms(publication.text("manifestIri"), publication.text("typeIri"), publication.text("fieldIri"))
        val documents = publication.required("documents").values().map {
            mapOf("iri" to it.text("iri"), "name" to it.text("name"),
                "content" to Files.readString(generated.resolve("published").resolve(it.text("name"))))
        }
        val rdf4j = HostedRdf4jTestEndpoint(requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_SERVER"),
            requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_REPOSITORY"))
        val gitRoot = Files.createDirectory(temporary.resolve("git"))
        val bundles = Files.createDirectory(temporary.resolve("bundles"))
        val stores = { mapOf("git" to PublishedModelStore.git(gitRoot), "rdf4j" to PublishedModelStore.rdf4j(rdf4j.server, rdf4j.repository)) }
        val models = provision(stores(), CanonicalModelCodec(before), site)
        fun properties(codec: Path) = arrayOf("--linked-archi.models.git-root=$gitRoot",
            "--linked-archi.models.rdf4j.server=${rdf4j.server}", "--linked-archi.models.rdf4j.repository=${rdf4j.repository}",
            "--linked-archi.models.codec=$codec", "--linked-archi.models.bundle-directory=$bundles",
            "--linked-archi.web.public-origin=${site.origin}")

        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                val stored = start(postgres, issuer, *properties(before)).use { app ->
                    seed(postgres, issuer.issuerUri, site, models)
                    Actors(app, issuer).use { actors ->
                        val bundle = actors["admin"].post(201, site.sets, mapOf("public" to true, "documents" to documents))
                        // The kernel that stored the set loads it, beside its own bundled set.
                        assertEquals(checked(bundle, sets.earlier), actors["admin"].post(200, site.check(bundle)))
                        Stored(bundle, models.associateWith { model ->
                            if (model.adopts) storeAdopted(actors, model, terms, bundle, sets) else storePlain(actors, model, sets)
                        })
                    }
                }
                assertEquals(listOf(sets.earlier), auditValues(postgres, site.tenant, "workspace.asset-bundle.publish", "bundledAssetsSha256"))

                // The files of the set are the codec's copy: the next installation restores them from the database.
                Files.walk(bundles).use { paths -> paths.filter(Files::isRegularFile).forEach(Files::delete) }
                start(postgres, issuer, *properties(after)).use { app ->
                    Actors(app, issuer).use { actors ->
                        // A set is identified by what it holds: the kernel beside it leaves it its identifier.
                        val list = actors["admin"].browser.expect(200, site.sets)
                        val listed = list.required("bundles").values().single()
                        assertEquals(pinOf(stored.bundle), pinOf(listed))
                        // An administrator checks the stored set with the newer kernel before any version on it is read.
                        assertTrue(list.required("check").asBoolean())
                        assertEquals(checked(stored.bundle, sets.installed), actors["admin"].post(200, site.check(stored.bundle)))
                        assertFalse(actors["viewer"].browser.expect(200, site.sets).required("check").asBoolean())
                        assertEquals("forbidden", actors["viewer"].post(403, site.check(stored.bundle)).text("code"))
                        val again = actors["admin"].post(200, site.sets, mapOf("public" to true, "documents" to documents))
                        assertEquals(pinOf(stored.bundle), pinOf(again))

                        for ((model, history) in stored.models) {
                            verifyHistory(actors, model, history)
                            // The list has the names that the earlier codec recorded. The codec of release 0.1.0 recorded none.
                            assertEquals(history.names, listedNames(actors, model))
                            if (model.adopts) verifyAdopted(actors, postgres, model, history, terms, stored.bundle, sets)
                            else verifyPlain(actors, postgres, model, history, sets)
                            // The installed codec validated the changes that were published since, and it records the names.
                            assertEquals(listOf("Acme online shop"), listedNames(actors, model))
                            verifyHistory(actors, model, history)
                        }
                    }
                }
            }
        }
        verifyStores(stores(), stored = models, before = CanonicalModelCodec(before, bundles), after = CanonicalModelCodec(after, bundles), sets)
    }

    /** Versions on the bundled assets, two branches with work of their own, and a review left open. */
    private fun storePlain(actors: Actors, model: Model, sets: Sets): History {
        val editor = actors["editor"]
        val first = publish(actors, model, editor.post(201, model.changes(model.main),
            change(model.seed, label("web-shop", "Web shop"), label("web-shop", "Web storefront"))))
        assertEquals(bundled(sets.earlier), pinOf(first.required("assetBundle")))
        assertFalse(first.has("bundledAssetsSha256"), "A version on the bundled assets names the bundled set as its pin")
        val base = first.text("id")
        val branches = listOf("behind" to ("hosting" to "Hosting"), "ahead" to ("shop-team" to "Shop team")).associate { (name, entity) ->
            val branch = editor.post(201, model.branches, mapOf("name" to name, "fromVersion" to base)).text("id")
            val head = publish(actors, model, editor.post(201, model.changes(branch),
                change(base, label(entity.first, entity.second), label(entity.first, "${entity.second} ($name)"))))
            name to Head(branch, head.text("id"))
        }
        val open = editor.post(201, model.changes(model.main), change(base, label("customer", "Customer"), label("customer", "Shopper")))
        assertEquals("ready", open.text("state"))
        return History(snapshot(actors, model, listOf(model.seed, base) + branches.values.map { it.version }), base, branches, open,
            listedNames(actors, model))
    }

    /** A model that took the published set on the first kernel: its version records the bundled set beside the pin. */
    private fun storeAdopted(actors: Actors, model: Model, terms: Terms, bundle: JsonNode, sets: Sets): History {
        val review = actors["editor"].post(201, model.changes(model.main), change(model.seed, "",
            statement("model", "model", CORE + "modelConformsToMetamodel", "<${terms.manifest}>") +
                statement("semantic", "payments", RDF_TYPE, "<${terms.type}>") +
                statement("semantic", "payments", terms.field, "\"Standard\""), bundle))
        val adopted = publish(actors, model, review)
        assertEquals(pinOf(bundle), pinOf(adopted.required("assetBundle")))
        assertEquals(sets.earlier, adopted.text("bundledAssetsSha256"))
        val id = adopted.text("id")
        return History(snapshot(actors, model, listOf(model.seed, id)), id, emptyMap(), null, listedNames(actors, model))
    }

    /** What was stored is answered as it was stored: no version is rewritten, and none is made that nobody asked for. */
    private fun verifyHistory(actors: Actors, model: Model, history: History) {
        val viewer = actors["viewer"].browser
        for ((id, version) in history.versions) {
            assertEquals(version.manifest, viewer.expect(200, model.version(id)), "${model.id} $id")
            assertArrayEquals(version.rdf, viewer.expectResponse(200, model.rdf(id), headers = TRIG).body(), "${model.id} $id")
        }
    }

    private fun verifyPlain(actors: Actors, postgres: PostgreSQLContainer, model: Model, history: History, sets: Sets) {
        val editor = actors["editor"]
        val viewer = actors["viewer"].browser
        // A version pinned to the earlier bundled set is exported with the installed one.
        for (id in history.versions.keys) {
            val turtle = actors["admin"].browser.expectResponse(200, "${model.version(id)}/turtle", headers = TURTLE).body().decodeToString()
            assertTrue(turtle.contains("Acme online shop"), "${model.id} $id")
        }

        // The review the earlier kernel validated is published as it was validated: its version keeps that pin.
        val open = checkNotNull(history.open)
        assertEquals(open, actors["curator"].browser.expect(200, model.review(open.text("id"))))
        val reviewed = publish(actors, model, open)
        assertEquals(bundled(sets.earlier), pinOf(reviewed.required("assetBundle")))
        assertEquals(history.names, listedNames(actors, model))

        // A change made now is validated by the installed kernel, and its version pins the installed set.
        val moved = publish(actors, model, editor.post(201, model.changes(model.main),
            change(reviewed.text("id"), label("payments", "Payments"), label("payments", "Payment engine"))))
        assertEquals(bundled(sets.installed), pinOf(moved.required("assetBundle")))
        assertFalse(moved.has("bundledAssetsSha256"))
        val next = publish(actors, model, editor.post(201, model.changes(model.main),
            change(moved.text("id"), label("shop-server", "Shop server"), label("shop-server", "Shop host"))))
        assertEquals(bundled(sets.installed), pinOf(next.required("assetBundle")))

        // A branch still on the earlier set takes the branch that moved, and a branch that moved takes one that did not.
        val behind = history.branches.getValue("behind")
        val caughtUp = publish(actors, model, editor.post(201, model.merges(behind.branch),
            mapOf("sourceBranchId" to model.main, "sourceVersion" to next.text("id"), "expectedHeadVersion" to behind.version)))
        assertEquals(listOf(behind.version, next.text("id")), caughtUp.required("parents").values().map { it.asString() })
        assertEquals(bundled(sets.installed), pinOf(caughtUp.required("assetBundle")))
        val ahead = history.branches.getValue("ahead")
        val merged = publish(actors, model, editor.post(201, model.merges(model.main),
            mapOf("sourceBranchId" to ahead.branch, "sourceVersion" to ahead.version, "expectedHeadVersion" to next.text("id"))))
        assertEquals(listOf(next.text("id"), ahead.version), merged.required("parents").values().map { it.asString() })
        assertEquals(bundled(sets.installed), pinOf(merged.required("assetBundle")))
        val rdf = viewer.expectResponse(200, model.rdf(merged.text("id")), headers = TRIG).body().decodeToString()
        assertTrue(listOf("Web storefront", "Shopper", "Payment engine", "Shop host", "Shop team (ahead)").all(rdf::contains), rdf)
        assertEquals(bundled(sets.earlier), pinOf(viewer.expect(200, model.version(ahead.version)).required("assetBundle")))

        // The record of a publication names both sets where the version is on another one than the version before.
        val change = sets.installed to sets.earlier
        assertEquals(mapOf(reviewed.text("id") to (null to null), moved.text("id") to change, next.text("id") to (null to null),
            caughtUp.text("id") to change, merged.text("id") to (null to null)),
            publications(postgres, model).filterKeys { it !in history.versions })
    }

    private fun verifyAdopted(actors: Actors, postgres: PostgreSQLContainer, model: Model, history: History, terms: Terms,
                              bundle: JsonNode, sets: Sets) {
        val editor = actors["editor"]
        // The version opens under the pin it has: the set is the same set beside the newer kernel.
        val index = actors["viewer"].browser.expectResponse(200, "${model.version(history.head)}/asset-bundle").body()
        assertEquals(bundle.required("documents"), json.readTree(index).required("documents"))

        val moved = publish(actors, model, editor.post(201, model.changes(model.main),
            change(history.head, label("web-shop", "Web shop"), label("web-shop", "Web storefront"))))
        assertEquals(pinOf(bundle), pinOf(moved.required("assetBundle")))
        assertEquals(sets.installed, moved.text("bundledAssetsSha256"))
        // The set's shapes are still the rule: a type of the set without its required field is blocked.
        val blocked = editor.post(201, model.changes(model.main), change(moved.text("id"), "",
            statement("semantic", "web-shop", RDF_TYPE, "<${terms.type}>")))
        assertEquals("blocked", blocked.text("state"), blocked.toString())
        assertTrue(blocked.required("findings").values().any { it.text("message").contains("supportTier") }, blocked.toString())
        val next = publish(actors, model, editor.post(201, model.changes(model.main),
            change(moved.text("id"), label("customer", "Customer"), label("customer", "Shopper"))))
        assertEquals(sets.installed, next.text("bundledAssetsSha256"))

        assertEquals(mapOf(history.head to (sets.earlier to null), moved.text("id") to (sets.installed to sets.earlier),
            next.text("id") to (null to null)), publications(postgres, model))
    }

    /** The stores as an operator reads them, and the same stores read by the earlier installation again. */
    private fun verifyStores(stores: Map<String, PublishedModelStore>, stored: List<Model>, before: CanonicalModelCodec,
                             after: CanonicalModelCodec, sets: Sets) {
        for (model in stored) stores.getValue(model.backend).use { store ->
            val head = store.branches(model.tenant, model.id).first { it["name"] == "main" }.getValue("headVersion") as String
            val manifest = checkNotNull(store.storageManifest(model.tenant, model.id, head))
            val seed = checkNotNull(store.storageManifest(model.tenant, model.id, model.seed))
            assertEquals(mapOf("id" to "la-gram-bundled", "sha256" to sets.earlier), seed["assetBundle"])
            assertFalse(seed.containsKey("bundledAssetsSha256"))
            if (model.adopts) {
                assertEquals(sets.installed, manifest["bundledAssetsSha256"])
                assertNotEquals("la-gram-bundled", (manifest.getValue("assetBundle") as Map<*, *>)["id"])
            } else {
                assertEquals(mapOf("id" to "la-gram-bundled", "sha256" to sets.installed), manifest["assetBundle"])
                assertTrue(checkNotNull(store.turtle(model.tenant, model.id, head, after)).contains("Payment engine"))
                assertTrue(checkNotNull(store.turtle(model.tenant, model.id, model.seed, before)).contains("Web shop"))
                // An installation older than the one that wrote a version does not read it as its own.
                val refused = assertThrows(EditingFailure::class.java) { store.turtle(model.tenant, model.id, head, before) }
                assertTrue(checkNotNull(refused.message).contains("later bundled metamodel set"), refused.message)
            }
        }
    }

    /** Returns the model's names in the list of its workspace, or `null` when the list has none for it (PD-27). */
    private fun listedNames(actors: Actors, model: Model): List<String>? =
        actors["viewer"].browser.expect(200, model.list).required("models").values().single { it.text("id") == model.id }
            .get("names")?.values()?.map { it.text("value") }

    private fun publish(actors: Actors, model: Model, review: JsonNode): JsonNode {
        assertEquals("ready", review.text("state"), review.toString())
        return actors["curator"].post(201, model.publish(review.text("id")), publishBody(review))
    }

    private fun snapshot(actors: Actors, model: Model, ids: List<String>): Map<String, Version> = ids.associateWith { id ->
        val viewer = actors["viewer"].browser
        Version(viewer.expect(200, model.version(id)), viewer.expectResponse(200, model.rdf(id), headers = TRIG).body())
    }

    private fun provision(stores: Map<String, PublishedModelStore>, codec: CanonicalModelCodec, site: Site): List<Model> {
        val shop = generateSequence(Path.of("").toAbsolutePath(), Path::getParent)
            .map { it.resolve("contracts/qualification/branch-interop/shop.trig") }.first(Files::isRegularFile).let(Files::readString)
        return stores.flatMap { (backend, store) ->
            store.use {
                listOf(false, true).map { adopts ->
                    val id = "${if (adopts) "adopted" else "plain"}-$backend"
                    val main = it.provisionNormalized(site.tenant, id, shop, "trig", codec, "la-gram-bundled")
                    Model(site, id, backend, adopts, main.getValue("id") as String, main.getValue("headVersion") as String)
                }
            }
        }
    }

    private fun seed(postgres: PostgreSQLContainer, issuer: String, site: Site, models: List<Model>) {
        db(postgres).use { db ->
            db.autoCommit = false
            mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", site.tenant, "Kernel upgrade")
            mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", site.tenant, site.workspace, site.workspace)
            val all = "{model,semantic,views,provenance}"
            for ((subject, role) in ROLES) {
                mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
                mutate(db, "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)",
                    site.tenant, site.workspace, issuer, subject, role)
            }
            for (model in models) {
                mutate(db, """INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
                    VALUES (?, ?, ?, ?, ?, true, true)""", site.tenant, model.id, site.workspace, SHOP + "model", model.backend)
                for ((subject, role) in ROLES) mutate(db, """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
                    VALUES (?, ?, ?, ?, ?::text[], ?::text[])""", site.tenant, model.id, issuer, subject, all, if (role == "viewer") "{}" else all)
            }
            db.commit()
        }
    }

    /** What the record of each publication that succeeded says of the bundled set: the set, and the one before it. */
    private fun publications(postgres: PostgreSQLContainer, model: Model): Map<String, Pair<String?, String?>> = db(postgres).use { db ->
        db.prepareStatement("""
            SELECT version_id, details->>'bundledAssetsSha256', details->>'previousBundledAssetsSha256' FROM audit_events
             WHERE tenant_id = ? AND model_id = ? AND action = 'model.review.publish' AND outcome = 'succeeded' ORDER BY id
        """.trimIndent()).use { statement ->
            statement.setString(1, model.tenant)
            statement.setString(2, model.id)
            statement.executeQuery().use { rows ->
                buildMap { while (rows.next()) put(rows.getString(1), rows.getString(2) to rows.getString(3)) }
            }
        }
    }

    private fun auditValues(postgres: PostgreSQLContainer, tenant: String, action: String, detail: String): List<String?> =
        db(postgres).use { db ->
            db.prepareStatement("SELECT details->>? FROM audit_events WHERE tenant_id = ? AND action = ? ORDER BY id").use { statement ->
                statement.setString(1, detail)
                statement.setString(2, tenant)
                statement.setString(3, action)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
            }
        }

    /** The digests of the bundled sets of the two kernels. */
    private class Sets(val earlier: String, val installed: String)
    private class Stored(val bundle: JsonNode, val models: Map<Model, History>)
    private class Head(val branch: String, val version: String)
    private class Version(val manifest: JsonNode, val rdf: ByteArray)

    /**
     * What the first installation left: its versions as it answered them, the head of main, a review left open, and the
     * model's names in the list.
     */
    private class History(val versions: Map<String, Version>, val head: String, val branches: Map<String, Head>, val open: JsonNode?,
                          val names: List<String>?)
    private class Terms(val manifest: String, val type: String, val field: String)

    private class Site(val tenant: String, val workspace: String, val origin: String) {
        val models = "/api/v1/tenants/$tenant/workspaces/$workspace/models"
        val sets = "/api/v1/tenants/$tenant/workspaces/$workspace/asset-bundles"
        fun check(bundle: JsonNode) = "$sets/${bundle.text("id")}/check"
    }

    private class Model(site: Site, val id: String, val backend: String, val adopts: Boolean, val main: String, val seed: String) {
        val tenant = site.tenant
        val list = site.models
        private val path = "/api/v1/tenants/$tenant/models/$id"
        val branches = "$path/branches"
        fun changes(branch: String) = "$branches/$branch/change-sets"
        fun merges(branch: String) = "$branches/$branch/merges"
        fun version(id: String) = "$path/versions/$id"
        fun rdf(id: String) = "${version(id)}/rdf"
        fun review(id: String) = "$path/reviews/$id"
        fun publish(id: String) = "${review(id)}/publish"
    }

    private class Actors(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer) : AutoCloseable {
        private val actors: Map<String, Actor> = ROLES.keys.associateWith { subject ->
            val client = browser(app)
            Actor(client, client.login(issuer, subject))
        }
        operator fun get(subject: String): Actor = actors.getValue(subject)
        override fun close() = actors.values.forEach { it.browser.close() }
    }

    private class Actor(val browser: HostedTestBrowser, private val csrf: HostedCsrf) {
        fun post(status: Int, path: String, body: Map<String, Any>? = null): JsonNode =
            browser.expect(status, path, "POST", body?.let(json::writeValueAsString), csrf)
    }

    private companion object {
        const val SHOP = "https://example.org/acme/shop/"
        const val CORE = "https://meta.linked.archi/core#"
        const val RDF_TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type"
        const val LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel"
        val ROLES = mapOf("admin" to "administrator", "curator" to "curator", "editor" to "editor", "viewer" to "viewer")
        val TURTLE = mapOf("Accept" to "text/turtle")
        val TRIG = mapOf("Accept" to "application/trig")
        val json: JsonMapper = JsonMapper.builder().build()

        fun requiredEnvironment(name: String): String = checkNotNull(System.getenv(name)) { "Set $name using scripts/qualify-hosted-models.py" }

        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())

        fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun pinOf(node: JsonNode): Map<String, String> = mapOf("id" to node.text("id"), "sha256" to node.text("sha256"))

        fun bundled(sha256: String): Map<String, String> = mapOf("id" to "la-gram-bundled", "sha256" to sha256)

        /** The answer of a check of [bundle] that loaded beside the bundled set [sha256]. */
        fun checked(bundle: JsonNode, sha256: String): JsonNode =
            json.valueToTree(linkedMapOf<String, Any>("id" to bundle.text("id"), "loads" to true, "bundledAssetsSha256" to sha256))

        fun statement(role: String, entity: String, predicate: String, obj: String) =
            "<${SHOP}graph/$role> { <$SHOP$entity> <$predicate> $obj . }\n"

        fun label(entity: String, text: String) = statement("semantic", entity, LABEL, "\"$text\"@en")

        fun change(base: String, removed: String, added: String, adopt: JsonNode? = null): Map<String, Any> = buildMap {
            put("baseVersion", base)
            put("origin", "workspace")
            put("removed", mapOf("trig" to removed, "sha256" to digest(removed.toByteArray())))
            put("added", mapOf("trig" to added, "sha256" to digest(added.toByteArray())))
            if (adopt != null) put("assetBundle", pinOf(adopt))
        }

        fun publishBody(review: JsonNode): Map<String, Any> =
            mapOf("expectedHeadVersion" to review.text("targetVersion"), "candidateSha256" to review.text("candidateSha256"))
    }
}
