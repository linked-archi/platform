package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.util.concurrent.CompletableFuture
import org.junit.jupiter.api.Assertions.assertEquals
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
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Turning editing on for a model that an operator imported, and removing a model, over HTTP (PD-30): who can, who can
 * open and change the model afterwards, what an operator brings back, and what is refused. A stand-in codec checks the
 * models, so the suite needs neither the kernel nor la-gram.
 */
class HostedModelManagementIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `an administrator turns editing on for an imported model, and removes a model that an operator can bring back`() {
        val codec = PassThroughCodec(Files.createDirectory(temporary.resolve("codec")))
        val (gitRoot, outbox, bundles) = listOf("models", "outbox", "bundles").map { Files.createDirectory(temporary.resolve(it)) }
        val identity = Files.writeString(temporary.resolve("identity"), "")
        val knownHosts = Files.writeString(temporary.resolve("known-hosts"), "")
        val repository = "--linked-archi.git.repositories[0]"
        val store = listOf("--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.bundle-directory=$bundles")
        val editing = "--linked-archi.models.codec=${codec.entry}"
        val connected = listOf("--linked-archi.git.outbox-root=$outbox", "--linked-archi.git.known-hosts=$knownHosts",
            "$repository.tenant-id=$TENANT", "$repository.model-id=connected", "$repository.identity-file=$identity",
            "$repository.work-url=ssh://git@git.example.org/work", "$repository.publication-url=ssh://git@git.example.org/published")
        PublishedModelStore.git(gitRoot).use { models ->
            val checker = CanonicalModelCodec(codec.entry, bundles)
            for (id in MODELS) assertEquals(AddedModel.STORED, models.add(TENANT, id, checker.check(model(id), null, null)))
        }
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer, *(store + connected + editing).toTypedArray()).use { app ->
                    db(postgres).use { db ->
                        seed(db, issuer.issuerUri)
                        val accounts = (ROLES.keys + "outsider").associateWith { browser(app) }
                        try {
                            val site = Site(db, accounts, accounts.mapValues { (subject, browser) -> browser.login(issuer, subject) })
                            editingForAll(site)
                            editingWithGrants(site)
                            removed(site, issuer.issuerUri)
                            broughtBack(site)
                            refused(site)
                            atTheSameTime(site, postgres)
                        } finally {
                            accounts.values.forEach(HostedTestBrowser::close)
                        }
                    }
                }
                withoutCodec(postgres, issuer, store)
            }
        }
    }

    /** The model was open to every member, so each keeps reading it, and those whose role changes models can change it. */
    private fun editingForAll(site: Site) {
        site.invite("viewer")
        site.invite("curator", """{"modelId":"imported","readRoles":["model"],"writeRoles":[]}""")
        site.robot()
        // The analyst reads the diagrams alone, and the second editor is denied the model.
        site.grant("imported", "analyst", "{model,views}", "{}")
        site.grant("imported", "colleague", "{}", "{}")
        assertEquals(false, site.access("editor", "imported").required("propose").asBoolean())

        val answer = json.readTree("""{"id":"imported","workspaceId":"architecture","modelIri":"${NAMESPACE}imported/model",
            "editingEnabled":true,"requireGraphGrants":true}""")
        assertEquals(answer, site.enable("admin", 200, "imported"))
        assertEquals(setOf(
            listOf("admin", ALL_GRAPHS, ALL_GRAPHS), listOf("deputy", ALL_GRAPHS, ALL_GRAPHS), listOf("curator", ALL_GRAPHS, ALL_GRAPHS),
            listOf("editor", ALL_GRAPHS, ALL_GRAPHS), listOf("colleague", "{}", "{}"), listOf("analyst", "{model,views}", "{}"),
            listOf("viewer", ALL_GRAPHS, "{}"),
        ), site.grants("imported"))
        assertEquals(setOf(listOf("viewer", ALL_GRAPHS, "{}"), listOf("curator", "{model}", "{}")), site.invitationGrants("imported").toSet())
        assertEquals(true, site.access("editor", "imported").required("propose").asBoolean())
        assertEquals(false, site.access("viewer", "imported").required("propose").asBoolean())
        // The answer also says what each role does with searches (PD-32). The analyst reads a part of this model, and
        // has none.
        fun searches(subject: String) = site.access(subject, "imported").get("searches")
            ?.let { flags -> listOf("add", "share", "manage").map { flags.required(it).asBoolean() } }
        assertEquals(listOf(listOf(true, true, true), listOf(true, true, true), listOf(true, true, false), listOf(true, false, false), null),
            listOf("admin", "curator", "editor", "viewer", "analyst").map(::searches))
        site.accounts.getValue("colleague").expect(404, "$TENANT_PATH/models/imported/branches")
        assertEquals(true, site.directory().required("models").values().single { it.text("id") == "imported" }.required("editingEnabled").asBoolean())

        // The same request again changes nothing, and does not give back access that was taken away meanwhile.
        mutate(site.db, "DELETE FROM hosted_model_graph_grants WHERE model_id = 'imported' AND subject = 'curator'")
        assertEquals(answer, site.enable("admin", 200, "imported"))
        assertTrue(site.grants("imported").none { it.first() == "curator" })
        assertEquals(listOf(listOf("workspace.model.update", "admin", "succeeded", """{"editingEnabled": "true"}""")), site.audit("imported"))
    }

    /** The model was open only to those with access of their own, so nobody else gets any. */
    private fun editingWithGrants(site: Site) {
        site.grant("restricted", "admin", ALL_GRAPHS, ALL_GRAPHS)
        site.enable("admin", 200, "restricted")
        assertEquals(setOf(listOf("admin", ALL_GRAPHS, ALL_GRAPHS)), site.grants("restricted"))
        assertEquals(emptyList<List<String>>(), site.invitationGrants("restricted"))
        assertEquals(true, site.access("admin", "restricted").required("propose").asBoolean())
    }

    /** Nobody finds a removed model any more, on any list or under its own address. Its data and its access stay. */
    private fun removed(site: Site, issuer: String) {
        val reports = "$TENANT_PATH/models/imported/report-definitions"
        site.send("admin", 201, reports, """{"name":"Unowned","assets":"${"a".repeat(64)}","definition":{"kind":"question"}}""",
            site.accounts.getValue("admin").expect(200, reports).text("revision"))
        val robots = site.accounts.getValue("admin").expect(200, "$WORKSPACE/service-principals")
        site.send("admin", 200, "$WORKSPACE/service-principals/${robots.required("servicePrincipals").single().text("id")}",
            """{"name":"Robot","role":"viewer","grants":[{"modelId":"imported","readRoles":["model"],"writeRoles":[]}]}""", robots.text("revision"), "PUT")
        val access = site.grants("imported")

        site.remove("admin", 204, "imported")
        for (subject in ROLES.keys) {
            assertTrue("imported" !in site.models(subject), subject)
            site.accounts.getValue(subject).expect(404, "$TENANT_PATH/models/imported/branches")
        }
        for (path in listOf("editing-access", "report-definitions")) site.accounts.getValue("admin").expect(404, "$TENANT_PATH/models/imported/$path")
        for (list in listOf("members", "service-principals"))
            assertTrue("imported" !in site.accounts.getValue("admin").expect(200, "$WORKSPACE/$list").toString(), list)
        assertEquals("not_found", site.remove("admin", 404, "imported").text("code"))
        assertEquals("not_found", site.enable("admin", 404, "imported").text("code"))
        assertEquals(listOf(listOf("workspace.model.update", "admin", "succeeded", """{"editingEnabled": "true"}"""),
            listOf("workspace.model.remove", "admin", "succeeded", "{}")), site.audit("imported"))
        assertEquals(listOf(listOf(issuer, "admin")),
            site.rows("SELECT removed_by_issuer, removed_by_subject FROM hosted_model_bindings WHERE model_id = 'imported' AND removed_at IS NOT NULL"))

        // The identifier stays taken, and the administrator learns by which model.
        val taken = site.send("admin", 409, "$WORKSPACE/models", json.writeValueAsString(mapOf("id" to "imported", "rdf" to model("imported"), "access" to "self")))
        assertEquals("model_exists", taken.text("code"))
        assertTrue(taken.text("message").contains("was removed"), taken.text("message"))
        assertEquals(access, site.grants("imported"))
    }

    /** Members change meanwhile: those who stay find their access again, and those who left or joined have none. */
    private fun broughtBack(site: Site) {
        val shop = """{"modelId":"shop","readRoles":["model"],"writeRoles":[]}"""
        fun member(subject: String) = site.directory().required("members").values().single { it.text("subject") == subject }.text("id")
        site.send("admin", 200, "$WORKSPACE/members/${member("editor")}", """{"role":"editor","grants":[$shop]}""", site.directory().text("revision"), "PUT")
        val robots = site.accounts.getValue("admin").expect(200, "$WORKSPACE/service-principals")
        site.send("admin", 200, "$WORKSPACE/service-principals/${robots.required("servicePrincipals").single().text("id")}",
            """{"name":"Robot","role":"viewer","grants":[$shop]}""", robots.text("revision"), "PUT")
        site.send("admin", 200, "$WORKSPACE/members/${member("viewer")}", null, site.directory().text("revision"), "DELETE")
        site.send("admin", 200, "$WORKSPACE/members", """{"subject":"viewer","role":"viewer","grants":[$shop]}""", site.directory().text("revision"))
        assertEquals(listOf("shop"), site.models("viewer"))

        // What docs/hosted-foundation.md has an operator run.
        mutate(site.db, """
            UPDATE hosted_model_bindings
            SET removed_at = NULL, removed_by_issuer = NULL, removed_by_subject = NULL
            WHERE tenant_id = '$TENANT' AND model_id = 'imported'
        """)
        assertEquals(listOf("imported", "shop"), site.models("editor"))
        assertEquals(true, site.access("editor", "imported").required("propose").asBoolean())
        assertEquals(listOf("shop"), site.models("viewer"))
        assertEquals("Unowned", site.accounts.getValue("admin").expect(200, "$TENANT_PATH/models/imported/report-definitions")
            .required("definitions").single().text("name"))
        assertEquals(listOf("imported", "shop"), site.accounts.getValue("admin").expect(200, "$WORKSPACE/service-principals")
            .required("servicePrincipals").single().required("grants").values().map { it.text("modelId") })

        // Whoever leaves for good loses the access to a removed model too.
        site.remove("admin", 204, "imported")
        site.send("admin", 200, "$WORKSPACE/service-principals/${robots.required("servicePrincipals").single().text("id")}", null,
            site.accounts.getValue("admin").expect(200, "$WORKSPACE/service-principals").text("revision"), "DELETE")
        assertEquals(setOf("admin", "deputy", "editor", "colleague", "analyst"), site.grants("imported").map { it.first() }.toSet())
    }

    private fun refused(site: Site) {
        val before = site.state()
        for (subject in ROLES.filterValues { it != "administrator" }.keys) {
            // The answer does not tell them which models there are.
            for (id in listOf("shop", "unknown")) {
                assertEquals("forbidden", site.enable(subject, 403, id).text("code"), subject)
                assertEquals("forbidden", site.remove(subject, 403, id).text("code"), subject)
            }
        }
        // The outsider administers another workspace of the tenant, and learns nothing about this one there or here.
        for (workspace in listOf(WORKSPACE, OTHER_WORKSPACE)) {
            assertEquals("not_found", site.enable("outsider", 404, "shop", workspace).text("code"))
            assertEquals("not_found", site.remove("outsider", 404, "shop", workspace).text("code"))
        }
        for (body in listOf("{}", """{"editingEnabled":false}""", """{"editingEnabled":null}"""))
            assertEquals("invalid_request", site.send("admin", 400, "$WORKSPACE/models/shop", body, method = "PATCH").text("code"), body)
        site.accounts.getValue("admin").expect(403, "$WORKSPACE/models/shop", "DELETE")
        assertEquals("model_connected_to_git", site.remove("admin", 409, "connected").text("code"))
        // The second administrator opens no other model, although the workspace has more.
        site.db.createStatement().use { it.executeUpdate("DELETE FROM hosted_model_graph_grants WHERE subject = 'deputy' AND model_id <> 'shop'") }
        val narrowed = site.state()
        assertEquals("last_model", site.remove("deputy", 409, "shop").text("code"))
        assertEquals(narrowed, site.state())
        assertEquals(before.first(), narrowed.first())
    }

    /** Two administrators' requests that would each leave the other model as the last one cannot both succeed. */
    private fun atTheSameTime(site: Site, postgres: PostgreSQLContainer) {
        val answers = db(postgres).use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.executeQuery("SELECT id FROM workspaces WHERE id = 'architecture' FOR UPDATE").close() }
            val requests = listOf("shop", "restricted").map { id ->
                CompletableFuture.supplyAsync { site.accounts.getValue("admin").response("$WORKSPACE/models/$id", "DELETE", csrf = site.csrf.getValue("admin")).statusCode() }
            }
            // Both hold their own model and wait for the workspace.
            val waiting = "SELECT CAST(count(*) AS text) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND query LIKE '%FOR UPDATE OF w, m%'"
            val limit = System.nanoTime() + 10_000_000_000
            while (site.rows(waiting).single().single() != "2") {
                assertTrue(System.nanoTime() < limit, "The two requests do not wait for the workspace")
                Thread.sleep(20)
            }
            holder.commit()
            requests.map { it.get() }
        }
        assertEquals(listOf(204, 409), answers.sorted())
        assertEquals(1, site.models("admin").size)
    }

    /** Nobody could edit the model, so the request is refused and nobody's access changes. */
    private fun withoutCodec(postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer, store: List<String>) {
        start(postgres, issuer, *store.toTypedArray()).use { app ->
            browser(app).use { admin ->
                val csrf = admin.login(issuer, "admin")
                assertEquals("unavailable", admin.expect(503, "$WORKSPACE/models/connected", "PATCH", """{"editingEnabled":true}""", csrf).text("code"))
                val listed = admin.expect(200, "$WORKSPACE/models")
                assertEquals(listOf(false, true), listOf("add", "manage").map { listed.required(it).asBoolean() })
            }
        }
    }

    /** The running installation, as its members and its database see it. */
    private class Site(val db: Connection, val accounts: Map<String, HostedTestBrowser>, val csrf: Map<String, HostedCsrf>) {
        fun send(subject: String, status: Int, path: String, body: String?, revision: String? = null, method: String = "POST"): JsonNode {
            val answer = accounts.getValue(subject).expectResponse(status, path, method, body, csrf.getValue(subject),
                revision?.let { mapOf("If-Match" to "\"$it\"") }.orEmpty()).body()
            return if (answer.isEmpty()) json.nullNode() else json.readTree(answer)
        }

        fun enable(subject: String, status: Int, id: String, workspace: String = WORKSPACE) =
            send(subject, status, "$workspace/models/$id", """{"editingEnabled":true}""", method = "PATCH")

        fun remove(subject: String, status: Int, id: String, workspace: String = WORKSPACE) =
            send(subject, status, "$workspace/models/$id", null, method = "DELETE")

        fun directory(): JsonNode = accounts.getValue("admin").expect(200, "$WORKSPACE/members")

        fun access(subject: String, id: String): JsonNode = accounts.getValue(subject).expect(200, "$TENANT_PATH/models/$id/editing-access")

        fun models(subject: String): List<String> =
            accounts.getValue(subject).expect(200, "$WORKSPACE/models").required("models").values().map { it.text("id") }

        fun invite(role: String, grant: String = "") = send("admin", 201, "$WORKSPACE/members/invitations",
            """{"email":"new.$role@example.test","role":"$role","grants":[$grant]}""", directory().text("revision"))

        fun robot() = send("admin", 201, "$WORKSPACE/service-principals", """{"name":"Robot","role":"viewer","grants":[]}""",
            accounts.getValue("admin").expect(200, "$WORKSPACE/service-principals").text("revision"))

        fun grant(model: String, subject: String, read: String, write: String) = mutate(db, """
            INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            SELECT '$TENANT', ?, issuer, subject, CAST(? AS text[]), CAST(? AS text[]) FROM principals WHERE subject = ?
        """, model, read, write, subject)

        fun grants(model: String): Set<List<String>> =
            rows("SELECT subject, read_roles, write_roles FROM hosted_model_graph_grants WHERE model_id = '$model'").toSet()

        fun invitationGrants(model: String): List<List<String>> = rows("""
            SELECT i.role, g.read_roles, g.write_roles FROM workspace_invitation_grants g JOIN workspace_invitations i ON i.id = g.invitation_id
             WHERE g.model_id = '$model'
        """)

        fun audit(model: String): List<List<String>> =
            rows("SELECT action, actor_subject, outcome, details FROM audit_events WHERE action LIKE 'workspace.model.%' AND model_id = '$model' ORDER BY id")

        /** The models with their settings, the access to them, and the audit trail. */
        fun state(): List<List<List<String>>> = listOf("hosted_model_bindings", "hosted_model_graph_grants", "audit_events")
            .map { rows("SELECT CAST(t AS text) FROM $it t ORDER BY 1") }

        fun rows(sql: String): List<List<String>> = db.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                buildList { while (rows.next()) add(List(rows.metaData.columnCount) { rows.getString(it + 1) }) }
            }
        }
    }

    /** An operator has stored and bound the models. `imported` and `shop` are open to every member, and the others need access of one's own. */
    private fun seed(db: Connection, issuer: String) {
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", TENANT, "Management")
        for (workspace in listOf("architecture", "logistics"))
            mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", TENANT, workspace, "Workspace $workspace")
        for (subject in ROLES.keys + "outsider") mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
        for ((subject, role) in ROLES + ("outsider" to "administrator"))
            mutate(db, "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)",
                TENANT, if (subject == "outsider") "logistics" else "architecture", issuer, subject, role)
        for (id in MODELS) mutate(db, """
            INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, require_graph_grants)
            VALUES (?, ?, 'architecture', ?, 'git', CAST(? AS boolean))
        """, TENANT, id, "$NAMESPACE$id/model", (id != "imported" && id != "shop").toString())
    }

    private companion object {
        const val TENANT = "management"
        const val TENANT_PATH = "/api/v1/tenants/$TENANT"
        const val WORKSPACE = "$TENANT_PATH/workspaces/architecture"
        const val OTHER_WORKSPACE = "$TENANT_PATH/workspaces/logistics"
        const val NAMESPACE = "https://example.org/management/"
        const val ALL_GRAPHS = "{model,semantic,views,provenance}"
        val MODELS = listOf("connected", "imported", "restricted", "shop")
        val ROLES = mapOf("admin" to "administrator", "deputy" to "administrator", "curator" to "curator", "editor" to "editor",
            "colleague" to "editor", "analyst" to "analyst", "viewer" to "viewer")
        val json: JsonMapper = JsonMapper.builder().build()

        fun model(id: String): String = "<$NAMESPACE$id/graph/model> { <$NAMESPACE$id/model> a <https://meta.linked.archi/core#Model> . }\n"

        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())
    }
}
