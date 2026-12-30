package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.linkedarchi.platform.editing.AddedModel
import org.linkedarchi.platform.editing.CanonicalModelCodec
import org.linkedarchi.platform.editing.PublishedModelStore
import org.linkedarchi.platform.hosted.HostedTestRuntime.browser
import org.linkedarchi.platform.hosted.HostedTestRuntime.db
import org.linkedarchi.platform.hosted.HostedTestRuntime.mutate
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.jdbc.datasource.DriverManagerDataSource
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Adding a model to a workspace over HTTP (PD-29): who can, who can open the model afterwards, what is refused, and an
 * addition that was interrupted or sent twice. A stand-in codec checks the models, so the suite needs neither the kernel
 * nor la-gram.
 */
class HostedModelAdditionIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `an administrator adds a model once, and those who may open it can work on it at once`() {
        val codec = PassThroughCodec(Files.createDirectory(temporary.resolve("codec")))
        val gitRoot = Files.createDirectory(temporary.resolve("models"))
        val bundles = Files.createDirectory(temporary.resolve("bundles"))
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer, "--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.codec=${codec.entry}",
                    "--linked-archi.models.bundle-directory=$bundles", "--linked-archi.web.public-origin=$ORIGIN").use { app ->
                    db(postgres).use { db ->
                        seed(db, issuer.issuerUri)
                        val accounts = (ROLES.keys + "outsider").associateWith { browser(app) }
                        try {
                            val csrf = accounts.mapValues { (subject, browser) -> browser.login(issuer, subject) }
                            val site = Site(db, accounts, csrf, gitRoot, codec, bundles)
                            openToMembers(site)
                            openToOne(site)
                            onPublishedSet(site)
                            sentTwice(site)
                            interrupted(site)
                            refused(site)
                            tooLarge(site)
                        } finally {
                            accounts.values.forEach(HostedTestBrowser::close)
                        }
                    }
                }
            }
        }
    }

    /** Every member and every open invitation gets access as the role allows, and a service principal gets none (PD-23). */
    private fun openToMembers(site: Site) {
        val robot = site.send("admin", 201, "$WORKSPACE/service-principals", mapOf("name" to "Robot", "role" to "editor", "grants" to emptyList<Any>()),
            site.revision("service-principals")).required("created").text("key")
        for (role in listOf("viewer", "curator")) site.send("admin", 201, "$WORKSPACE/members/invitations",
            mapOf("email" to "new.$role@example.test", "role" to role, "grants" to emptyList<Any>()), site.revision("members"))

        site.codec.nameModels("""[{"value":"Shop","language":"en"}]""")
        val added = site.add("admin", 201, "shop", model("shop"))
        assertEquals(json.readTree("""{"id":"shop","workspaceId":"architecture","modelIri":"${NAMESPACE}shop/model",
            "names":[{"value":"Shop","language":"en"}]}"""), added)
        assertEquals(listOf("started", "succeeded"), site.audit("shop"))

        for ((subject, role) in ROLES) {
            val listed = site.accounts.getValue(subject).expect(200, "$WORKSPACE/models")
            assertEquals(listOf(added), listed.required("models").values().toList(), subject)
            for (flag in listOf("add", "manage")) assertEquals(role == "administrator", listed.required(flag).asBoolean(), "$subject $flag")
            assertEquals(setOf(ALL_GRAPHS to if (role in setOf("viewer", "analyst")) "{}" else ALL_GRAPHS), site.grants("shop", subject), subject)
        }
        assertEquals(setOf("viewer" to "{}", "curator" to ALL_GRAPHS), site.invitationGrants("shop"))
        val asRobot = mapOf("Authorization" to "Bearer $robot")
        val robotModels = site.accounts.getValue("outsider").let { json.readTree(it.expectResponse(200, "$WORKSPACE/models", headers = asRobot).body()) }
        assertEquals(json.readTree("""{"add":false,"manage":false,"models":[]}"""), robotModels)
        assertEquals(403, site.accounts.getValue("outsider").response("$WORKSPACE/models", "POST", request("robots", model("robots")), headers = asRobot).statusCode())

        // The model can be edited at once: an editor submits a change, and the administrator publishes it.
        val main = site.accounts.getValue("editor").expect(200, "$MODELS/shop/branches").required("branches").values().single()
        val review = site.send("editor", 201, "$MODELS/shop/branches/${main.text("id")}/change-sets", mapOf("baseVersion" to main.text("headVersion"),
            "removed" to part(""), "added" to part("<${NAMESPACE}shop/graph/semantic> { <${NAMESPACE}shop/cart> <urn:label> \"Cart\" . }\n")))
        site.send("admin", 201, "$MODELS/shop/reviews/${review.text("id")}/publish",
            mapOf("expectedHeadVersion" to main.text("headVersion"), "candidateSha256" to review.text("candidateSha256")))
    }

    private fun openToOne(site: Site) {
        site.add("admin", 201, "draft", model("draft"), access = "self")
        assertEquals(setOf("admin"), ROLES.keys.filter { site.grants("draft", it).isNotEmpty() }.toSet())
        assertEquals(emptySet<Pair<String, String>>(), site.invitationGrants("draft"))
        assertEquals(listOf("draft", "shop"), site.models("admin"))
        assertEquals(listOf("shop"), site.models("curator"))
        site.accounts.getValue("curator").expect(404, "$MODELS/draft/branches")
    }

    /** A model in the language of a set that the workspace published starts on that set (PD-16). */
    private fun onPublishedSet(site: Site) {
        val namespace = "$ORIGIN/meta/$TENANT/architecture/services/1.0.0/"
        val set = site.send("admin", 201, "$WORKSPACE/asset-bundles", mapOf("public" to true, "documents" to listOf("metamodel#Services", "onto#").map {
            mapOf("iri" to namespace + it, "name" to "services-${it.substringBefore('#')}.ttl",
                "content" to "<$namespace$it> a <http://www.w3.org/2002/07/owl#Ontology> .\n")
        }))
        val pin = mapOf("id" to set.text("id"), "sha256" to set.text("sha256"))
        site.add("admin", 201, "services", model("services"), extra = mapOf("assetBundle" to pin))
        val admin = site.accounts.getValue("admin")
        val main = admin.expect(200, "$MODELS/services/branches").required("branches").values().single()
        assertEquals(json.valueToTree<JsonNode>(pin), admin.expect(200, "$MODELS/services/versions/${main.text("headVersion")}").required("assetBundle"))
        // Another workspace has not published it, and a set is taken with its own digest only.
        for ((workspace, named) in listOf(OTHER_WORKSPACE to pin, WORKSPACE to pin + ("sha256" to "b".repeat(64))))
            assertEquals("invalid_asset_bundle", site.add("admin", 422, "services-2", model("services"), workspace = workspace,
                extra = mapOf("assetBundle" to named)).text("code"))
    }

    /** The same request again changes nothing, and an identifier is never taken from the model that has it. */
    private fun sentTwice(site: Site) {
        val first = site.add("admin", 201, "orders", model("orders"))
        val before = site.stored()
        assertEquals(first, site.add("admin", 200, "orders", model("orders")))
        assertEquals(listOf("started", "succeeded", "started", "repeated"), site.audit("orders"))
        for ((workspace, id, rdf) in listOf(
            Triple(WORKSPACE, "orders", model("orders", "<urn:label> \"Another\"")),
            // Somebody has published a change to this one since it was added.
            Triple(WORKSPACE, "shop", model("shop")),
            // Another workspace of the tenant has the model, and this administrator learns nothing else about it.
            Triple(OTHER_WORKSPACE, "orders", model("orders")),
        )) assertEquals("model_exists", site.add("admin", 409, id, rdf, workspace = workspace).text("code"))
        assertEquals(listOf("started", "rejected"), site.audit("orders").takeLast(2))
        assertEquals(before, site.stored())
    }

    /** The store and the database cannot change together. What an interruption leaves is completed by the same request. */
    private fun interrupted(site: Site) {
        // The model was stored, and the platform stopped before it wrote down whose it is.
        PublishedModelStore.git(site.gitRoot).use { store ->
            val checked = CanonicalModelCodec(site.codec.entry, site.bundles).check(model("ledger"), null, null)
            assertEquals(AddedModel.STORED, store.add(TENANT, "ledger", checked))
        }
        val before = site.stored()
        assertEquals("model_exists", site.add("admin", 409, "ledger", model("ledger", "<urn:label> \"Another\"")).text("code"))
        assertEquals(before, site.stored())
        site.add("admin", 201, "ledger", model("ledger"))
        assertEquals(1, site.accounts.getValue("viewer").expect(200, "$MODELS/ledger/branches").required("branches").size())

        // The store cannot be written: the database keeps nothing of the addition but the attempt.
        val without = site.stored()
        val folder = site.tenantFolders().single()
        val aside = Files.move(folder, temporary.resolve("aside"))
        Files.createFile(folder)
        try {
            assertEquals("unavailable", site.add("admin", 503, "fleet", model("fleet")).text("code"))
        } finally {
            Files.delete(folder)
            Files.move(aside, folder)
        }
        assertEquals(listOf("started", "failed"), site.audit("fleet"))
        assertEquals(without, site.stored())
        site.add("admin", 201, "fleet", model("fleet"))
    }

    private fun refused(site: Site) {
        val before = site.stored()
        val blocked = site.add("admin", 422, "broken", model("broken", "a <urn:breaks-a-rule>"))
        assertEquals("validation_failed", blocked.text("code"))
        assertEquals(json.readTree("""[{"severity":"Violation","message":"Less than 1 values","focusNode":"${NAMESPACE}broken/cart"}]"""),
            blocked.required("findings"))
        assertEquals("model_too_large", site.add("admin", 422, "large", model("large", "a <urn:too-large>")).text("code"))
        assertEquals("invalid_asset_bundle", site.add("admin", 422, "unknown-set", model("unknown-set"),
            extra = mapOf("assetBundle" to mapOf("id" to "a".repeat(64), "sha256" to "b".repeat(64)))).text("code"))
        // The model graph does not say what the model is.
        site.add("admin", 422, "nothing", "<${NAMESPACE}nothing/graph/model> { <urn:a> <urn:b> <urn:c> . }\n")

        for (subject in ROLES.keys - "admin") assertEquals("forbidden", site.add(subject, 403, "refused", model("refused")).text("code"), subject)
        assertEquals("not_found", site.add("outsider", 404, "refused", model("refused")).text("code"))
        for (body in listOf(
            "not JSON", "[]", "{}", request("refused", model("refused"), "everybody"), request("not valid", model("refused")),
            request("-refused", model("refused")), request("r".repeat(129), model("refused")),
            request("refused", model("refused"), extra = mapOf("backend" to "git")),
            request("refused", model("refused"), extra = mapOf("assetBundle" to "a".repeat(64))),
            json.writeValueAsString(mapOf("id" to "refused", "access" to "self", "rdf" to 7)),
        )) assertEquals("invalid_request", site.accounts.getValue("admin").expect(400, "$WORKSPACE/models", "POST", body, site.csrf.getValue("admin")).text("code"), body)
        assertEquals(before, site.stored())
        assertEquals(emptyList<String>(), listOf("broken", "large", "unknown-set", "nothing", "refused").flatMap(site::audit))
    }

    /** A model that has grown too large says so where it is changed and where it is exported, and not that the platform failed. */
    private fun tooLarge(site: Site) {
        val main = site.accounts.getValue("editor").expect(200, "$MODELS/ledger/branches").required("branches").values().single()
        val change = mapOf("baseVersion" to main.text("headVersion"), "removed" to part(""),
            "added" to part("<${NAMESPACE}ledger/graph/semantic> { <${NAMESPACE}ledger/cart> a <urn:too-large> . }\n"))
        assertEquals("model_too_large", site.send("editor", 422, "$MODELS/ledger/branches/${main.text("id")}/change-sets", change).text("code"))
        val script = Files.readString(site.codec.entry)
        try {
            Files.writeString(site.codec.entry, "process.exit(134);")
            val refused = json.readTree(site.accounts.getValue("viewer").expectResponse(503, "$MODELS/ledger/versions/${main.text("headVersion")}/turtle",
                headers = mapOf("Accept" to "text/turtle, application/json")).body())
            assertTrue(refused.text("message").contains("more memory than the platform may use"), refused.text("message"))
        } finally {
            Files.writeString(site.codec.entry, script)
        }
    }

    @Test
    fun `the settings name a store that the installation has, and leave the codec memory to work with`() {
        val jdbc = JdbcClient.create(DriverManagerDataSource())
        val git = Files.createDirectory(temporary.resolve("git"))
        val rdf4j = HostedModelStorageSettings.Rdf4j("http://127.0.0.1:9", "models")
        fun newModels(settings: HostedModelStorageSettings): String? = HostedModelBackends(settings, jdbc).use { it.newModels }
        assertEquals(null, newModels(HostedModelStorageSettings()))
        assertEquals("git", newModels(HostedModelStorageSettings(gitRoot = git)))
        assertEquals("rdf4j", newModels(HostedModelStorageSettings(rdf4j = rdf4j)))
        assertEquals("git", newModels(HostedModelStorageSettings(gitRoot = git, rdf4j = rdf4j)))
        assertEquals("rdf4j", newModels(HostedModelStorageSettings(gitRoot = git, rdf4j = rdf4j, newModels = "rdf4j")))
        for (named in listOf("rdf4j", "files")) {
            val failure = assertThrows(IllegalArgumentException::class.java) { newModels(HostedModelStorageSettings(gitRoot = git, newModels = named)) }
            assertTrue(failure.message.orEmpty().contains("'$named'"), failure.message)
        }
        assertThrows(IllegalArgumentException::class.java) { HostedModelStorageSettings(codecMemory = 255) }
        assertFalse(HostedModelStorageSettings(codecMemory = 256).codecMemory > 256)
    }

    /** The running installation, as its members and its database see it. */
    private class Site(val db: Connection, val accounts: Map<String, HostedTestBrowser>, val csrf: Map<String, HostedCsrf>, val gitRoot: Path,
                       val codec: PassThroughCodec, val bundles: Path) {
        fun add(subject: String, status: Int, id: String, rdf: String, access: String = "members", workspace: String = WORKSPACE,
                extra: Map<String, Any> = emptyMap()): JsonNode =
            accounts.getValue(subject).expect(status, "$workspace/models", "POST", request(id, rdf, access, extra), csrf.getValue(subject))

        fun send(subject: String, status: Int, path: String, body: Any, revision: String? = null): JsonNode =
            json.readTree(accounts.getValue(subject).expectResponse(status, path, "POST", json.writeValueAsString(body), csrf.getValue(subject),
                revision?.let { mapOf("If-Match" to "\"$it\"") }.orEmpty()).body())

        fun revision(list: String): String = accounts.getValue("admin").expect(200, "$WORKSPACE/$list").text("revision")

        fun models(subject: String): List<String> =
            accounts.getValue(subject).expect(200, "$WORKSPACE/models").required("models").values().map { it.text("id") }

        fun grants(model: String, subject: String): Set<Pair<String, String>> =
            rows("SELECT read_roles, write_roles FROM hosted_model_graph_grants WHERE model_id = ? AND subject = ?", model, subject)
                .map { it[0] to it[1] }.toSet()

        fun invitationGrants(model: String): Set<Pair<String, String>> = rows("""
            SELECT i.role, g.write_roles FROM workspace_invitation_grants g JOIN workspace_invitations i ON i.id = g.invitation_id
             WHERE g.model_id = ? AND g.read_roles = '$ALL_GRAPHS'
        """, model).map { it[0] to it[1] }.toSet()

        fun audit(model: String): List<String> =
            rows("SELECT outcome FROM audit_events WHERE action = 'workspace.model.add' AND model_id = ? ORDER BY id", model).map { it[0] }

        /** The models and the access to them in the database, and the models in the store. */
        fun stored(): List<Any> = listOf(
            rows("SELECT CAST(b AS text) FROM hosted_model_bindings b ORDER BY 1"), rows("SELECT CAST(g AS text) FROM hosted_model_graph_grants g ORDER BY 1"),
            rows("SELECT CAST(g AS text) FROM workspace_invitation_grants g ORDER BY 1"),
            tenantFolders().filter { Files.isDirectory(it) }.flatMap { folder -> Files.list(folder).use { it.map(Path::toString).sorted().toList() } })

        /** The Git store has a folder for each tenant, with a repository for each of its models. */
        fun tenantFolders(): List<Path> = Files.list(gitRoot).use { it.toList() }

        private fun rows(sql: String, vararg values: String): List<List<String>> = db.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(List(rows.metaData.columnCount) { rows.getString(it + 1) }) }
            }
        }
    }

    private fun seed(db: Connection, issuer: String) {
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", TENANT, "Additions")
        for (workspace in listOf("architecture", "logistics"))
            mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", TENANT, workspace, "Workspace $workspace")
        fun member(workspace: String, subject: String, role: String) =
            mutate(db, "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)",
                TENANT, workspace, issuer, subject, role)
        for (subject in ROLES.keys + "outsider") mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
        for ((subject, role) in ROLES) member("architecture", subject, role)
        member("logistics", "admin", "administrator")
        member("logistics", "outsider", "administrator")
    }

    private companion object {
        const val TENANT = "additions"
        const val WORKSPACE = "/api/v1/tenants/$TENANT/workspaces/architecture"
        const val OTHER_WORKSPACE = "/api/v1/tenants/$TENANT/workspaces/logistics"
        const val MODELS = "/api/v1/tenants/$TENANT/models"
        const val NAMESPACE = "https://example.org/additions/"
        const val ORIGIN = "https://platform.example.org"
        const val ALL_GRAPHS = "{model,semantic,views,provenance}"
        val ROLES = mapOf("admin" to "administrator", "curator" to "curator", "editor" to "editor", "analyst" to "analyst", "viewer" to "viewer")
        val json: JsonMapper = JsonMapper.builder().build()

        fun model(id: String, more: String? = null): String =
            "<$NAMESPACE$id/graph/model> { <$NAMESPACE$id/model> a <https://meta.linked.archi/core#Model>${more?.let { "; $it" } ?: ""} . }\n"

        fun request(id: String, rdf: String, access: String = "members", extra: Map<String, Any> = emptyMap()): String =
            json.writeValueAsString(mapOf("id" to id, "rdf" to rdf, "access" to access) + extra)

        fun part(trig: String) = mapOf("trig" to trig,
            "sha256" to HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(trig.toByteArray())))

        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())
    }
}
