package org.linkedarchi.platform.hosted

import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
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

/**
 * Service principals (TEN-03, TEN-04, PD-23): a program's identity in one workspace, with a role, model grants and keys
 * that the workspace's administrators issue, rotate and revoke. A request with a key acts as its service principal,
 * with no session and no CSRF token; it reads what it is granted and proposes changes that people review and publish.
 */
class HostedServicePrincipalsIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `an administrator creates service principals and rotates, revokes and removes their keys`() {
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer).use { app ->
                    db(postgres).use { seed(it, issuer.issuerUri) }
                    administer(app, postgres, issuer)
                }
            }
        }
    }

    private fun administer(app: ConfigurableApplicationContext, postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer) {
        fun id(subject: String) = HostedPrincipal(issuer.issuerUri, subject).editingActorId()
        val robot = """{"name":"Robot","role":"analyst","grants":[$readShop]}"""
        val issued = mutableListOf<Issued>()
        lateinit var exporter: Issued

        browser(app).use { it.expect(401, principals) }
        browser(app).use { outsider ->
            outsider.login(issuer, "outsider")
            outsider.expect(404, principals)
        }
        browser(app).use { admin ->
            browser(app).use { editor ->
                val csrf = admin.login(issuer, "admin")
                val editorCsrf = editor.login(issuer, "editor")

                // The list belongs to the workspace's administrators. It has the workspace's models, as the member list has them.
                editor.expect(403, principals)
                val listed = admin.expectResponse(200, principals)
                var list = json.readTree(listed.body())
                var revision = list.text("revision")
                assertEquals("\"$revision\"", listed.headers().firstValue("ETag").orElseThrow())
                assertEquals(listOf("legacy", "shop"), list.required("models").values().map { it.text("id") })
                assertEquals(0, list.required("servicePrincipals").size())

                // A change needs an administrator, the session's CSRF token, the current revision and valid settings.
                change(editor, 403, "POST", principals, robot, editorCsrf, revision)
                change(admin, 403, "POST", principals, robot, null, revision)
                change(admin, 428, "POST", principals, robot, csrf, null)
                assertEquals("service_principals_changed", change(admin, 412, "POST", principals, robot, csrf, stale).text("code"))
                for (invalid in listOf(
                    // People review, publish and administer; a program reads and proposes.
                    """{"name":"Robot","role":"curator","grants":[]}""",
                    """{"name":"Robot","role":"administrator","grants":[]}""",
                    """{"name":" Robot","role":"viewer","grants":[]}""",
                    """{"name":"","role":"viewer","grants":[]}""",
                    """{"name":"${"R".repeat(121)}","role":"viewer","grants":[]}""",
                    """{"name":"Robot\u0007","role":"viewer","grants":[]}""",
                    """{"name":"Robot","role":"viewer"}""",
                    """{"name":"Robot","role":"viewer","grants":[{"modelId":"secret","readRoles":["model"],"writeRoles":[]}]}""",
                    """{"name":"Robot","role":"viewer","grants":[],"keyLifetimeDays":45}""",
                )) change(admin, 400, "POST", principals, invalid, csrf, revision)
                assertEquals(revision, admin.expect(200, principals).text("revision"))

                // The key is in the response that creates the service principal, which no cache keeps, and nowhere else.
                val created = admin.expectResponse(201, principals, "POST", robot, csrf, ifMatch(revision))
                assertEquals("no-store", created.headers().firstValue("Cache-Control").orElseThrow())
                list = json.readTree(created.body())
                assertEquals("\"${list.text("revision")}\"", created.headers().firstValue("ETag").orElseThrow())
                val first = Issued.of(list).also(issued::add)
                assertTrue(serviceKeyPattern.matches(first.key), first.key)
                val robotId = first.servicePrincipal
                val described = principal(list, "Robot")
                assertEquals(listOf(robotId, "analyst", actorId(robotId), id("admin")),
                    listOf("id", "role", "actorId", "createdBy").map { described.text(it) })
                assertEquals(listOf("shop"), described.required("grants").values().map { it.text("modelId") })
                val key = described.required("keys").single()
                assertEquals(listOf(first.keyId, "lask_…" + first.key.takeLast(4), first.expiresAt, id("admin")),
                    listOf("id", "hint", "expiresAt", "createdBy").map { key.text(it) })
                assertFalse(key.has("lastUsedAt"))
                assertLifetime(list, first, 90)
                val shown = admin.expectResponse(200, principals).body().decodeToString()
                assertFalse(shown.contains(first.key) || shown.contains(serviceKeyHash(first.key)))
                revision = list.text("revision")

                // A name is taken once among the workspace's current service principals, whatever its case.
                assertEquals("service_principal_exists",
                    change(admin, 409, "POST", principals, robot.replace("\"Robot\"", "\"ROBOT\""), csrf, revision).text("code"))

                // The key acts as its service principal: an analyst of the workspace, reading the model it is granted.
                Program(app, first.key).use { program ->
                    assertEquals(listOf("architecture" to "analyst"), workspaces(program))
                    assertEquals(listOf("shop"), program.expect(200, "$workspace/models").required("models").values().map { it.text("id") })
                }

                // A key rotates without a gap: a second one, the program moves to it, the first is revoked. Two are in
                // force at most.
                val keys = "$principals/$robotId/keys"
                list = change(admin, 201, "POST", keys, """{"lifetimeDays":30}""", csrf, revision)
                val second = Issued.of(list).also(issued::add)
                assertEquals(robotId, second.servicePrincipal)
                assertLifetime(list, second, 30)
                revision = list.text("revision")
                assertEquals("key_limit", change(admin, 409, "POST", keys, null, csrf, revision).text("code"))
                change(admin, 400, "POST", keys, """{"lifetimeDays":45}""", csrf, revision)
                for (rotated in listOf(first, second)) Program(app, rotated.key).use { assertEquals(listOf("architecture" to "analyst"), workspaces(it)) }
                list = change(admin, 200, "DELETE", "$keys/${first.keyId}", null, csrf, revision)
                assertEquals(listOf(second.keyId), keyIds(list, "Robot"))
                revision = list.text("revision")
                refused(app, first.key)
                Program(app, second.key).use { assertEquals(listOf("architecture" to "analyst"), workspaces(it)) }
                change(admin, 404, "DELETE", "$keys/${first.keyId}", null, csrf, revision)

                // An expired key is refused, and listed with its expiry until it is revoked. It is not in force.
                list = change(admin, 201, "POST", keys, null, csrf, revision)
                val third = Issued.of(list).also(issued::add)
                assertLifetime(list, third, 90)
                db(postgres).use {
                    mutate(it, """UPDATE service_keys SET created_at = now() - interval '91 days', expires_at = now() - interval '1 minute'
                        WHERE id = CAST(? AS uuid)""", third.keyId)
                }
                refused(app, third.key)
                list = admin.expect(200, principals)
                assertEquals(setOf(second.keyId, third.keyId), keyIds(list, "Robot").toSet())
                list = change(admin, 201, "POST", keys, null, csrf, list.text("revision"))
                val fourth = Issued.of(list).also(issued::add)
                revision = list.text("revision")
                change(admin, 409, "POST", keys, null, csrf, revision)
                list = change(admin, 200, "DELETE", "$keys/${third.keyId}", null, csrf, revision)
                assertEquals(listOf(second.keyId, fourth.keyId), keyIds(list, "Robot"))
                revision = list.text("revision")

                // Name, role and grants change together. The keys stay, and the change applies to their next request.
                list = change(admin, 201, "POST", principals, """{"name":"Exporter","role":"viewer","grants":[]}""", csrf, revision)
                exporter = Issued.of(list).also(issued::add)
                revision = list.text("revision")
                change(admin, 409, "PUT", "$principals/$robotId", """{"name":"exporter","role":"viewer","grants":[]}""", csrf, revision)
                change(admin, 400, "PUT", "$principals/$robotId", """{"name":"Robot","role":"viewer","grants":[],"keyLifetimeDays":30}""", csrf, revision)
                change(admin, 404, "PUT", "$principals/$ABSENT", """{"name":"Robot","role":"viewer","grants":[]}""", csrf, revision)
                list = change(admin, 200, "PUT", "$principals/$robotId", """{"name":"Robot","role":"editor","grants":[$writeShop]}""", csrf, revision)
                assertEquals(listOf(second.keyId, fourth.keyId), keyIds(list, "Robot"))
                assertEquals(4, principal(list, "Robot").required("grants").single().required("writeRoles").size())
                revision = list.text("revision")
                Program(app, fourth.key).use { assertEquals(listOf("architecture" to "editor"), workspaces(it)) }

                // The member list leaves service principals out, and the member routes do not reach one.
                val members = admin.expect(200, "$workspace/members")
                assertEquals(setOf("admin", "editor"), members.required("members").values().map { it.text("subject") }.toSet())
                change(admin, 404, "PUT", "$workspace/members/${actorId(robotId)}", """{"role":"viewer","grants":[]}""", csrf, members.text("revision"))
                change(admin, 404, "DELETE", "$workspace/members/${actorId(robotId)}", null, csrf, members.text("revision"))

                // Removing a service principal revokes its keys and ends its membership and grants. Its record stays,
                // and its name is free again.
                list = change(admin, 200, "DELETE", "$principals/$robotId", null, csrf, revision)
                assertEquals(listOf("Exporter"), list.required("servicePrincipals").values().map { it.text("name") })
                for (removed in listOf(second, fourth)) refused(app, removed.key)
                revision = list.text("revision")
                change(admin, 404, "DELETE", "$principals/$robotId", null, csrf, revision)
                list = change(admin, 201, "POST", principals, robot, csrf, revision)
                val again = Issued.of(list).also(issued::add)
                assertNotEquals(robotId, again.servicePrincipal)
                revision = list.text("revision")

                // A change waits for a model write in progress, which holds its model's binding until it commits; the
                // revocation then applies from the key's next request.
                db(postgres).use { write ->
                    write.autoCommit = false
                    write.createStatement().use {
                        it.executeQuery("SELECT model_id FROM hosted_model_bindings WHERE tenant_id = 'test' AND model_id = 'shop' FOR UPDATE").close()
                    }
                    val revocation = CompletableFuture.supplyAsync {
                        admin.response("$principals/${again.servicePrincipal}/keys/${again.keyId}", "DELETE", null, csrf, ifMatch(revision))
                    }
                    assertThrows<TimeoutException> { revocation.get(2, TimeUnit.SECONDS) }
                    Program(app, again.key).use { assertEquals(listOf("architecture" to "analyst"), workspaces(it)) }
                    write.commit()
                    assertEquals(200, revocation.get(30, TimeUnit.SECONDS).statusCode())
                }
                refused(app, again.key)
                assertEquals(listOf("Exporter", "Robot"), admin.expect(200, principals).required("servicePrincipals").values().map { it.text("name") })
                assertEquals(listOf(exporter.keyId), keyIds(admin.expect(200, principals), "Exporter"))
            }
        }

        db(postgres).use { connection ->
            // The platform keeps a key's SHA-256 and its last four characters, never the key.
            for (key in issued) {
                assertEquals(0, occurrences(connection, key.key), "A key is stored nowhere")
                assertEquals(1, count(connection, """SELECT count(*) FROM service_keys
                    WHERE token_sha256 = '${serviceKeyHash(key.key)}' AND hint = '${key.key.takeLast(4)}' AND id = '${key.keyId}'"""))
            }
            val robotId = issued.first().servicePrincipal
            assertEquals(1, count(connection, """SELECT count(*) FROM service_keys
                WHERE id = '${issued[0].keyId}' AND revoked_at IS NOT NULL AND revoked_by_subject = 'admin'"""))
            assertEquals(1, count(connection, "SELECT count(*) FROM service_principals WHERE id = '$robotId' AND removed_by_subject = 'admin'"))
            assertEquals(0, count(connection, "SELECT count(*) FROM workspace_memberships WHERE subject = '$robotId'"))
            assertEquals(0, count(connection, "SELECT count(*) FROM hosted_model_graph_grants WHERE subject = '$robotId'"))

            // The audit trail names each service principal and key by its id.
            fun events(action: String) = count(connection, "SELECT count(*) FROM audit_events WHERE action = '$action' AND actor_subject = 'admin'")
            assertEquals(3, events("workspace.service-principal.create"))
            assertEquals(1, events("workspace.service-principal.update"))
            assertEquals(1, events("workspace.service-principal.remove"))
            assertEquals(6, events("workspace.service-key.issue"))
            assertEquals(3, events("workspace.service-key.revoke"))
            assertEquals(6, count(connection, """SELECT count(*) FROM audit_events a
                WHERE a.action = 'workspace.service-key.issue' AND EXISTS (SELECT 1 FROM service_keys k
                   WHERE CAST(k.id AS text) = a.details->>'key' AND CAST(k.principal_id AS text) = a.details->>'servicePrincipal')"""))
            val revoked = listOf(issued[1].keyId, issued[3].keyId).sorted().joinToString(",") { "\"$it\"" }
            assertEquals(1, count(connection, """SELECT count(*) FROM audit_events WHERE action = 'workspace.service-principal.remove'
                AND details->>'servicePrincipal' = '$robotId' AND details->'revokedKeys' = '[$revoked]'::jsonb"""))
            assertEquals(1, count(connection, """SELECT count(*) FROM audit_events WHERE action = 'workspace.service-principal.update'
                AND details->>'previousRole' = 'analyst' AND details->>'role' = 'editor' AND details->'grants'->0->>'modelId' = 'shop'"""))

            // The database keeps a service principal to its own workspace, as a viewer, an analyst or an editor.
            for (statement in listOf(
                "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES ('test', 'restricted', ?, ?, 'viewer')",
                "UPDATE workspace_memberships SET role = 'administrator' WHERE issuer = ? AND subject = ?",
            )) {
                val refusal = assertThrows<SQLException> { mutate(connection, statement, SERVICE_PRINCIPAL_ISSUER, exporter.servicePrincipal) }
                assertEquals("23514", refusal.sqlState, refusal.message)
            }
        }
    }

    @Test
    fun `a key acts as its service principal, in its workspace only`() {
        val codec = PassThroughCodec(Files.createDirectory(temporary.resolve("codec")))
        val gitRoot = Files.createDirectory(temporary.resolve("models"))
        val bundles = Files.createDirectory(temporary.resolve("bundles"))
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer, "--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.codec=${codec.entry}",
                    "--linked-archi.models.bundle-directory=$bundles", "--linked-archi.web.public-origin=$ORIGIN").use { app ->
                    db(postgres).use { seed(it, issuer.issuerUri) }
                    work(app, postgres, issuer) { set ->
                        PublishedModelStore.git(gitRoot).use { store ->
                            store.provisionNormalized("test", "shop", MODEL, "trig", CanonicalModelCodec(codec.entry, bundles),
                                set.text("id"), set.text("sha256")).getValue("headVersion") as String
                        }
                    }
                }
            }
        }
    }

    /** [provision] stores the model on the set the administrator published, as an operator does, and gives its first version. */
    private fun work(app: ConfigurableApplicationContext, postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer,
                     provision: (JsonNode) -> String) {
        lateinit var importer: Issued
        browser(app).use { admin ->
            browser(app).use { editor ->
                val csrf = admin.login(issuer, "admin")
                editor.login(issuer, "editor")
                val set = json.readTree(admin.expectResponse(201, "$workspace/asset-bundles", "POST", publication("keys"), csrf).body())
                val base = provision(set)

                // Two programs: one imports changes to the model, the other reads it.
                var list = admin.expect(200, principals)
                list = change(admin, 201, "POST", principals, """{"name":"Importer","role":"editor","grants":[$writeShop]}""", csrf, list.text("revision"))
                importer = Issued.of(list)
                list = change(admin, 201, "POST", principals, """{"name":"Reader","role":"viewer","grants":[$readShop]}""", csrf, list.text("revision"))
                val reader = Issued.of(list)
                val author = actorId(importer.servicePrincipal)
                assertEquals(author, principal(list, "Importer").text("actorId"))
                lateinit var proposals: String
                lateinit var proposal: String
                lateinit var history: String

                Program(app, importer.key).use { program ->
                    // Its workspace, and of the workspace's models the one it is granted: a model open to every member
                    // is not open to a key.
                    assertEquals(listOf("architecture" to "editor"), workspaces(program))
                    assertEquals(listOf("shop"), program.expect(200, "$workspace/models").required("models").values().map { it.text("id") })
                    assertEquals(listOf("legacy", "shop"), editor.expect(200, "$workspace/models").required("models").values().map { it.text("id") })

                    // It proposes, and never administers or saves directly, whatever its role.
                    val access = program.expect(200, "$model/editing-access")
                    assertEquals(listOf(true, false, false, false, false, false),
                        listOf("propose", "publish", "manageReviewPolicy", "manageMembers", "manageServicePrincipals", "directSave")
                            .map { access.required(it).asBoolean() })
                    assertTrue(admin.expect(200, "$model/editing-access").required("manageServicePrincipals").asBoolean())
                    assertTrue(editor.expect(200, "$model/editing-access").required("directSave").asBoolean())
                    // Every person keeps searches, and a key keeps none, whatever its role (PD-32).
                    fun searches(flags: JsonNode) = listOf("add", "share", "manage").map { flags.required("searches").required(it).asBoolean() }
                    assertEquals(listOf(false, false, false), searches(access))
                    assertEquals(listOf(true, true, true), searches(admin.expect(200, "$model/editing-access")))
                    assertEquals(listOf(true, true, false), searches(editor.expect(200, "$model/editing-access")))
                    // A key shares report definitions with its role, and keeps none of its own (PD-33).
                    fun reports(flags: JsonNode) = listOf("add", "manage", "keep").map { flags.required("reportDefinitions").required(it).asBoolean() }
                    assertEquals(listOf(true, false, false), reports(access))
                    assertEquals(listOf(true, true, true), reports(admin.expect(200, "$model/editing-access")))
                    assertEquals(listOf(true, false, true), reports(editor.expect(200, "$model/editing-access")))

                    // It reads and exports the model and its metamodel set.
                    val version = program.expect(200, "$model/versions/$base")
                    assertEquals(listOf(NAMESPACE + "model", set.text("id")), listOf(version.text("modelIri"), version.required("assetBundle").text("id")))
                    program.expectResponse(200, "$model/versions/$base/rdf", accept = TRIG)
                    program.expectResponse(200, "$model/versions/$base/turtle", accept = TURTLE)
                    program.expectResponse(200, "$model/versions/$base/asset-bundle")
                    assertEquals(listOf(set.text("id")), program.expect(200, "$workspace/asset-bundles").required("bundles").values().map { it.text("id") })
                    program.expectResponse(200, "$workspace/asset-bundles/${set.text("id")}")

                    // Its proposals need no CSRF token, which a session's still do: a branch, and a change set for review.
                    editor.expectResponse(403, "$model/branches", "POST", """{"name":"session","fromVersion":"$base"}""")
                    val branch = program.expect(201, "$model/branches", "POST", """{"name":"import","fromVersion":"$base"}""").text("id")
                    val review = program.expect(201, "$model/branches/$branch/change-sets", "POST", rename(base))
                    assertEquals(listOf("ready", author, "Importer"),
                        listOf(review.text("state"), review.text("authorId"), review.text("authorName")))
                    proposals = "$model/branches/$branch/reviews"
                    proposal = "$model/reviews/${review.text("id")}"
                    history = "$model/branches/$branch/versions"
                    assertEquals(listOf(review.text("id") to "Importer"),
                        program.expect(200, proposals).required("reviews").values().map { it.text("id") to it.text("authorName") })

                    // A person publishes it: a key does not, directly or after review, though review is optional here.
                    val publish = "$model/reviews/${review.text("id")}/publish"
                    val candidate = """"expectedHeadVersion":"$base","candidateSha256":"${review.text("candidateSha256")}""""
                    assertEquals("review_policy", program.expect(403, publish, "POST", """{$candidate,"mode":"direct"}""").text("code"))
                    assertEquals("forbidden", program.expect(403, publish, "POST", "{$candidate}").text("code"))
                    admin.expectResponse(201, publish, "POST", "{$candidate}", csrf)

                    // History names the program that proposed the version and the person who published it (PD-24). The
                    // program reads History as well, with its own review.
                    val published = admin.expect(200, history).required("versions").values().first()
                    assertEquals(listOf("Importer", author, HostedPrincipal(issuer.issuerUri, "admin").editingActorId()),
                        listOf(published.text("authorName"), published.text("authorId"), published.text("publishedBy")))
                    assertEquals(listOf(review.text("id"), "Importer"),
                        program.expect(200, history).required("versions").values().first().let { listOf(it.text("review"), it.text("authorName")) })

                    // It shares a report definition as its service principal, and keeps none of its own (PD-33).
                    val reports = program.expect(200, "$model/report-definitions")
                    val shared = program.expect(201, "$model/report-definitions", "POST", report("Imported elements"), reports.text("revision"))
                    val definition = shared.required("definitions").values().single()
                    assertEquals(listOf(author, "true"), listOf(definition.text("authorId"), definition.required("own").asBoolean().toString()))
                    assertEquals(0, shared.required("own").size())
                    val kept = program.expect(403, "$model/report-definitions", "POST", report("Kept by a program", shared = false), shared.text("revision"))
                    assertEquals(listOf("forbidden", "A service principal keeps no report definitions of its own."), listOf(kept.text("code"), kept.text("message")))
                    // The definition has no author that it could go back to, so its sharing does not stop. It is removed instead.
                    val sharing = "$model/report-definitions/${definition.text("id")}/shared"
                    assertEquals("author_not_member", program.expect(409, sharing, "DELETE", null, shared.text("revision")).text("code"))
                    val stopped = admin.expectResponse(409, sharing, "DELETE", null, csrf,
                        mapOf("If-Match" to "\"${admin.expect(200, "$model/report-definitions").text("revision")}\""))
                    assertEquals(listOf("author_not_member", "A service principal shared this report definition and keeps none of its own. Remove the definition instead."),
                        json.readTree(stopped.body()).let { listOf(it.text("code"), it.text("message")) })
                    assertEquals(listOf(definition.text("id")), admin.expect(200, "$model/report-definitions").required("definitions").values().map { it.text("id") })

                    // It reads the searches that the members share. It keeps, changes and marks none (PD-32).
                    val search = admin.expect(201, "$model/searches", "POST", search("Payment applications"), csrf)
                    val read = program.expect(200, "$model/searches").required("searches").values().single()
                    assertEquals(listOf(search.text("id"), "true", "false", "false"),
                        listOf(read.text("id")) + listOf("shared", "own", "favourite").map { read.required(it).asBoolean().toString() })
                    val one = "$model/searches/${search.text("id")}"
                    assertEquals("forbidden", program.expect(403, "$model/searches", "POST", search("Kept by a program")).text("code"))
                    assertEquals("forbidden", program.expect(403, one, "PATCH", """{"name":"Changed by a program"}""", search.text("revision")).text("code"))
                    assertEquals("forbidden", program.expect(403, one, "DELETE", null, search.text("revision")).text("code"))
                    for (mark in listOf("favourite", "opens-first")) for (method in listOf("PUT", "DELETE"))
                        assertEquals("forbidden", program.expect(403, "$one/$mark", method).text("code"), "$method $mark")
                    assertEquals(search, admin.expect(200, "$model/searches").required("searches").values().single())

                    // Administration is refused to a key, whatever its role (PD-23).
                    val revision = admin.expect(200, principals).text("revision")
                    program.expect(403, "$workspace/members")
                    program.expect(403, principals)
                    assertEquals("forbidden",
                        program.expect(403, principals, "POST", """{"name":"Spawned","role":"viewer","grants":[]}""", revision).text("code"))
                    program.expect(403, "$principals/${importer.servicePrincipal}/keys", "POST", null, revision)
                    program.expect(403, "$principals/${importer.servicePrincipal}/keys/${importer.keyId}", "DELETE", null, revision)
                    // This refusal is rendered by the error page, under the key's authentication.
                    program.expectResponse(403, workspace, "PATCH", """{"name":"Renamed by a key"}""")
                    program.expectResponse(403, "$workspace/asset-bundles", "POST", publication("spawned"))
                    program.expectResponse(403, "$workspace/asset-bundles/${set.text("id")}/check", "POST")

                    // Another tenant, or another workspace of its own, is unknown to a key, as one that does not exist (TEN-07).
                    val unknown = program.response("/api/v1/tenants/nowhere/workspaces")
                    assertEquals(404, unknown.statusCode())
                    for (path in listOf("/api/v1/tenants/other/workspaces", "/api/v1/tenants/other/workspaces/architecture",
                            "/api/v1/tenants/other/models/shop/branches", "/api/v1/tenants/test/workspaces/restricted",
                            "/api/v1/tenants/test/workspaces/restricted/members")) {
                        val answer = program.response(path)
                        assertEquals(listOf(404, unknown.body().decodeToString()), listOf(answer.statusCode(), answer.body().decodeToString()), path)
                    }
                    assertEquals(404, program.response("/api/v1/tenants/test/models/secret/branches").statusCode())

                    // Outside the tenant routes of the API a key is refused, and outside the API it is ignored.
                    assertEquals("forbidden", program.expect(403, "/api/v1/session").text("code"))
                    // A program has no name or settings of its own to change (PD-31).
                    assertEquals("forbidden", program.expect(403, "/api/v1/tenants/test/account").text("code"))
                    browser(app).use { anonymous ->
                        val forged = mapOf("Authorization" to "Bearer lask_" + "A".repeat(43))
                        assertEquals(200, anonymous.status("/health", headers = forged))
                        assertEquals(200, anonymous.status("/meta/test/architecture/keys/1.0.0/metamodel", headers = forged + ("Accept" to TURTLE)))
                    }

                    // A key is read from the Authorization header only, never from the address, which logs keep.
                    browser(app).use { it.expectResponse(401, "$workspace?access_token=${reader.key}") }
                }

                // The key decides, also beside a session: the editor's browser acts as the reader with the reader's key,
                // is refused with a token that is no key of the platform's, and is the editor again without one.
                assertEquals("viewer", json.readTree(editor.expectResponse(200, workspace, headers = bearer(reader.key)).body()).text("role"))
                Program(app, reader.key).use { it.expect(403, "$model/branches", "POST", """{"name":"read","fromVersion":"$base"}""") }
                for (token in listOf("lask_" + "A".repeat(43), unsigned(), "${reader.key}x")) {
                    val refusal = editor.expectResponse(401, workspace, headers = bearer(token))
                    assertEquals("Bearer error=\"invalid_token\"", refusal.headers().firstValue("WWW-Authenticate").orElseThrow())
                    assertEquals("invalid_token", json.readTree(refusal.body()).text("code"))
                }
                assertEquals("editor", editor.expect(200, workspace).text("role"))

                // A role change applies to the key's next request.
                list = admin.expect(200, principals)
                change(admin, 200, "PUT", "$principals/${importer.servicePrincipal}",
                    """{"name":"Importer","role":"viewer","grants":[$writeShop]}""", csrf, list.text("revision"))
                Program(app, importer.key).use { program ->
                    assertEquals("forbidden", program.expect(403, "$model/branches", "POST", """{"name":"later","fromVersion":"$base"}""").text("code"))
                }

                // The list shows the minute each key was last used.
                val used = Instant.parse(principal(admin.expect(200, principals), "Importer").required("keys").single().text("lastUsedAt"))
                assertEquals(0, used.epochSecond % 60)
                assertTrue(Duration.between(used, Instant.now()) < Duration.ofMinutes(5), "$used")

                // A review names the program that proposed it, also after the program is removed (PD-23).
                change(admin, 200, "DELETE", "$principals/${importer.servicePrincipal}", null, csrf,
                    admin.expect(200, principals).text("revision"))
                assertEquals("Importer", admin.expect(200, proposal).text("authorName"))
                assertEquals(listOf("Importer"), admin.expect(200, proposals).required("reviews").values().map { it.text("authorName") })
                assertEquals("Importer", admin.expect(200, history).required("versions").values().first().text("authorName"))
            }
        }

        db(postgres).use { connection ->
            // The trail names the service principal as the actor, and the key it acted with.
            val keyed = """actor_issuer = '$SERVICE_PRINCIPAL_ISSUER' AND actor_subject = '${importer.servicePrincipal}'
                AND details->>'key' = '${importer.keyId}'"""
            fun events(action: String, outcome: String) =
                count(connection, "SELECT count(*) FROM audit_events WHERE action = '$action' AND outcome = '$outcome' AND $keyed")
            assertEquals(1, events("model.branch.create", "succeeded"))
            assertEquals(1, events("model.branch.create", "rejected"))
            assertEquals(1, events("model.change.submit", "succeeded"))
            assertEquals(2, events("model.review.publish", "rejected"))
            assertEquals(1, events("model.report-definition.add", "succeeded"))
            assertEquals(0, count(connection, "SELECT count(*) FROM audit_events WHERE actor_issuer = '$SERVICE_PRINCIPAL_ISSUER' AND details->>'key' IS NULL"))
            assertEquals(1, count(connection, """SELECT count(*) FROM audit_events WHERE action = 'model.review.publish'
                AND outcome = 'succeeded' AND actor_subject = 'admin' AND details->>'key' IS NULL"""))
            assertEquals(0, occurrences(connection, importer.key))
        }
    }

    /** A key as the response that issued it gives it. */
    private data class Issued(val servicePrincipal: String, val keyId: String, val key: String, val expiresAt: String) {
        companion object {
            fun of(list: JsonNode): Issued = list.required("created").let {
                Issued(it.text("servicePrincipalId"), it.text("keyId"), it.text("key"), it.text("expiresAt"))
            }
        }
    }

    /** A program with a key: a client that never signed in and sends no CSRF token (PD-23). */
    private class Program(app: ConfigurableApplicationContext, key: String) : AutoCloseable {
        private val client = browser(app)
        private val authorization = bearer(key)

        fun expect(status: Int, path: String, method: String = "GET", body: String? = null, revision: String? = null): JsonNode {
            val response = expectResponse(status, path, method, body, revision)
            return if (response.body().isEmpty()) json.nullNode() else json.readTree(response.body())
        }

        fun expectResponse(status: Int, path: String, method: String = "GET", body: String? = null, revision: String? = null,
                           accept: String? = null): HttpResponse<ByteArray> {
            val headers = authorization + listOfNotNull(revision?.let { "If-Match" to "\"$it\"" }, accept?.let { "Accept" to it })
            return client.expectResponse(status, path, method, body, null, headers)
        }

        fun response(path: String): HttpResponse<ByteArray> = client.response(path, headers = authorization)

        override fun close() = client.close()
    }

    /** A key that is no longer in force is refused as an unknown one is, with RFC 6750's error. */
    private fun refused(app: ConfigurableApplicationContext, key: String) = Program(app, key).use { program ->
        val refusal = program.expectResponse(401, "/api/v1/tenants/test/workspaces")
        assertEquals("Bearer error=\"invalid_token\"", refusal.headers().firstValue("WWW-Authenticate").orElseThrow())
        assertEquals("invalid_token", json.readTree(refusal.body()).text("code"))
    }

    /** Checks the lifetime of a key of Robot, between the two times that the database gave it. */
    private fun assertLifetime(list: JsonNode, key: Issued, days: Long) {
        val createdAt = principal(list, "Robot").required("keys").values().single { it.text("id") == key.keyId }.text("createdAt")
        assertEquals(Duration.ofDays(days), Duration.between(Instant.parse(createdAt), Instant.parse(key.expiresAt)))
    }

    private fun workspaces(program: Program): List<Pair<String, String>> =
        program.expect(200, "/api/v1/tenants/test/workspaces").required("workspaces").values().map { it.text("id") to it.text("role") }

    private fun principal(list: JsonNode, name: String): JsonNode =
        list.required("servicePrincipals").values().single { it.text("name") == name }

    private fun keyIds(list: JsonNode, name: String): List<String> = principal(list, name).required("keys").values().map { it.text("id") }

    private fun change(browser: HostedTestBrowser, status: Int, method: String, path: String, body: String?,
                       csrf: HostedCsrf?, revision: String?): JsonNode {
        val response = browser.expectResponse(status, path, method, body, csrf, revision?.let(::ifMatch).orEmpty())
        return if (response.body().isEmpty()) json.nullNode() else json.readTree(response.body())
    }

    private fun count(db: Connection, sql: String): Int = db.createStatement().use { statement ->
        statement.executeQuery(sql).use { rows -> rows.next(); rows.getInt(1) }
    }

    /** The rows of every table that contain [text]. */
    private fun occurrences(db: Connection, text: String): Int {
        val tables = db.createStatement().use { statement ->
            statement.executeQuery("SELECT tablename FROM pg_tables WHERE schemaname = 'public'").use { rows ->
                buildList { while (rows.next()) add(rows.getString(1)) }
            }
        }
        return tables.sumOf { table ->
            db.prepareStatement("""SELECT count(*) FROM public."$table" t WHERE strpos(CAST(t AS text), ?) > 0""").use { statement ->
                statement.setString(1, text)
                statement.executeQuery().use { rows -> rows.next(); rows.getInt(1) }
            }
        }
    }

    private fun seed(db: Connection, issuer: String) {
        db.autoCommit = false
        for (tenant in listOf("test", "other")) mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Tenant $tenant")
        val workspace = "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)"
        mutate(db, workspace, "test", "architecture", "Architecture")
        mutate(db, workspace, "test", "restricted", "Restricted")
        mutate(db, workspace, "other", "architecture", "Architecture of the other tenant")
        // Review is optional here, so that a person could save directly: a key still cannot.
        mutate(db, "UPDATE workspaces SET review_policy = 'optional' WHERE tenant_id = ? AND id = ?", "test", "architecture")
        for (subject in listOf("admin", "editor", "outsider", "stranger"))
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
        val membership = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
        mutate(db, membership, "test", "architecture", issuer, "admin", "administrator")
        mutate(db, membership, "test", "architecture", issuer, "editor", "editor")
        mutate(db, membership, "test", "restricted", issuer, "outsider", "administrator")
        mutate(db, membership, "other", "architecture", issuer, "stranger", "administrator")
        val binding = """INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
            VALUES (?, ?, ?, ?, 'git', ?::boolean, ?::boolean)"""
        mutate(db, binding, "test", "shop", "architecture", NAMESPACE + "model", "true", "true")
        // Every member reads a model bound without required grants; a service principal reads only what it is granted.
        mutate(db, binding, "test", "legacy", "architecture", "https://example.org/test/legacy/model", "false", "false")
        mutate(db, binding, "test", "secret", "restricted", "https://example.org/test/secret/model", "true", "true")
        mutate(db, binding, "other", "shop", "architecture", "https://example.org/other/shop/model", "true", "true")
        val grant = """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (?, ?, ?, ?, ?::text[], ?::text[])"""
        mutate(db, grant, "test", "shop", issuer, "admin", ALL_GRAPHS, ALL_GRAPHS)
        mutate(db, grant, "test", "shop", issuer, "editor", ALL_GRAPHS, ALL_GRAPHS)
        db.commit()
    }

    private companion object {
        const val ORIGIN = "https://platform.keys.example.org"
        const val workspace = "/api/v1/tenants/test/workspaces/architecture"
        const val principals = "$workspace/service-principals"
        const val model = "/api/v1/tenants/test/models/shop"
        const val NAMESPACE = "https://example.org/test/shop/"
        const val ABSENT = "00000000-0000-4000-8000-000000000000"
        const val ALL_GRAPHS = "{model,semantic,views,provenance}"
        const val LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel"
        const val TRIG = "application/trig"
        const val TURTLE = "text/turtle"
        const val readShop = """{"modelId":"shop","readRoles":["model","semantic","views","provenance"],"writeRoles":[]}"""
        const val writeShop =
            """{"modelId":"shop","readRoles":["model","semantic","views","provenance"],"writeRoles":["model","semantic","views","provenance"]}"""
        val stale = "0".repeat(64)
        val json: JsonMapper = JsonMapper.builder().build()

        /** A model of one element under the model's own IRIs. */
        val MODEL = """
            <${NAMESPACE}graph/model> { <${NAMESPACE}model> a <https://meta.linked.archi/core#Model> . }
            <${NAMESPACE}graph/semantic> { <${NAMESPACE}payments> <$LABEL> "Payments"@en . }
        """.trimIndent() + "\n"

        fun actorId(servicePrincipal: String) = HostedPrincipal(SERVICE_PRINCIPAL_ISSUER, servicePrincipal).editingActorId()

        fun bearer(token: String) = mapOf("Authorization" to "Bearer $token")

        fun ifMatch(revision: String) = mapOf("If-Match" to "\"$revision\"")

        fun encode(value: Any): String = json.writeValueAsString(value)

        fun part(trig: String) = mapOf("trig" to trig,
            "sha256" to HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(trig.toByteArray())))

        fun rename(base: String): String {
            fun label(text: String) = "<${NAMESPACE}graph/semantic> { <${NAMESPACE}payments> <$LABEL> \"$text\"@en . }\n"
            return encode(mapOf("baseVersion" to base, "removed" to part(label("Payments")), "added" to part(label("Imported payments"))))
        }

        /** A report definition that is shared with everybody who reads the model, unless [shared] says that the account keeps it. */
        fun report(name: String, shared: Boolean = true) = encode(mapOf("name" to name, "assets" to "0".repeat(64),
            "definition" to mapOf("kind" to "element-list")) + if (shared) emptyMap() else mapOf("shared" to false))

        /** A search that is shared with everybody who reads the model. */
        fun search(name: String) = encode(mapOf("name" to name, "shared" to true, "definition" to mapOf("kind" to "inventory")))

        /** A set of two documents under the workspace's address, as an authoring tool generates one (PD-16). */
        fun publication(extension: String): String {
            val namespace = "$ORIGIN/meta/test/architecture/$extension/1.0.0/"
            return encode(mapOf("public" to true, "documents" to listOf("metamodel#Keys", "onto#").map { local ->
                val iri = namespace + local
                mapOf("iri" to iri, "name" to "$extension-${local.substringBefore('#')}.ttl",
                    "content" to "<$iri> a <http://www.w3.org/2002/07/owl#Ontology> .\n")
            }))
        }

        /** An unsigned token claiming an administrator of the workspace: no key of the platform's. */
        fun unsigned(): String {
            fun segment(value: Map<String, Any>) = Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(value))
            return segment(mapOf("alg" to "none", "typ" to "JWT")) + "." +
                segment(mapOf("sub" to "admin", "tenant" to "test", "workspace" to "architecture", "role" to "administrator")) + "."
        }

        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())
    }
}
