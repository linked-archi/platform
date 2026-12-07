package org.linkedarchi.platform.hosted

import java.net.CookieManager
import java.net.CookiePolicy
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

class HostedIdentityIntegrationTest {
    @Test
    fun `OIDC sessions authorize workspace changes and retain audit across restart`() {
        val image = DockerImageName.parse(
            "postgres:18.7-bookworm@sha256:e742a2668255221388004f3a42b6150a2103f5054ab3a4a93ae9e4f01e551c35",
        ).asCompatibleSubstituteFor("postgres")
        PostgreSQLContainer(image).use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer).use { app ->
                    db(postgres).use { seed(it, issuer.issuerUri) }
                    exercise(app, postgres, issuer)
                }
                start(postgres, issuer).use { app ->
                    browser(app).use { admin ->
                        admin.login(issuer, "admin")
                        val detail = admin.expect(200, detailPath)
                        assertEquals(updatedName, detail.required("name").asString())
                        assertEquals("administrator", detail.required("role").asString())
                    }
                    db(postgres).use { assertAudit(it, issuer.issuerUri) }
                }
            }
        }
    }

    private fun exercise(app: ConfigurableApplicationContext, postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer) {
        browser(app).use { anonymous ->
            anonymous.expect(401, sessionPath)
            anonymous.expect(401, listPath)
        }
        browser(app).use { outsider ->
            outsider.login(issuer, "outsider")
            assertWorkspaces(outsider.expect(200, listPath), emptyList())
            outsider.expect(404, detailPath)
            val own = outsider.expect(200, "/api/v1/tenants/other/workspaces/architecture")
            assertEquals("Other tenant architecture", own.required("name").asString())
        }
        browser(app).use { editor ->
            val csrf = editor.login(issuer, "editor")
            val detail = editor.expect(200, detailPath)
            assertEquals("editor", detail.required("role").asString())
            editor.expect(403, detailPath, "PATCH", renameJson, csrf)
        }
        browser(app).use { viewer ->
            val viewerCsrf = viewer.login(issuer, "viewer")
            assertWorkspaces(viewer.expect(200, listPath), listOf("architecture"))
            val detail = viewer.expect(200, detailPath)
            assertEquals("viewer", detail.required("role").asString())
            assertEquals("four-eyes", detail.required("reviewPolicy").asString())
            viewer.expect(404, "$listPath/restricted")
            viewer.expect(404, "/api/v1/tenants/other/workspaces/architecture")
            viewer.expect(403, detailPath, "PATCH", renameJson, viewerCsrf)

            browser(app).use { admin ->
                val csrf = admin.login(issuer, "admin")
                assertWorkspaces(admin.expect(200, listPath), listOf("architecture", "restricted"))
                admin.expect(403, detailPath, "PATCH", renameJson)
                admin.expect(403, detailPath, "PATCH", renameJson, csrf.copy(token = "invalid-token"))
                assertEquals("Architecture", admin.expect(200, detailPath).required("name").asString())
                val changed = admin.expect(200, detailPath, "PATCH", renameJson, csrf)
                assertEquals(updatedName, changed.required("name").asString())
                assertEquals("four-eyes", changed.required("reviewPolicy").asString())
                admin.expect(403, "/logout", "POST")
                admin.expect(204, "/logout", "POST", csrf = csrf)
                admin.expect(401, sessionPath)
            }

            assertEquals(updatedName, viewer.expect(200, detailPath).required("name").asString())
            db(postgres).use { connection ->
                assertAudit(connection, issuer.issuerUri)
                mutate(connection, "DELETE FROM workspace_memberships WHERE tenant_id = ? AND workspace_id = ? AND issuer = ? AND subject = ?",
                    "test", "architecture", issuer.issuerUri, "viewer")
            }
            assertEquals("viewer", viewer.expect(200, sessionPath).required("subject").asString())
            assertWorkspaces(viewer.expect(200, listPath), emptyList())
            viewer.expect(404, detailPath)
        }
        browser(app).use { badIssuer ->
            badIssuer.rejectLogin(issuer, tokenIssuer = "https://wrong-issuer.example", audience = issuer.clientId)
        }
        browser(app).use { badAudience ->
            badAudience.rejectLogin(issuer, tokenIssuer = issuer.issuerUri, audience = "wrong-audience")
        }
    }

    private fun seed(db: Connection, issuer: String) {
        db.autoCommit = false
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", "test", "Test tenant")
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", "other", "Other tenant")
        val insertWorkspace = "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)"
        mutate(db, insertWorkspace, "test", "architecture", "Architecture")
        mutate(db, insertWorkspace, "test", "restricted", "Restricted")
        mutate(db, insertWorkspace, "other", "architecture", "Other tenant architecture")
        for (subject in listOf("viewer", "editor", "admin", "outsider")) {
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
        }
        val insertMembership = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
        mutate(db, insertMembership, "test", "architecture", issuer, "viewer", "viewer")
        mutate(db, insertMembership, "test", "architecture", issuer, "editor", "editor")
        mutate(db, insertMembership, "test", "architecture", issuer, "admin", "administrator")
        mutate(db, insertMembership, "test", "restricted", issuer, "admin", "administrator")
        mutate(db, insertMembership, "other", "architecture", issuer, "outsider", "viewer")
        db.commit()
    }

    private fun assertAudit(db: Connection, issuer: String) {
        db.prepareStatement("""
            SELECT tenant_id, workspace_id, actor_issuer, actor_subject, occurred_at
            FROM audit_events WHERE action = 'workspace.rename' AND outcome = 'succeeded'
        """.trimIndent()).use { statement ->
            statement.executeQuery().use { rows ->
                assertTrue(rows.next(), "The successful rename has a durable audit record")
                assertEquals("test", rows.getString("tenant_id"))
                assertEquals("architecture", rows.getString("workspace_id"))
                assertEquals(issuer, rows.getString("actor_issuer"))
                assertEquals("admin", rows.getString("actor_subject"))
                assertTrue(rows.getTimestamp("occurred_at") != null)
                assertTrue(!rows.next(), "The rename is recorded exactly once")
            }
        }
    }

    private fun start(postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer): ConfigurableApplicationContext =
        SpringApplicationBuilder(HostedPlatformApp::class.java).run(
            "--server.port=0",
            "--server.servlet.session.cookie.secure=false",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
            "--spring.security.oauth2.client.provider.platform.issuer-uri=${issuer.issuerUri}",
            "--spring.security.oauth2.client.registration.platform.client-id=${issuer.clientId}",
            "--spring.security.oauth2.client.registration.platform.client-secret=${issuer.clientSecret}",
            "--spring.security.oauth2.client.registration.platform.redirect-uri={baseUrl}/login/oauth2/code/{registrationId}",
        ).also { issuer.allowRedirect(port(it)) }

    private fun port(app: ConfigurableApplicationContext): Int = app.environment.getRequiredProperty("local.server.port").toInt()

    private fun browser(app: ConfigurableApplicationContext): Browser = Browser(URI("http://127.0.0.1:${port(app)}"))

    private fun db(postgres: PostgreSQLContainer): Connection =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password)

    private fun mutate(db: Connection, sql: String, vararg values: String) {
        db.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            assertEquals(1, statement.executeUpdate())
        }
    }

    private fun assertWorkspaces(response: JsonNode, ids: List<String>) {
        val workspaces = response.required("workspaces")
        assertTrue(workspaces.isArray)
        val actual = workspaces.values().map { requireNotNull(it.required("id").stringValue()) }
        assertEquals(ids.sorted(), actual.sorted())
    }

    private class Browser(private val base: URI) : AutoCloseable {
        private val cookies = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
        private val client = HttpClient.newBuilder().cookieHandler(cookies)
            .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(10)).build()

        fun login(issuer: SyntheticOidcIssuer, subject: String): Csrf {
            issuer.selectUser(subject)
            val callback = completeLogin(issuer)
            assertEquals(302, callback.statusCode(), callback.body())
            assertEquals(sessionPath, redirect(callback).path)
            val session = expect(200, sessionPath)
            assertEquals(issuer.issuerUri, session.required("issuer").asString())
            assertEquals(subject, session.required("subject").asString())
            assertTrue(cookies.cookieStore.cookies.any { it.name == "JSESSIONID" && it.isHttpOnly }, "Session is carried by an HTTP-only cookie")
            val csrf = Csrf(session.required("csrfHeader").asString(), session.required("csrfToken").asString())
            assertTrue(csrf.header.isNotBlank() && csrf.token.isNotBlank())
            return csrf
        }

        fun rejectLogin(issuer: SyntheticOidcIssuer, tokenIssuer: String, audience: String) {
            issuer.selectUser("viewer", issuer = tokenIssuer, audience = audience)
            val callback = completeLogin(issuer)
            assertTrue(callback.statusCode() == 401 ||
                (callback.statusCode() == 302 && redirect(callback).query?.contains("error") == true),
                "Invalid ID token was not refused at login (${callback.statusCode()})")
            expect(401, sessionPath)
        }

        private fun completeLogin(issuer: SyntheticOidcIssuer): HttpResponse<String> {
            val start = send(base.resolve("/oauth2/authorization/platform"), "GET")
            assertEquals(302, start.statusCode(), start.body())
            val authorization = redirect(start)
            val issuerUrl = URI(issuer.issuerUri)
            assertEquals(issuerUrl.scheme, authorization.scheme)
            assertEquals(issuerUrl.authority, authorization.authority)
            val authorized = send(authorization, "GET")
            assertEquals(302, authorized.statusCode(), authorized.body())
            val callback = redirect(authorized)
            assertEquals(base.authority, callback.authority)
            assertEquals("/login/oauth2/code/platform", callback.path)
            return send(callback, "GET")
        }

        fun expect(status: Int, path: String, method: String = "GET", body: String? = null, csrf: Csrf? = null): JsonNode {
            val response = send(base.resolve(path), method, body, csrf)
            assertEquals(status, response.statusCode(), "$method $path: ${response.body()}")
            return if (response.body().isEmpty()) json.nullNode() else json.readTree(response.body())
        }

        private fun send(uri: URI, method: String, body: String? = null, csrf: Csrf? = null): HttpResponse<String> {
            val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15)).header("Accept", "application/json")
            if (csrf != null) request.header(csrf.header, csrf.token)
            val publisher = if (body == null) HttpRequest.BodyPublishers.noBody() else {
                request.header("Content-Type", "application/json")
                HttpRequest.BodyPublishers.ofString(body)
            }
            return client.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
        }

        private fun redirect(response: HttpResponse<String>): URI =
            response.uri().resolve(response.headers().firstValue("Location").orElseThrow())

        override fun close() = client.close()
    }

    private data class Csrf(val header: String, val token: String)

    private companion object {
        val json: JsonMapper = JsonMapper.builder().build()
        const val sessionPath = "/api/v1/session"
        const val listPath = "/api/v1/tenants/test/workspaces"
        const val detailPath = "$listPath/architecture"
        const val updatedName = "Enterprise architecture"
        const val renameJson = """{"name":"$updatedName"}"""
    }
}
