package org.linkedarchi.platform.hosted

import java.sql.Connection
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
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

/** The names that members see of each other, and what an account sets for itself (PD-31). */
class HostedAccountIntegrationTest {
    @Test
    fun `an account has the provider's name until it sets its own, and keeps its settings while it is a member`() {
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                issuer.nameOf = { subject ->
                    when (subject) {
                        "editor" -> "Erin  Example "
                        // Some identity providers give the address as the name, and others give no name.
                        "viewer" -> "viewer@example.test"
                        "analyst" -> null
                        else -> "Example $subject"
                    }
                }
                start(postgres, issuer).use { app ->
                    db(postgres).use { seed(it, issuer.issuerUri) }
                    names(app, issuer)
                    settings(app, postgres, issuer)
                    removal(app, postgres, issuer)
                }
            }
        }
    }

    private fun names(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer) {
        browser(app).use { it.expect(401, ACCOUNT) }
        browser(app).use { viewer ->
            viewer.login(issuer, "viewer")
            assertFalse(viewer.expect(200, SESSION).has("name"), "An address is no name")
            assertEquals(setOf("revision", "settings"), viewer.expect(200, ACCOUNT).propertyNames().toSet())
        }
        browser(app).use { analyst ->
            analyst.login(issuer, "analyst")
            assertFalse(analyst.expect(200, SESSION).has("name"))
        }
        browser(app).use { editor ->
            browser(app).use { admin ->
                val csrf = editor.login(issuer, "editor")
                admin.login(issuer, "admin")
                assertEquals("Erin Example", editor.expect(200, SESSION).text("name"))
                var account = editor.expect(200, ACCOUNT)
                assertEquals(listOf("Erin Example", "Erin Example"), listOf(account.text("name"), account.text("providerName")))
                assertFalse(account.has("chosenName"))
                val listed = admin.expect(200, MEMBERS)
                assertEquals(mapOf("admin" to "Example admin", "editor" to "Erin Example", "viewer" to null, "analyst" to null), names(listed))

                account = change(editor, 200, """{"chosenName":" Erin   of Architecture "}""", csrf, account.text("revision"))
                assertEquals(listOf("Erin of Architecture", "Erin of Architecture", "Erin Example"),
                    listOf("name", "chosenName", "providerName").map { account.text(it) })
                assertEquals("Erin of Architecture", editor.expect(200, SESSION).text("name"))
                val renamed = admin.expect(200, MEMBERS)
                assertEquals("Erin of Architecture", names(renamed)["editor"])
                assertEquals(listed.text("revision"), renamed.text("revision"), "A member's name refuses no administrator's change")

                // The name stands beside what the account shares, and the revision of the list does not change with it.
                val shared = editor.expectResponse(201, REPORTS, "POST", """{"name":"Roadmap","assets":"$ASSETS","definition":{"kind":"roadmap"}}""",
                    csrf, mapOf("If-Match" to "\"${editor.expect(200, REPORTS).text("revision")}\"")).body().let(json::readTree)
                assertEquals("Erin of Architecture", shared.required("definitions").single().text("authorName"))

                // The next sign-in brings the provider's new name, and the chosen one still goes first until it is cleared.
                issuer.nameOf = { "Erin Provider" }
                browser(app).use { it.login(issuer, "editor") }
                val beforeSignIn = account.text("revision")
                account = editor.expect(200, ACCOUNT)
                assertEquals(beforeSignIn, account.text("revision"), "A sign-in on another page refuses no change on this one")
                assertEquals(listOf("Erin of Architecture", "Erin Provider"), listOf(account.text("name"), account.text("providerName")))
                account = change(editor, 200, """{"chosenName":null}""", csrf, account.text("revision"))
                assertFalse(account.has("chosenName"))
                assertEquals("Erin Provider", account.text("name"))
                val reports = editor.expect(200, REPORTS)
                assertEquals("Erin Provider", reports.required("definitions").single().text("authorName"))
                assertEquals(shared.text("revision"), reports.text("revision"))

                for (invalid in listOf("\"\"", "\"   \"", "\"erin@example.test\"", "\"${"n".repeat(81)}\"", "\"Erin\\u202eExample\"",
                        "\"Erin\\u0000\"", "\"Erin\\u0007Example\"", "\"…\"", "7", "[\"Erin\"]"))
                    assertEquals("invalid_request", change(editor, 400, """{"chosenName":$invalid}""", csrf, account.text("revision")).text("code"), invalid)
            }
        }
    }

    private fun settings(app: ConfigurableApplicationContext, postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer) {
        // The settings are a member's. A tenant where the account is no member answers as an unknown one does.
        browser(app).use { outsider ->
            val csrf = outsider.login(issuer, "outsider")
            val answers = listOf(ACCOUNT, "/api/v1/tenants/nowhere/account").map { outsider.response(it) }
            assertEquals(listOf(404, 404), answers.map { it.statusCode() })
            assertEquals(1, answers.map { it.body().decodeToString() }.distinct().size)
            change(outsider, 404, """{"chosenName":"Olga"}""", csrf, "0".repeat(64))
            assertEquals(200, outsider.status("/api/v1/tenants/other/account"))
        }
        browser(app).use { first ->
            browser(app).use { second ->
                val csrf = first.login(issuer, "viewer")
                val secondCsrf = second.login(issuer, "viewer")
                val answer = first.expectResponse(200, ACCOUNT)
                var account = json.readTree(answer.body())
                val untouched = account.text("revision")
                assertEquals(listOf("\"$untouched\"", "no-store"), listOf("ETag", "Cache-Control").map { answer.headers().firstValue(it).orElse("") })
                assertEquals(0, account.required("settings").size())

                change(first, 403, """{"settings":{"formats":"en-GB"}}""", null, untouched)
                assertEquals("revision_required", change(first, 428, """{"settings":{"formats":"en-GB"}}""", csrf, null).text("code"))
                for (invalid in listOf("{}", "[]", "", "{\"settings\":", """{"settings":[]}""", """{"settings":null}""", """{"name":"Vera"}""",
                        """{"settings":{"language":"en"}}""", """{"settings":{"formats":"en-GB","formats":"de"}}""",
                        """{"settings":{"formats":"english"}}""", """{"settings":{"formats":7}}""", """{"settings":{"firstModel":"not a model"}}""",
                        """{"settings":{"firstModel":"${"m".repeat(70 * 1024)}"}}"""))
                    assertEquals("invalid_request", change(first, 400, invalid, csrf, untouched).text("code"), invalid.take(80))
                // The account cannot choose a model that it cannot open, and the answer does not tell whether there is one.
                assertEquals(1, listOf("secret", "unknown").map {
                    change(first, 400, """{"settings":{"firstModel":"$it"}}""", csrf, untouched)
                }.distinct().size)
                assertEquals(untouched, first.expect(200, ACCOUNT).text("revision"), "A refused change leaves the settings alone")

                account = change(first, 200, """{"settings":{"firstModel":"shop","formats":"en-GB"}}""", csrf, untouched)
                assertEquals(json.readTree("""{"firstModel":"shop","formats":"en-GB"}"""), account.required("settings"))
                // The second page still shows the settings from before. Its change is refused, and works after a reload.
                assertEquals("account_changed", change(second, 412, """{"settings":{"formats":"de"}}""", secondCsrf, untouched).text("code"))
                account = change(second, 200, """{"settings":{"formats":"de"},"chosenName":"Vera"}""", secondCsrf, second.expect(200, ACCOUNT).text("revision"))
                assertEquals(json.readTree("""{"firstModel":"shop","formats":"de"}"""), account.required("settings"))
                assertEquals("Vera", account.text("name"))

                // A setting that a later version of the platform wrote is not answered, and a change leaves it there.
                db(postgres).use { mutate(it, "UPDATE account_settings SET settings = settings || '{\"later\":true}' WHERE subject = ?", "viewer") }
                account = change(first, 200, """{"settings":{"firstModel":null}}""", csrf, first.expect(200, ACCOUNT).text("revision"))
                assertEquals(json.readTree("""{"formats":"de"}"""), account.required("settings"))
                db(postgres).use {
                    assertEquals(1, count(it, "SELECT count(*) FROM account_settings WHERE settings = '{\"formats\":\"de\",\"later\":true}'"))
                    assertEquals(0, count(it, "SELECT count(*) FROM audit_events WHERE actor_subject = 'viewer'"))
                }
            }
        }
    }

    private fun removal(app: ConfigurableApplicationContext, postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer) {
        fun kept(subject: String) = db(postgres).use { connection ->
            count(connection, "SELECT count(*) FROM account_settings WHERE subject = '$subject'") to
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT email, COALESCE(chosen_name, provider_name) FROM principals WHERE subject = '$subject'")
                        .use { rows -> rows.next(); rows.getString(1) to rows.getString(2) }
                }
        }
        browser(app).use { admin ->
            val csrf = admin.login(issuer, "admin")
            browser(app).use { editor ->
                val editorCsrf = editor.login(issuer, "editor")
                change(editor, 200, """{"settings":{"firstModel":"shop"}}""", editorCsrf, editor.expect(200, ACCOUNT).text("revision"))
                // The editor is a member of two workspaces of the tenant, so the settings stay when it leaves the first.
                remove(admin, MEMBERS, issuer, "editor", csrf)
                assertEquals(1 to ("editor@example.test" to "Erin Provider"), kept("editor"))
                editor.expect(200, ACCOUNT)
                remove(admin, MEMBERS.replace("architecture", "restricted"), issuer, "editor", csrf)
                assertEquals(0 to (null to "Erin Provider"), kept("editor"))
                editor.expect(404, ACCOUNT)
            }
            // What the account shared still names it, also after it signs in again without a workspace.
            browser(app).use { editor ->
                issuer.nameOf = { "Erin Elsewhere" }
                editor.login(issuer, "editor")
                assertEquals("Erin Provider", editor.expect(200, SESSION).text("name"))
            }
            assertEquals("Erin Provider", admin.expect(200, REPORTS).required("definitions").single().text("authorName"))
            assertEquals(null to "Erin Provider", kept("editor").second)
        }
    }

    @Test
    fun `a name has letters or digits on one line and cannot hold an address`() {
        assertEquals("Zoë Example", personName("Zoe\u0308\u00a0 Example\n"))
        assertEquals("山田 太郎", personName("山田　太郎"))
        assertEquals("n".repeat(80), personName("n".repeat(80)))
        // A letter outside the basic plane is one character, though Kotlin counts two.
        assertEquals("𝒜".repeat(80), personName("𝒜".repeat(80)))
        for (refused in listOf(null, "", " ", "—", "n".repeat(81), "erin@example.test", "erin＠example.test", "erin﹫example.test",
                "Erin\u200fExample", "Erin\u2066Example", "Erin\u0000", "Erin\u001bExample", "Erin\ud800"))
            assertNull(personName(refused), refused)
    }

    private fun remove(admin: HostedTestBrowser, members: String, issuer: SyntheticOidcIssuer, subject: String, csrf: HostedCsrf) {
        val member = HostedPrincipal(issuer.issuerUri, subject).editingActorId()
        admin.expectResponse(200, "$members/$member", "DELETE", csrf = csrf,
            headers = mapOf("If-Match" to "\"${admin.expect(200, members).text("revision")}\""))
    }

    private fun change(browser: HostedTestBrowser, status: Int, body: String, csrf: HostedCsrf?, revision: String?): JsonNode {
        val headers = if (revision == null) emptyMap() else mapOf("If-Match" to "\"$revision\"")
        return json.readTree(browser.expectResponse(status, ACCOUNT, "PATCH", body, csrf, headers).body())
    }

    /** The name of each member that an administrator sees, by the account's subject. It is null for a member without one. */
    private fun names(directory: JsonNode): Map<String, String?> =
        directory.required("members").values().associate { it.text("subject") to it.get("name")?.asString() }

    private fun JsonNode.text(field: String): String = required(field).asString()

    private fun count(db: Connection, sql: String): Int = db.createStatement().use { statement ->
        statement.executeQuery(sql).use { rows -> rows.next(); rows.getInt(1) }
    }

    private fun seed(db: Connection, issuer: String) {
        db.autoCommit = false
        for (tenant in listOf("test", "other")) mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Tenant $tenant")
        for ((tenant, workspace) in listOf("test" to "architecture", "test" to "restricted", "other" to "architecture"))
            mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", tenant, workspace, "Workspace $workspace")
        for (subject in listOf("viewer", "analyst", "editor", "admin", "outsider"))
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
        val membership = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
        for ((subject, role) in listOf("viewer" to "viewer", "analyst" to "analyst", "editor" to "editor", "admin" to "administrator"))
            mutate(db, membership, "test", "architecture", issuer, subject, role)
        for ((subject, role) in listOf("editor" to "viewer", "admin" to "administrator"))
            mutate(db, membership, "test", "restricted", issuer, subject, role)
        mutate(db, membership, "other", "architecture", issuer, "outsider", "viewer")
        val binding = """INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
            VALUES (?, ?, ?, ?, 'git', ?::boolean, ?::boolean)"""
        mutate(db, binding, "test", "shop", "architecture", "https://example.org/shop", "false", "false")
        mutate(db, binding, "test", "secret", "restricted", "https://example.org/secret", "false", "false")
        db.commit()
    }

    private companion object {
        const val SESSION = "/api/v1/session"
        const val ACCOUNT = "/api/v1/tenants/test/account"
        const val MEMBERS = "/api/v1/tenants/test/workspaces/architecture/members"
        const val REPORTS = "/api/v1/tenants/test/models/shop/report-definitions"
        const val ASSETS = "a8e6be7c7c2d7fafeddf7fb8497293a8bf0b7cd391824594256bc563805e41b3"
        val json: JsonMapper = JsonMapper.builder().build()
    }
}
