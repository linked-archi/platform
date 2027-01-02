package org.linkedarchi.platform.hosted

import java.sql.Connection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.linkedarchi.platform.hosted.HostedTestRuntime.browser
import org.linkedarchi.platform.hosted.HostedTestRuntime.db
import org.linkedarchi.platform.hosted.HostedTestRuntime.mutate
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

class HostedReportDefinitionsIntegrationTest {
    @Test
    fun `members share report definitions for a model they read whole`() {
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer).use { app ->
                    db(postgres).use { seed(it, issuer.issuerUri) }
                    exercise(app, postgres, issuer)
                }
            }
        }
    }

    private fun exercise(app: ConfigurableApplicationContext, postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer) {
        fun id(subject: String) = HostedPrincipal(issuer.issuerUri, subject).editingActorId()
        val stale = "0".repeat(64)

        browser(app).use { it.expect(401, shop) }
        browser(app).use { outsider ->
            val csrf = outsider.login(issuer, "outsider")
            outsider.expect(404, shop)
            change(outsider, 404, "POST", shop, question("Unshown elements"), csrf, stale)
        }
        // An account that reads only some of the model's graphs has no part in its report definitions.
        browser(app).use { scoped ->
            val csrf = scoped.login(issuer, "scoped-editor")
            assertEquals("forbidden", scoped.expect(403, shop).required("code").asString())
            change(scoped, 403, "POST", shop, question("Unshown elements"), csrf, stale)
        }

        var created = ""
        browser(app).use { viewer ->
            browser(app).use { editor ->
                browser(app).use { second ->
                    browser(app).use { curator ->
                        val viewerCsrf = viewer.login(issuer, "viewer")
                        val csrf = editor.login(issuer, "editor")
                        val secondCsrf = second.login(issuer, "git-editor")
                        val curatorCsrf = curator.login(issuer, "curator")

                        // Whoever reads the whole model reads the list. Sharing takes more than a viewer.
                        val listed = viewer.expectResponse(200, shop)
                        var list = json.readTree(listed.body())
                        var revision = list.required("revision").asString()
                        assertEquals("\"$revision\"", listed.headers().firstValue("ETag").orElseThrow())
                        assertEquals(0, list.required("definitions").size())
                        change(viewer, 403, "POST", shop, question("Unshown elements"), viewerCsrf, revision)
                        // An analyst shares a definition and removes it again, as an editor does (PD-32).
                        browser(app).use { analyst ->
                            val analystCsrf = analyst.login(issuer, "analyst")
                            assertEquals(revision, analyst.expect(200, shop).required("revision").asString())
                            val shared = change(analyst, 201, "POST", shop, question("Shared by an analyst"), analystCsrf, revision)
                            assertEquals(id("analyst"), shared.required("definitions").single().required("authorId").asString())
                            val one = "$shop/${shared.required("created").asString()}"
                            change(viewer, 403, "DELETE", one, null, viewerCsrf, shared.required("revision").asString())
                            revision = change(analyst, 200, "DELETE", one, null, analystCsrf, shared.required("revision").asString())
                                .required("revision").asString()
                        }

                        // A change needs the session's CSRF token, the list's revision and a record the platform can keep.
                        change(editor, 403, "POST", shop, question("Unshown elements"), null, revision)
                        change(editor, 428, "POST", shop, question("Unshown elements"), csrf, null)
                        assertEquals("report_definitions_changed",
                            change(editor, 412, "POST", shop, question("Unshown elements"), csrf, "1".repeat(64)).required("code").asString())
                        val deep = """{"kind":"question","a":{"b":{"c":{"d":{"e":true}}}}}"""
                        for (invalid in listOf(
                            """{"assets":"$assets","definition":{"kind":"roadmap","tableOnly":true}}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":"roadmap"},"shared":true}""",
                            """{"name":" Roadmap","assets":"$assets","definition":{"kind":"roadmap"}}""",
                            """{"name":7,"assets":"$assets","definition":{"kind":"roadmap"}}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":7}}""",
                            """{"name":"","assets":"$assets","definition":{"kind":"roadmap"}}""",
                            """{"name":"${"n".repeat(121)}","assets":"$assets","definition":{"kind":"roadmap"}}""",
                            """{"name":"Road\u0007map","assets":"$assets","definition":{"kind":"roadmap"}}""",
                            """{"name":"Roadmap","assets":"${assets.uppercase()}","definition":{"kind":"roadmap"}}""",
                            """{"name":"Roadmap","assets":"$assets","definition":["roadmap"]}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"tableOnly":true}}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":"Road map"}}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":"roadmap","scale":1.5}}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":"roadmap","scale":99999999999999999999}}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":"roadmap","note":"a\u0000b"}}""",
                            """{"name":"Roadmap","assets":"$assets","definition":$deep}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":"roadmap","note":"${"n".repeat(17 * 1024)}"}}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":"roadmap","kind":"quality"}}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":"roadmap"}} trailing""",
                            """["Roadmap"]""",
                        )) assertEquals("invalid_request", change(editor, 400, "POST", shop, invalid, csrf, revision).required("code").asString(), invalid)
                        change(editor, 400, "POST", shop, """{"name":"Roadmap","assets":"$assets","definition":{"kind":"roadmap","note":"${"n".repeat(70 * 1024)}"}}""", csrf, revision)
                        assertEquals(revision, viewer.expect(200, shop).required("revision").asString())

                        // The definition comes back as it was given, under the account that shared it.
                        val added = editor.expectResponse(201, shop, "POST", question("Unshown elements"), csrf, mapOf("If-Match" to "\"$revision\""))
                        list = json.readTree(added.body())
                        assertEquals("\"${list.required("revision").asString()}\"", added.headers().firstValue("ETag").orElseThrow())
                        created = list.required("created").asString()
                        var definition = list.required("definitions").single()
                        assertEquals(listOf(created, "Unshown elements", assets, id("editor")),
                            listOf("id", "name", "assets", "authorId").map { definition.required(it).asString() })
                        assertTrue(definition.required("own").asBoolean())
                        assertEquals(json.readTree(questionDefinition), definition.required("definition"))
                        assertTrue(definition.required("createdAt").asString().matches(Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ")))
                        change(editor, 412, "POST", shop, question("Another"), csrf, revision)
                        revision = list.required("revision").asString()

                        definition = viewer.expect(200, shop).required("definitions").single()
                        assertFalse(definition.required("own").asBoolean())
                        assertEquals(0, viewer.expect(200, legacy).required("definitions").size())

                        // One name once, whatever its case.
                        assertEquals("report_definition_exists",
                            change(second, 409, "POST", shop, question("UNSHOWN elements"), secondCsrf, revision).required("code").asString())
                        list = change(second, 201, "POST", shop, """{"name":"Quality","assets":"$assets","definition":{"kind":"quality","severity":""}}""", secondCsrf, revision)
                        val quality = list.required("created").asString()
                        assertEquals(listOf("Quality", "Unshown elements"), list.required("definitions").values().map { it.required("name").asString() })
                        revision = list.required("revision").asString()

                        // An editor removes its own definition; a curator or an administrator removes any.
                        change(viewer, 403, "DELETE", "$shop/$created", null, viewerCsrf, revision)
                        change(second, 403, "DELETE", "$shop/$created", null, secondCsrf, revision)
                        change(editor, 403, "DELETE", "$shop/$created", null, null, revision)
                        change(editor, 428, "DELETE", "$shop/$created", null, csrf, null)
                        change(editor, 412, "DELETE", "$shop/$created", null, csrf, stale)
                        change(editor, 404, "DELETE", "$shop/00000000-0000-4000-8000-000000000000", null, csrf, revision)
                        change(editor, 404, "DELETE", "$shop/not-a-definition", null, csrf, revision)
                        change(editor, 404, "DELETE", "$legacy/$created", null, csrf, editor.expect(200, legacy).required("revision").asString())
                        list = change(curator, 200, "DELETE", "$shop/$quality", null, curatorCsrf, revision)
                        assertEquals(listOf("Unshown elements"), list.required("definitions").values().map { it.required("name").asString() })
                        revision = list.required("revision").asString()

                        // The author keeps the right to remove only while it may still share.
                        db(postgres).use { mutate(it, "UPDATE workspace_memberships SET role = 'viewer' WHERE subject = ?", "editor") }
                        change(editor, 403, "DELETE", "$shop/$created", null, csrf, revision)
                        change(editor, 403, "POST", shop, question("Another"), csrf, revision)
                        db(postgres).use { mutate(it, "UPDATE workspace_memberships SET role = 'editor' WHERE subject = ?", "editor") }
                        list = change(editor, 200, "DELETE", "$shop/$created", null, csrf, revision)
                        assertEquals(0, list.required("definitions").size())

                        // A model keeps a bounded number of definitions.
                        db(postgres).use { connection ->
                            connection.prepareStatement("""
                                INSERT INTO hosted_report_definitions (tenant_id, model_id, id, name, assets, definition, author_issuer, author_subject)
                                SELECT 'test', 'legacy', gen_random_uuid(), 'Report ' || n, ?, '{"kind":"roadmap"}'::jsonb, ?, 'editor'
                                  FROM generate_series(1, 200) AS n
                            """.trimIndent()).use {
                                it.setString(1, assets)
                                it.setString(2, issuer.issuerUri)
                                assertEquals(200, it.executeUpdate())
                            }
                        }
                        val full = editor.expect(200, legacy)
                        assertEquals(200, full.required("definitions").size())
                        assertEquals("report_definition_limit", change(editor, 409, "POST", legacy, question("One more"), csrf,
                            full.required("revision").asString()).required("code").asString())
                    }
                }
            }
        }

        db(postgres).use { connection ->
            assertEquals(1, count(connection, """SELECT count(*) FROM audit_events
                WHERE action = 'model.report-definition.add' AND actor_subject = 'editor' AND model_id = 'shop'
                  AND workspace_id = 'architecture' AND outcome = 'succeeded'
                  AND details->>'definition' = '$created' AND details->>'name' = 'Unshown elements'"""))
            assertEquals(3, count(connection, "SELECT count(*) FROM audit_events WHERE action = 'model.report-definition.add'"))
            assertEquals(1, count(connection, """SELECT count(*) FROM audit_events
                WHERE action = 'model.report-definition.remove' AND actor_subject = 'curator'
                  AND details->>'name' = 'Quality' AND details->>'author' = '${id("git-editor")}'"""))
            assertEquals(3, count(connection, "SELECT count(*) FROM audit_events WHERE action = 'model.report-definition.remove'"))
            // Removing the model's binding removes its definitions with it.
            connection.createStatement().use { it.executeUpdate("DELETE FROM hosted_model_bindings WHERE model_id = 'legacy'") }
            assertEquals(0, count(connection, "SELECT count(*) FROM hosted_report_definitions"))
        }
    }

    private fun change(browser: HostedTestBrowser, status: Int, method: String, path: String, body: String?,
                       csrf: HostedCsrf?, revision: String?): JsonNode {
        val headers = if (revision == null) emptyMap() else mapOf("If-Match" to "\"$revision\"")
        val response = browser.expectResponse(status, path, method, body, csrf, headers)
        return if (response.body().isEmpty()) json.nullNode() else json.readTree(response.body())
    }

    private fun count(db: Connection, sql: String): Int = db.createStatement().use { statement ->
        statement.executeQuery(sql).use { rows -> rows.next(); rows.getInt(1) }
    }

    private fun seed(db: Connection, issuer: String) {
        db.autoCommit = false
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", "test", "Test tenant")
        val workspace = "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)"
        mutate(db, workspace, "test", "architecture", "Architecture")
        mutate(db, workspace, "test", "restricted", "Restricted")
        val membership = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
        for ((subject, role) in listOf("viewer" to "viewer", "analyst" to "analyst", "editor" to "editor", "git-editor" to "editor",
                "scoped-editor" to "editor", "curator" to "curator", "admin" to "administrator")) {
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
            mutate(db, membership, "test", "architecture", issuer, subject, role)
        }
        mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, "outsider")
        mutate(db, membership, "test", "restricted", issuer, "outsider", "administrator")
        val binding = """INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
            VALUES (?, ?, ?, ?, 'git', ?::boolean, ?::boolean)"""
        mutate(db, binding, "test", "shop", "architecture", "https://example.org/shop", "true", "true")
        mutate(db, binding, "test", "legacy", "architecture", "https://example.org/legacy", "false", "false")
        val grant = """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (?, ?, ?, ?, ?::text[], ?::text[])"""
        for (subject in listOf("viewer", "analyst", "curator", "admin"))
            mutate(db, grant, "test", "shop", issuer, subject, "{model,semantic,views,provenance}", "{}")
        for (subject in listOf("editor", "git-editor"))
            mutate(db, grant, "test", "shop", issuer, subject, "{model,semantic,views,provenance}", "{model,semantic,views}")
        mutate(db, grant, "test", "shop", issuer, "scoped-editor", "{model}", "{model}")
        db.commit()
    }

    private companion object {
        const val shop = "/api/v1/tenants/test/models/shop/report-definitions"
        const val legacy = "/api/v1/tenants/test/models/legacy/report-definitions"
        const val assets = "a8e6be7c7c2d7fafeddf7fb8497293a8bf0b7cd391824594256bc563805e41b3"
        const val questionDefinition = """{"kind":"question","iri":"https://example.org/questions#unshown","bindings":{"scope":"https://example.org/shop","other":""},"tableOnly":false}"""
        val json: JsonMapper = JsonMapper.builder().build()

        fun question(name: String) = """{"name":"$name","assets":"$assets","definition":$questionDefinition}"""
    }
}
