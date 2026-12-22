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

class HostedIdentityIntegrationTest {
    @Test
    fun `OIDC sessions authorize workspace changes and retain audit across restart`() {
        postgres().use { postgres ->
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
                        assertEquals("optional", detail.required("reviewPolicy").asString())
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
            // The session gives the address that the identity provider verified, so that a page can say who is
            // signed in (TEN-02).
            assertEquals("editor@example.test", editor.expect(200, sessionPath).required("email").asString())
            val detail = editor.expect(200, detailPath)
            assertEquals("editor", detail.required("role").asString())
            editor.expect(403, detailPath, "PATCH", renameJson, csrf)
            editor.expect(403, detailPath, "PATCH", optionalJson, csrf)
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
                admin.expect(403, detailPath, "PATCH", optionalJson)
                admin.expect(400, detailPath, "PATCH", """{"reviewPolicy":"optional"}""", csrf)
                admin.expect(400, detailPath, "PATCH", """{"reviewPolicy":"unknown","expectedReviewPolicy":"four-eyes"}""", csrf)
                assertEquals("optional", admin.expect(200, detailPath, "PATCH", optionalJson, csrf).required("reviewPolicy").asString())
                admin.expect(409, detailPath, "PATCH", """{"name":"Stale","expectedReviewPolicy":"four-eyes","reviewPolicy":"self-publish"}""", csrf)
                assertEquals("four-eyes", admin.expect(200, "$listPath/restricted").required("reviewPolicy").asString())
                admin.expect(403, "/logout", "POST")
                // This issuer has no address that ends its session, so the browser goes straight to the signed-out page.
                assertEquals("/signed-out", admin.signOut(csrf))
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
        browser(app).use { unverified ->
            unverified.login(issuer, "unverified")
            assertFalse(unverified.expect(200, sessionPath).has("email"), "the session gives an address that is not verified")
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
        db.createStatement().use { statement ->
            statement.executeQuery("""SELECT actor_subject, details->>'previous', details->>'current'
                FROM audit_events WHERE action = 'workspace.review-policy'""").use { rows ->
                assertTrue(rows.next())
                assertEquals("admin", rows.getString(1))
                assertEquals("four-eyes", rows.getString(2))
                assertEquals("optional", rows.getString(3))
                assertTrue(!rows.next())
            }
        }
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

    private fun assertWorkspaces(response: JsonNode, ids: List<String>) {
        val workspaces = response.required("workspaces")
        assertTrue(workspaces.isArray)
        val actual = workspaces.values().map { requireNotNull(it.required("id").stringValue()) }
        assertEquals(ids.sorted(), actual.sorted())
    }

    private companion object {
        const val sessionPath = "/api/v1/session"
        const val listPath = "/api/v1/tenants/test/workspaces"
        const val detailPath = "$listPath/architecture"
        const val updatedName = "Enterprise architecture"
        const val optionalJson = """{"expectedReviewPolicy":"four-eyes","reviewPolicy":"optional"}"""
        const val renameJson = """{"name":"$updatedName"}"""
    }
}
