package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.linkedarchi.platform.editing.CanonicalModelCodec
import org.linkedarchi.platform.editing.PublishedModelStore
import org.linkedarchi.platform.hosted.HostedTestRuntime.browser
import org.linkedarchi.platform.hosted.HostedTestRuntime.db
import org.linkedarchi.platform.hosted.HostedTestRuntime.mutate
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.json.JsonMapper

/**
 * How a person finds a model (PD-27): the list of a workspace's models with the names that the models give themselves,
 * and the model that the Workspace page opens when its address names none. A stand-in codec gives the names, so the suite
 * needs neither the kernel nor la-gram.
 */
class HostedModelListIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `a workspace's models are listed with their names, to an account that reads the graph that holds them`() {
        val codec = PassThroughCodec(Files.createDirectory(temporary.resolve("codec")))
        val gitRoot = Files.createDirectory(temporary.resolve("models"))
        val bundles = Files.createDirectory(temporary.resolve("bundles"))
        val (main, head) = PublishedModelStore.git(gitRoot).use { store ->
            fun import(id: String, names: String?): Pair<String, String> {
                codec.nameModels(names)
                val branch = store.provisionNormalized(NAMED, id, model(id), "trig", CanonicalModelCodec(codec.entry, bundles),
                    "la-gram-bundled")
                return branch.getValue("id") as String to branch.getValue("headVersion") as String
            }
            import("nameless", "[]")
            // The versions that an earlier release stored do not record the model's names.
            import("earlier", null)
            import("moved", """[{"value":"Moved"}]""")
            import("shop", """[{"value":"Shop","language":"en"},{"value":"Boutique","language":"fr"}]""")
        }
        SyntheticOidcIssuer().use { issuer ->
            start(postgres, issuer, "--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.codec=${codec.entry}",
                "--linked-archi.models.bundle-directory=$bundles").use { app ->
                db(postgres).use { db ->
                    db.autoCommit = false
                    tenant(db, NAMED, issuer.issuerUri, "admin", "editor", "analyst")
                    workspace(db, NAMED, "architecture", issuer.issuerUri, "admin" to "administrator", "editor" to "editor",
                        "analyst" to "analyst")
                    for (id in listOf("earlier", "nameless")) bind(db, NAMED, id, "architecture")
                    // The store holds another model under this identifier, and nothing at all under the next one.
                    bind(db, NAMED, "moved", "architecture", iri = "${NAMESPACE}elsewhere/model")
                    bind(db, NAMED, "lost", "architecture")
                    bind(db, NAMED, "shop", "architecture", editable = true)
                    for (subject in listOf("admin", "editor")) grant(db, NAMED, "shop", issuer.issuerUri, subject, ALL_GRAPHS, ALL_GRAPHS)
                    // The analyst does not read the shop's model graph, which holds its names.
                    grant(db, NAMED, "shop", issuer.issuerUri, "analyst", "{semantic}")
                    db.commit()
                }
                val browsers = List(3) { browser(app) }
                try {
                    val (admin, editor, analyst) = browsers
                    val adminCsrf = admin.login(issuer, "admin")
                    val editorCsrf = editor.login(issuer, "editor")
                    analyst.login(issuer, "analyst")
                    val shop = listOf("en" to "Shop", "fr" to "Boutique")
                    // One model that cannot be read leaves the list as it is, without that model's names.
                    val others = mapOf("earlier" to null, "lost" to null, "moved" to null, "nameless" to emptyList<Pair<String?, String>>())
                    assertEquals(others + ("shop" to shop), names(admin))
                    assertEquals(others + ("shop" to null), names(analyst))

                    // The list shows a new name once the change that gives it is published on main.
                    codec.nameModels("""[{"value":"Web shop"}]""")
                    val review = editor.expect(201, "$SHOP_PATH/branches/$main/change-sets", "POST", json.writeValueAsString(mapOf(
                        "baseVersion" to head, "removed" to part(""), "added" to part(
                            "<${NAMESPACE}shop/graph/semantic> { <${NAMESPACE}shop/cart> <urn:label> \"Cart\" . }\n"))), editorCsrf)
                    assertEquals(others + ("shop" to shop), names(admin))
                    admin.expect(201, "$SHOP_PATH/reviews/${review.required("id").asString()}/publish", "POST", json.writeValueAsString(mapOf(
                        "expectedHeadVersion" to head, "candidateSha256" to review.required("candidateSha256").asString())), adminCsrf)
                    assertEquals(others + ("shop" to listOf(null to "Web shop")), names(admin))
                    assertEquals(others + ("shop" to null), names(analyst))
                } finally {
                    browsers.forEach(HostedTestBrowser::close)
                }
            }
        }
    }

    @Test
    fun `the Workspace page without a model in its address opens the configured model, or the first that the account reads`() {
        val build = SyntheticWorkspaceBuild(temporary)
        SyntheticOidcIssuer().use { issuer ->
            start(postgres, issuer, *build.settings(LANDING, "shop")).use { app ->
                db(postgres).use { db ->
                    db.autoCommit = false
                    tenant(db, LANDING, issuer.issuerUri, "editor", "analyst", "viewer", "outsider")
                    workspace(db, LANDING, "architecture", issuer.issuerUri, "editor" to "editor", "analyst" to "analyst")
                    workspace(db, LANDING, "logistics", issuer.issuerUri, "analyst" to "analyst", "viewer" to "viewer")
                    for (id in listOf("orders", "shop")) bind(db, LANDING, id, "architecture")
                    for (id in listOf("depot", "fleet")) bind(db, LANDING, id, "logistics")
                    // The analyst is a member of the configured model's workspace, and may read nothing of that model.
                    grant(db, LANDING, "shop", issuer.issuerUri, "analyst", "{}")
                    db.commit()
                }
                fun <T> signedIn(subject: String, work: (HostedTestBrowser) -> T): T = browser(app).use { account ->
                    account.login(issuer, subject)
                    work(account)
                }
                signedIn("editor") { editor ->
                    assertEquals("shop", opened(editor, "/workspace/"))
                    assertEquals("orders", opened(editor, "/workspace/?model=orders"))
                    assertEquals("orders", opened(editor, "/workspace/?tenant=$LANDING&model=orders"))
                    // An address that names a model is never answered with another one.
                    assertEquals(404, editor.status("/workspace/?model=depot", headers = PAGE))
                    assertEquals(404, editor.status("/workspace/?tenant=$NAMED", headers = PAGE))
                    assertEquals(400, editor.status("/workspace/?model=not%20valid", headers = PAGE))
                    assertEquals(400, editor.status("/workspace/?tenant=not%20valid", headers = PAGE))
                }
                // The first model is the first of the first workspace, both by their identifiers.
                signedIn("analyst") { assertEquals("orders", opened(it, "/workspace/")) }
                signedIn("viewer") { assertEquals("depot", opened(it, "/workspace/")) }
                signedIn("outsider") { assertEquals(404, it.status("/workspace/", headers = PAGE)) }

                // The model that the account chose goes before both, and never before the one that an address names (PD-31).
                browser(app).use { analyst ->
                    val csrf = analyst.login(issuer, "analyst")
                    val settings = "/api/v1/tenants/$LANDING/account"
                    fun choose(model: String) {
                        val revision = analyst.expect(200, settings).required("revision").asString()
                        analyst.expectResponse(200, settings, "PATCH", """{"settings":{"firstModel":"$model"}}""", csrf,
                            mapOf("If-Match" to "\"$revision\""))
                    }
                    choose("fleet")
                    assertEquals("fleet", opened(analyst, "/workspace/"))
                    assertEquals("fleet", opened(analyst, "/workspace/?tenant=$LANDING"))
                    assertEquals("depot", opened(analyst, "/workspace/?model=depot"))
                    // Without access to the chosen model, the page opens what it opens for an account that chose none.
                    db(postgres).use { mutate(it, "UPDATE hosted_model_bindings SET removed_at = now(), removed_by_issuer = ?, " +
                        "removed_by_subject = 'viewer' WHERE model_id = 'fleet'", issuer.issuerUri) }
                    assertEquals("orders", opened(analyst, "/workspace/"))
                }
            }
        }
    }

    /**
     * The names of each model in the list, by the model's identifier: pairs of a language and a name, in the list's order.
     * They are null for a model that is listed without names.
     */
    private fun names(account: HostedTestBrowser): Map<String, List<Pair<String?, String>>?> =
        account.expect(200, "/api/v1/tenants/$NAMED/workspaces/architecture/models").required("models").values().associate { model ->
            assertEquals("architecture", model.required("workspaceId").asString())
            assertFalse(model.has("names") && model.required("names").isNull, "A model without names has no such field")
            model.required("id").asString() to model.get("names")?.values()?.map { name ->
                name.get("language")?.asString() to name.required("value").asString()
            }
        }

    /** The model that the page at [address] opens. */
    private fun opened(account: HostedTestBrowser, address: String): String {
        val page = account.expectResponse(200, address, headers = PAGE).body().decodeToString()
        return checkNotNull(Regex("data-tenant=\"$LANDING\" data-model=\"([^\"]*)\"").find(page)) { page }.groupValues[1]
    }

    private fun tenant(db: Connection, tenant: String, issuer: String, vararg subjects: String) {
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Tenant $tenant")
        for (subject in subjects) mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
    }

    private fun workspace(db: Connection, tenant: String, id: String, issuer: String, vararg members: Pair<String, String>) {
        mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", tenant, id, "Workspace $id")
        for ((subject, role) in members) mutate(db, """INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role)
            VALUES (?, ?, ?, ?, ?)""", tenant, id, issuer, subject, role)
    }

    /** Binds a model to a workspace. Its members read a model without a grant, unless it is [editable]. */
    private fun bind(db: Connection, tenant: String, id: String, workspace: String, iri: String = "$NAMESPACE$id/model",
                     editable: Boolean = false) =
        mutate(db, """INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled,
            require_graph_grants) VALUES (?, ?, ?, ?, 'git', ?::boolean, ?::boolean)""", tenant, id, workspace, iri, "$editable", "$editable")

    private fun grant(db: Connection, tenant: String, model: String, issuer: String, subject: String, read: String, write: String = "{}") =
        mutate(db, """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (?, ?, ?, ?, ?::text[], ?::text[])""", tenant, model, issuer, subject, read, write)

    companion object {
        /** The tenants of the two tests, which share a database. */
        private const val NAMED = "named"
        private const val LANDING = "landing"
        private const val NAMESPACE = "https://example.org/test/"
        private const val SHOP_PATH = "/api/v1/tenants/$NAMED/models/shop"
        private const val ALL_GRAPHS = "{model,semantic,views,provenance}"
        private val PAGE = mapOf("Accept" to "text/html")
        private val json: JsonMapper = JsonMapper.builder().build()
        private val postgres: PostgreSQLContainer = postgres()

        private fun model(id: String): String =
            "<$NAMESPACE$id/graph/model> { <$NAMESPACE$id/model> a <https://meta.linked.archi/core#Model> . }\n"

        private fun part(trig: String) = mapOf("trig" to trig,
            "sha256" to HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(trig.toByteArray())))

        @JvmStatic
        @BeforeAll
        fun startDatabase() = postgres.start()

        @JvmStatic
        @AfterAll
        fun stopDatabase() = postgres.stop()
    }
}
