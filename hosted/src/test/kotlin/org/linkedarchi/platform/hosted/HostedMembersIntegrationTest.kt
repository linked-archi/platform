package org.linkedarchi.platform.hosted

import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.sql.Connection
import java.time.Duration
import java.time.Instant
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
import org.springframework.web.util.HtmlUtils
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

class HostedMembersIntegrationTest {
    @Test
    fun `an administrator manages members and their model access`() {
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

        browser(app).use { it.expect(401, members) }
        browser(app).use { outsider ->
            val csrf = outsider.login(issuer, "outsider")
            outsider.expect(404, members)
            change(outsider, 404, "DELETE", "$members/${id("editor")}", null, csrf, "0".repeat(64))
        }
        browser(app).use { admin ->
            browser(app).use { editor ->
                browser(app).use { viewer ->
                    val csrf = admin.login(issuer, "admin")
                    val editorCsrf = editor.login(issuer, "editor")
                    viewer.login(issuer, "viewer")

                    // Reading and changing members belongs to the administrator alone.
                    editor.expect(403, members)
                    admin.expect(404, "/api/v1/tenants/test/workspaces/restricted/members")

                    val listed = admin.expectResponse(200, members)
                    var directory = json.readTree(listed.body())
                    var revision = directory.required("revision").asString()
                    assertEquals("\"$revision\"", listed.headers().firstValue("ETag").orElseThrow())
                    assertEquals(listOf("legacy", "shop"), directory.required("models").values().map { it.required("id").asString() })
                    assertEquals(listOf(true, true), directory.required("models").values()
                        .first { it.required("id").asString() == "shop" }
                        .let { listOf(it.required("editingEnabled").asBoolean(), it.required("requireGraphGrants").asBoolean()) })
                    assertEquals(mapOf("admin" to "administrator", "curator" to "curator", "editor" to "editor"), roles(directory))
                    assertEquals(listOf("admin"), directory.required("members").values()
                        .filter { it.required("self").asBoolean() }.map { it.required("subject").asString() })
                    assertEquals(listOf("model", "semantic", "views"), member(directory, "editor").required("grants").single()
                        .required("writeRoles").values().map { it.asString() })
                    assertEquals(id("editor"), member(directory, "editor").required("id").asString())
                    change(editor, 403, "POST", members, addViewer, editorCsrf, revision)

                    // A change needs the session's CSRF token, the current revision and valid settings.
                    change(admin, 403, "POST", members, addViewer, null, revision)
                    change(admin, 428, "POST", members, addViewer, csrf, null)
                    change(admin, 412, "POST", members, addViewer, csrf, "0".repeat(64))
                    for (invalid in listOf(
                        """{"subject":"viewer","role":"owner","grants":[]}""",
                        """{"subject":" viewer","role":"viewer","grants":[]}""",
                        """{"subject":"viewer","role":"viewer"}""",
                        """{"subject":"viewer","role":"viewer","grants":[{"modelId":"secret","readRoles":["model"],"writeRoles":[]}]}""",
                        """{"subject":"viewer","role":"viewer","grants":[{"modelId":"shop","readRoles":["model"],"writeRoles":["views"]}]}""",
                        """{"subject":"viewer","role":"viewer","grants":[{"modelId":"shop","readRoles":["model","model"],"writeRoles":[]}]}""",
                        """{"subject":"viewer","role":"viewer","grants":[{"modelId":"shop","readRoles":["all"],"writeRoles":[]}]}""",
                        """{"subject":"viewer","role":"viewer","grants":[$readShop,$readShop]}""",
                    )) change(admin, 400, "POST", members, invalid, csrf, revision)
                    change(admin, 409, "POST", members, """{"subject":"editor","role":"viewer","grants":[]}""", csrf, revision)
                    assertEquals(revision, admin.expect(200, members).required("revision").asString())

                    // Adding a member takes effect on that account's next request.
                    assertEquals(0, viewer.expect(200, "/api/v1/tenants/test/workspaces").required("workspaces").size())
                    directory = change(admin, 200, "POST", members, addViewer, csrf, revision)
                    assertEquals("viewer", roles(directory)["viewer"])
                    assertEquals(listOf("legacy", "shop"), models(viewer))
                    change(admin, 412, "POST", members, addViewer, csrf, revision)
                    revision = directory.required("revision").asString()

                    // A grant with no read roles denies a model; no grant follows the model binding's default.
                    directory = change(admin, 200, "PUT", "$members/${id("viewer")}",
                        """{"role":"viewer","grants":[{"modelId":"shop","readRoles":[],"writeRoles":[]},{"modelId":"legacy","readRoles":[],"writeRoles":[]}]}""",
                        csrf, revision)
                    assertEquals(emptyList<String>(), models(viewer))
                    revision = directory.required("revision").asString()
                    directory = change(admin, 200, "PUT", "$members/${id("viewer")}", """{"role":"viewer","grants":[]}""", csrf, revision)
                    assertEquals(listOf("legacy"), models(viewer))
                    assertEquals(0, member(directory, "viewer").required("grants").size())
                    revision = directory.required("revision").asString()

                    // A role change replaces the role and the grants together.
                    change(admin, 400, "PUT", "$members/${id("editor")}", """{"subject":"curator","role":"curator","grants":[]}""", csrf, revision)
                    change(admin, 404, "PUT", "$members/${id("outsider")}", """{"role":"curator","grants":[]}""", csrf, revision)
                    directory = change(admin, 200, "PUT", "$members/${id("editor")}",
                        """{"role":"curator","grants":[{"modelId":"shop","readRoles":["model","semantic","views","provenance"],"writeRoles":["model","semantic","views","provenance"]}]}""",
                        csrf, revision)
                    assertEquals("curator", editor.expect(200, "/api/v1/tenants/test/workspaces/architecture").required("role").asString())
                    assertEquals(4, member(directory, "editor").required("grants").single().required("writeRoles").size())
                    revision = directory.required("revision").asString()

                    // The workspace keeps an administrator.
                    change(admin, 409, "PUT", "$members/${id("admin")}", """{"role":"curator","grants":[]}""", csrf, revision)
                    change(admin, 409, "DELETE", "$members/${id("admin")}", null, csrf, revision)
                    directory = change(admin, 200, "PUT", "$members/${id("editor")}", """{"role":"administrator","grants":[]}""", csrf, revision)
                    revision = directory.required("revision").asString()
                    assertEquals(listOf("editor"), editor.expect(200, members).required("members").values()
                        .filter { it.required("self").asBoolean() }.map { it.required("subject").asString() })
                    directory = change(admin, 200, "PUT", "$members/${id("admin")}", """{"role":"editor","grants":[]}""", csrf, revision)
                    revision = directory.required("revision").asString()
                    admin.expect(403, members)
                    change(admin, 403, "DELETE", "$members/${id("viewer")}", null, csrf, revision)

                    // Removal revokes the membership and the member's grants on the workspace's models.
                    directory = change(editor, 200, "PUT", "$members/${id("viewer")}", """{"role":"viewer","grants":[$readShop]}""", editorCsrf, revision)
                    revision = directory.required("revision").asString()
                    assertEquals(listOf("legacy", "shop"), models(viewer))
                    directory = change(editor, 200, "DELETE", "$members/${id("viewer")}", null, editorCsrf, revision)
                    assertEquals(null, roles(directory)["viewer"])
                    viewer.expect(404, "/api/v1/tenants/test/workspaces/architecture")
                    viewer.expect(404, "/api/v1/tenants/test/workspaces/architecture/models")
                    change(editor, 404, "DELETE", "$members/${id("viewer")}", null, editorCsrf, directory.required("revision").asString())
                }
            }
        }
        db(postgres).use { connection ->
            assertEquals(0, count(connection, "SELECT count(*) FROM hosted_model_graph_grants WHERE subject = 'viewer'"))
            assertEquals(1, count(connection, "SELECT count(*) FROM hosted_model_graph_grants WHERE subject = 'outsider'"))
            assertEquals(1, count(connection, "SELECT count(*) FROM audit_events WHERE action = 'workspace.member.add' AND actor_subject = 'admin'"))
            assertEquals(6, count(connection, "SELECT count(*) FROM audit_events WHERE action = 'workspace.member.update'"))
            assertEquals(1, count(connection, """SELECT count(*) FROM audit_events
                WHERE action = 'workspace.member.remove' AND actor_subject = 'editor' AND outcome = 'succeeded'
                  AND details->>'member' = '${id("viewer")}' AND details->>'previousRole' = 'viewer'"""))
            assertEquals(1, count(connection, """SELECT count(*) FROM audit_events
                WHERE action = 'workspace.member.update' AND details->>'member' = '${id("editor")}'
                  AND details->>'previousRole' = 'editor' AND details->>'role' = 'curator'
                  AND details->'grants'->0->>'modelId' = 'shop' AND jsonb_array_length(details->'grants'->0->'writeRoles') = 4"""))
        }
    }

    @Test
    fun `an invitation by address makes the account with that verified address a member`() {
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer).use { app ->
                    db(postgres).use { seed(it, issuer.issuerUri) }
                    invitations(app, postgres, issuer)
                }
            }
        }
    }

    private fun invitations(app: ConfigurableApplicationContext, postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer) {
        fun id(subject: String) = HostedPrincipal(issuer.issuerUri, subject).editingActorId()
        val invite = "$members/invitations"
        val tokens = mutableMapOf<String, String>()
        var revoked = ""

        browser(app).use { admin ->
            val csrf = admin.login(issuer, "admin")
            var directory = admin.expect(200, members)
            var revision = directory.required("revision").asString()

            // A member's sign-in records the address the provider verified and the time; others show neither yet.
            assertEquals("admin@example.test", member(directory, "admin").required("email").asString())
            assertTrue(member(directory, "admin").has("lastSignInAt"))
            assertFalse(member(directory, "curator").has("email") || member(directory, "curator").has("lastSignInAt"))
            assertEquals(0, directory.required("invitations").size())

            // Only an administrator invites, with the session's CSRF token, the current revision and valid settings.
            browser(app).use { editor ->
                change(editor, 403, "POST", invite, inviteEditor, editor.login(issuer, "editor"), revision)
            }
            change(admin, 403, "POST", invite, inviteEditor, null, revision)
            change(admin, 428, "POST", invite, inviteEditor, csrf, null)
            change(admin, 412, "POST", invite, inviteEditor, csrf, "0".repeat(64))
            for (invalid in listOf(
                """{"role":"viewer","grants":[]}""",
                """{"email":"invitee","role":"viewer","grants":[]}""",
                """{"email":" invitee@example.test","role":"viewer","grants":[]}""",
                """{"email":"invitee@example.test, viewer@example.test","role":"viewer","grants":[]}""",
                """{"email":"invitee@example.test","role":"owner","grants":[]}""",
                """{"email":"invitee@example.test","role":"viewer"}""",
                """{"email":"invitee@example.test","role":"viewer","grants":[{"modelId":"secret","readRoles":["model"],"writeRoles":[]}]}""",
            )) change(admin, 400, "POST", invite, invalid, csrf, revision)

            // The response gives the token once; the platform keeps its SHA-256 and lists the pending invitation.
            val created = admin.expectResponse(201, invite, "POST", inviteEditor, csrf, mapOf("If-Match" to "\"$revision\""))
            directory = json.readTree(created.body())
            assertEquals("\"${directory.required("revision").asString()}\"", created.headers().firstValue("ETag").orElseThrow())
            val token = directory.required("created").required("token").asString()
            assertTrue(token.matches(Regex("[A-Za-z0-9_-]{43}")), token)
            tokens["invitee"] = token
            val invited = directory.required("invitations").single()
            assertEquals(directory.required("created").required("id").asString(), invited.required("id").asString())
            assertEquals(listOf("Invitee@Example.TEST", "editor"), listOf(invited.required("email").asString(), invited.required("role").asString()))
            assertEquals(listOf("model"), invited.required("grants").single().required("writeRoles").values().map { it.asString() })
            assertEquals(directory.required("created").required("expiresAt").asString(), invited.required("expiresAt").asString())
            assertEquals(Duration.ofDays(7), Duration.between(
                Instant.parse(invited.required("createdAt").asString()), Instant.parse(invited.required("expiresAt").asString())))
            assertFalse(admin.expectResponse(200, members).body().decodeToString().contains(token))
            revision = directory.required("revision").asString()

            // One pending invitation per address, and none for an address a member signs in with.
            change(admin, 409, "POST", invite, """{"email":"invitee@example.test","role":"viewer","grants":[]}""", csrf, revision)
            change(admin, 409, "POST", invite, """{"email":"ADMIN@example.test","role":"viewer","grants":[]}""", csrf, revision)
            for ((subject, address) in listOf("unverified" to "unverified@example.test", "outsider" to "outsider@example.test",
                    "curator" to "curator@example.test", "viewer" to "viewer@example.test")) {
                directory = change(admin, 201, "POST", invite, """{"email":"$address","role":"viewer","grants":[]}""", csrf, revision)
                tokens[subject] = directory.required("created").required("token").asString()
                revision = directory.required("revision").asString()
            }
            assertEquals(5, directory.required("invitations").size())

            // A link opens signed out and leads to sign-in; accepting needs the session. An account that is no
            // member signs in without being recorded.
            browser(app).use { it.login(issuer, "viewer") }
            browser(app).use { anonymous ->
                page(anonymous, 404, "/invitations/${"A".repeat(43)}")
                page(anonymous, 404, "/invitations/not-a-token")
                anonymous.expect(401, "/invitations/current")
            }

            // The provider must report the invited address as verified, for the account that accepts. A refused
            // browser stays signed in with the claims it had, so the page sends the invitee to a new private window.
            browser(app).use { unverified ->
                assertEquals("/invitations/current", unverified.signInThrough(issuer, "unverified", "/invitations/${tokens["unverified"]}").path)
                val refused = page(unverified, 403, "/invitations/current")
                assertFalse(refused.contains("Architecture"))
                assertTrue(refused.contains("private window"), refused)
                page(unverified, 404, "/invitations/current")
            }
            browser(app).use { other ->
                other.signInThrough(issuer, "outsider", "/invitations/${tokens["invitee"]}")
                val refused = page(other, 403, "/invitations/current")
                assertTrue(refused.contains("another address"), refused)
                assertTrue(refused.contains("private window"), refused)
                assertFalse(refused.contains("Architecture"))
                val again = other.expectResponse(303, "/invitations/${tokens["invitee"]}", headers = mapOf("Accept" to "text/html"))
                assertEquals("/invitations/current", URI(again.headers().firstValue("Location").orElseThrow()).path)
                assertTrue(page(other, 403, "/invitations/current").contains("another address"))
            }
            browser(app).use { curator ->
                curator.signInThrough(issuer, "curator", "/invitations/${tokens["curator"]}")
                assertTrue(page(curator, 200, "/invitations/current").contains("already a member"))
                assertEquals("curator", roles(admin.expect(200, members))["curator"])
            }

            // The invited account accepts with the page's form and becomes a member with the invitation's settings.
            browser(app).use { invitee ->
                // Sign-in lands on the invitation, also when the browser asked for a page before it opened the link.
                invitee.expectResponse(302, "/workspace/", headers = mapOf("Accept" to "text/html"))
                assertEquals("/invitations/current", invitee.signInThrough(issuer, "invitee", "/invitations/${tokens["invitee"]}").path)
                invitee.expect(404, "/api/v1/tenants/test/workspaces/architecture")
                val offer = invitee.expectResponse(200, "/invitations/current", headers = mapOf("Accept" to "text/html"))
                val html = offer.body().decodeToString()
                assertEquals("no-store", offer.headers().firstValue("Cache-Control").orElseThrow())
                assertEquals("no-referrer", offer.headers().firstValue("Referrer-Policy").orElseThrow())
                assertTrue(offer.headers().firstValue("Content-Security-Policy").orElseThrow().startsWith("default-src 'none'"))
                assertTrue(listOf("Architecture", "editor", "invitee@example.test").all(html::contains), html)
                val field = Regex("""name="_csrf" value="([^"]+)"""").find(html)?.groupValues?.get(1)
                    ?: throw AssertionError(html)
                invitee.expectResponse(403, "/invitations/current", "POST", "", null, formHeaders)
                val joined = invitee.expectResponse(200, "/invitations/current", "POST",
                    "_csrf=${URLEncoder.encode(HtmlUtils.htmlUnescape(field), UTF_8)}", null, formHeaders).body().decodeToString()
                assertTrue(joined.contains("You are now a member of the workspace <strong>Architecture</strong>"), joined)
                assertEquals("editor", invitee.expect(200, "/api/v1/tenants/test/workspaces/architecture").required("role").asString())
                assertEquals(listOf("legacy", "shop"), models(invitee))
                page(invitee, 404, "/invitations/${tokens["invitee"]}")
                // The page that the browser asked for went with the sign-in that landed on the invitation.
                assertEquals("/api/v1/session", invitee.signIn(issuer, "invitee").path)
            }

            directory = admin.expect(200, members)
            val joined = member(directory, "invitee")
            assertEquals(listOf("editor", "invitee@example.test"), listOf(joined.required("role").asString(), joined.required("email").asString()))
            assertTrue(joined.has("lastSignInAt"))
            assertEquals(listOf("model", "semantic", "views"), joined.required("grants").single().required("readRoles").values().map { it.asString() })
            assertEquals(setOf("unverified@example.test", "outsider@example.test", "curator@example.test", "viewer@example.test"),
                directory.required("invitations").values().map { it.required("email").asString() }.toSet())
            revision = directory.required("revision").asString()

            // A revoked or expired invitation leaves the list, and its link leads nowhere.
            revoked = directory.required("invitations").values()
                .single { it.required("email").asString() == "outsider@example.test" }.required("id").asString()
            directory = change(admin, 200, "DELETE", "$invite/$revoked", null, csrf, revision)
            revision = directory.required("revision").asString()
            change(admin, 404, "DELETE", "$invite/$revoked", null, csrf, revision)
            change(admin, 404, "DELETE", "$invite/not-an-invitation", null, csrf, revision)
            db(postgres).use { connection ->
                connection.createStatement().use {
                    it.executeUpdate("""UPDATE workspace_invitations SET created_at = now() - interval '8 days',
                        expires_at = now() - interval '1 day' WHERE email = 'viewer@example.test'""")
                }
            }
            directory = admin.expect(200, members)
            assertEquals(setOf("unverified@example.test", "curator@example.test"),
                directory.required("invitations").values().map { it.required("email").asString() }.toSet())
            browser(app).use { anonymous ->
                page(anonymous, 404, "/invitations/${tokens["outsider"]}")
                page(anonymous, 404, "/invitations/${tokens["viewer"]}")
            }

            // Removing the member forgets the address and sign-in time of an account no workspace has.
            directory = change(admin, 200, "DELETE", "$members/${id("invitee")}", null, csrf, directory.required("revision").asString())
            assertEquals(null, roles(directory)["invitee"])
        }

        db(postgres).use { connection ->
            assertEquals(1, count(connection, "SELECT count(*) FROM workspace_invitations WHERE token_sha256 = '${invitationTokenHash(tokens.getValue("invitee"))}'"))
            assertEquals(0, count(connection, "SELECT count(*) FROM workspace_invitations WHERE token_sha256 = '${tokens.getValue("invitee")}'"))
            assertEquals(0, count(connection, "SELECT count(*) FROM principals WHERE subject = 'invitee' AND (email IS NOT NULL OR last_sign_in_at IS NOT NULL)"))
            assertEquals(0, count(connection, "SELECT count(*) FROM principals WHERE subject = 'unverified'"))
            assertEquals(0, count(connection, "SELECT count(*) FROM principals WHERE subject = 'viewer' AND email IS NOT NULL"))
            assertEquals(1, count(connection, "SELECT count(*) FROM principals WHERE subject = 'outsider' AND email = 'outsider@example.test'"))
            assertEquals(5, count(connection, "SELECT count(*) FROM audit_events WHERE action = 'workspace.invitation.create' AND actor_subject = 'admin'"))
            assertEquals(1, count(connection, "SELECT count(*) FROM audit_events WHERE action = 'workspace.invitation.revoke' AND details->>'invitation' = '$revoked'"))
            assertEquals(1, count(connection, """SELECT count(*) FROM audit_events
                WHERE action = 'workspace.invitation.accept' AND actor_subject = 'invitee' AND details->>'member' = '${id("invitee")}'
                  AND details->>'role' = 'editor' AND details->'grants'->0->>'modelId' = 'shop'"""))
            assertEquals(0, count(connection, "SELECT count(*) FROM audit_events WHERE details::text LIKE '%@%'"))
        }
    }

    private fun page(browser: HostedTestBrowser, status: Int, path: String): String =
        browser.expectResponse(status, path, headers = mapOf("Accept" to "text/html")).body().decodeToString()

    private fun change(browser: HostedTestBrowser, status: Int, method: String, path: String, body: String?,
                       csrf: HostedCsrf?, revision: String?): JsonNode {
        val headers = if (revision == null) emptyMap() else mapOf("If-Match" to "\"$revision\"")
        val response = browser.expectResponse(status, path, method, body, csrf, headers)
        return if (response.body().isEmpty()) json.nullNode() else json.readTree(response.body())
    }

    private fun roles(directory: JsonNode): Map<String, String> =
        directory.required("members").values().associate { it.required("subject").asString() to it.required("role").asString() }

    private fun member(directory: JsonNode, subject: String): JsonNode =
        directory.required("members").values().single { it.required("subject").asString() == subject }

    private fun models(browser: HostedTestBrowser): List<String> =
        browser.expect(200, "/api/v1/tenants/test/workspaces/architecture/models").required("models").values()
            .map { it.required("id").asString() }

    private fun count(db: Connection, sql: String): Int = db.createStatement().use { statement ->
        statement.executeQuery(sql).use { rows -> rows.next(); rows.getInt(1) }
    }

    private fun seed(db: Connection, issuer: String) {
        db.autoCommit = false
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", "test", "Test tenant")
        val workspace = "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)"
        mutate(db, workspace, "test", "architecture", "Architecture")
        mutate(db, workspace, "test", "restricted", "Restricted")
        for (subject in listOf("viewer", "editor", "curator", "admin", "outsider"))
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
        val membership = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
        mutate(db, membership, "test", "architecture", issuer, "editor", "editor")
        mutate(db, membership, "test", "architecture", issuer, "curator", "curator")
        mutate(db, membership, "test", "architecture", issuer, "admin", "administrator")
        mutate(db, membership, "test", "restricted", issuer, "outsider", "administrator")
        val binding = """INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
            VALUES (?, ?, ?, ?, 'git', ?::boolean, ?::boolean)"""
        mutate(db, binding, "test", "shop", "architecture", "https://example.org/shop", "true", "true")
        mutate(db, binding, "test", "legacy", "architecture", "https://example.org/legacy", "false", "false")
        mutate(db, binding, "test", "secret", "restricted", "https://example.org/secret", "true", "true")
        val grant = """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (?, ?, ?, ?, ?::text[], ?::text[])"""
        mutate(db, grant, "test", "shop", issuer, "editor", "{model,semantic,views,provenance}", "{model,semantic,views}")
        mutate(db, grant, "test", "shop", issuer, "admin", "{model,semantic,views,provenance}", "{}")
        mutate(db, grant, "test", "secret", issuer, "outsider", "{model}", "{}")
        db.commit()
    }

    private companion object {
        const val members = "/api/v1/tenants/test/workspaces/architecture/members"
        const val inviteEditor = """{"email":"Invitee@Example.TEST","role":"editor","grants":[{"modelId":"shop","readRoles":["model","semantic","views"],"writeRoles":["model"]}]}"""
        val formHeaders = mapOf("Content-Type" to "application/x-www-form-urlencoded", "Accept" to "text/html")
        val json: JsonMapper = JsonMapper.builder().build()
        const val readShop = """{"modelId":"shop","readRoles":["model"],"writeRoles":[]}"""
        const val addViewer = """{"subject":"viewer","role":"viewer","grants":[$readShop]}"""
    }
}
