package org.linkedarchi.platform.hosted

import java.net.http.HttpResponse
import java.sql.Connection
import java.util.concurrent.Executors
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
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

    @Test
    fun `accounts keep report definitions of their own and share them`() {
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer).use { app ->
                    db(postgres).use { seed(it, issuer.issuerUri) }
                    db(postgres).use { connection ->
                        Site.open(app, issuer, connection).use { site ->
                            ownDefinitions(site)
                            sharing(site)
                            together(site, postgres)
                            limits(site)
                            loweredRole(site)
                            removedMember(site)
                            removedModel(site)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `the role decides what an account does with report definitions beyond reading the shared ones`() {
        fun access(role: String, issuer: String = "https://issuer.example.test", read: Set<String> = hostedGraphRoles) =
            HostedModelBinding("shop", "architecture", "https://example.org/shop", "git", role, "four-eyes", true, read, emptySet())
                .reportDefinitionAccess(HostedPrincipal(issuer, "subject"))
        assertEquals(ReportDefinitionAccess(add = false, manage = false, keep = true), access("viewer"))
        for (role in listOf("analyst", "editor")) assertEquals(ReportDefinitionAccess(add = true, manage = false, keep = true), access(role), role)
        for (role in listOf("curator", "administrator")) assertEquals(ReportDefinitionAccess(add = true, manage = true, keep = true), access(role), role)
        // A program shares with the role of its key, and keeps no definitions of its own.
        assertEquals(ReportDefinitionAccess(add = false, manage = false, keep = false), access("viewer", SERVICE_PRINCIPAL_ISSUER))
        assertEquals(ReportDefinitionAccess(add = true, manage = false, keep = false), access("editor", SERVICE_PRINCIPAL_ISSUER))
        // An account that does not read every graph of the model has no report definitions.
        for (read in listOf(emptySet(), setOf("model"), hostedGraphRoles - "provenance")) assertNull(access("administrator", read = read), "$read")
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
                        assertEquals(listOf(0, 0), listOf("definitions", "own").map { list.required(it).size() })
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
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":"roadmap"},"owner":"editor"}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":"roadmap"},"shared":"no"}""",
                            """{"name":"Roadmap","assets":"$assets","definition":{"kind":"roadmap"},"shared":null}""",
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
                        list = change(second, 201, "POST", shop,
                            """{"name":"Quality","assets":"$assets","definition":{"kind":"quality","severity":""},"shared":true}""", secondCsrf, revision)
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

    private fun ownDefinitions(site: Site) {
        val seenByOthers = site.revision("editor")
        val listed = site.answer("viewer", 200, "GET", shop)
        assertEquals("no-store", listed.headers().firstValue("Cache-Control").orElse(""))

        // A viewer keeps a definition, which nobody else reads. The list of another account stays as it was.
        val kept = site.change("viewer", 201, "POST", shop, own("Unshown elements"))
        val id = kept.text("created")
        assertEquals(0, kept.required("definitions").size())
        val definition = kept.required("own").single()
        assertEquals(listOf(id, "Unshown elements", assets, site.id("viewer"), "Example Viewer"),
            listOf("id", "name", "assets", "authorId", "authorName").map { definition.text(it) })
        assertTrue(definition.required("own").asBoolean())
        assertEquals(json.readTree(questionDefinition), definition.required("definition"))
        assertTrue(definition.text("createdAt").matches(Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ")))
        assertEquals(emptyList<String>() to listOf("Unshown elements"), site.names("viewer"))
        for (other in listOf("analyst", "editor", "curator", "admin")) assertEquals(NOTHING, site.names(other), other)
        assertEquals(seenByOthers, site.revision("editor"))
        assertEquals(emptyList<String>(), site.rows("SELECT name FROM hosted_report_definitions"))

        // A change needs the session's CSRF token and the revision of the list as the account sees it.
        val one = "$shop/$id"
        for ((method, path, body) in listOf(Triple("POST", shop, own("Another")), Triple("DELETE", one, null),
                Triple("PUT", "$one/shared", null), Triple("DELETE", "$one/shared", null))) {
            site.change("viewer", 403, method, path, body, token = false)
            assertEquals("revision_required", site.change("viewer", 428, method, path, body, seen = null).text("code"), "$method $path")
            assertEquals("report_definitions_changed", site.change("viewer", 412, method, path, body, seen = STALE).text("code"), "$method $path")
            // The list that another account sees has another revision.
            site.change("viewer", 412, method, path, body, seen = seenByOthers)
        }
        for (invalid in listOf("\"yes\"", "null", "0", "[false]"))
            assertEquals("invalid_request", site.change("viewer", 400, "POST", shop, question("Another").dropLast(1) + ",\"shared\":$invalid}").text("code"), invalid)

        // One name once among an account's own definitions, whatever its case. Another account has its own names, and so
        // have the shared definitions.
        val taken = site.change("viewer", 409, "POST", shop, own("UNSHOWN elements"))
        assertEquals(listOf("report_definition_exists", "You already have a report definition of your own with this name."),
            listOf("code", "message").map { taken.text(it) })
        val editors = site.keep("editor", "Unshown elements")
        val shared = site.share("git-editor", "Unshown elements")
        assertEquals(listOf("Unshown elements") to listOf("Unshown elements"), site.names("viewer"))
        assertEquals(listOf("Unshown elements") to listOf("Unshown elements"), site.names("editor"))
        assertEquals(listOf("Unshown elements") to emptyList<String>(), site.names("curator"))

        // For every other account the definition does not exist, whatever the account's role.
        for (other in listOf("editor", "curator", "admin")) {
            for (method in listOf("PUT", "DELETE")) site.change(other, 404, method, "$one/shared")
            site.change(other, 404, "DELETE", one)
        }
        // A definition is one of its model.
        val elsewhere = site.keep("viewer", "Unshown elements", legacy)
        site.change("viewer", 404, "DELETE", "$shop/$elsewhere")
        site.change("viewer", 404, "PUT", "$shop/$elsewhere/shared")
        for (unknown in listOf(ABSENT, "not-a-definition")) {
            site.change("viewer", 404, "DELETE", "$shop/$unknown")
            for (method in listOf("PUT", "DELETE")) site.change("viewer", 404, method, "$shop/$unknown/shared")
        }

        // A viewer shares nothing. A definition that is not shared stays the viewer's own when its sharing is to stop.
        val refused = site.change("viewer", 403, "PUT", "$one/shared")
        assertEquals(listOf("forbidden", "Sharing a report definition requires an analyst, an editor, a curator or an administrator."),
            listOf("code", "message").map { refused.text(it) })
        val before = site.revision("viewer")
        assertEquals(before, site.change("viewer", 200, "DELETE", "$one/shared").text("revision"))
        assertEquals(listOf("Unshown elements") to listOf("Unshown elements"), site.names("viewer"))

        // The author removes it, and the audit log has nothing of an account's own definitions.
        val removed = site.answer("viewer", 200, "DELETE", one, revision = before)
        assertEquals("no-store", removed.headers().firstValue("Cache-Control").orElse(""))
        assertEquals("\"${site.revision("viewer")}\"", removed.headers().firstValue("ETag").orElseThrow())
        assertEquals(listOf("Unshown elements") to emptyList<String>(), site.names("viewer"))
        assertEquals(listOf("add"), site.actions())
        assertEquals(1, site.events("action = 'model.report-definition.add' AND actor_subject = 'git-editor' AND details->>'definition' = '$shared'"))

        site.change("editor", 200, "DELETE", "$shop/$editors")
        site.change("git-editor", 200, "DELETE", "$shop/$shared")
        site.change("viewer", 200, "DELETE", "$legacy/$elsewhere")
        assertEquals(0, site.count("SELECT (SELECT count(*) FROM hosted_report_definitions) + (SELECT count(*) FROM hosted_own_report_definitions)"))
        site.forgetTrail()
    }

    private fun sharing(site: Site) {
        fun event(action: String, actor: String, id: String, name: String, author: String) = site.events("""
            action = 'model.report-definition.$action' AND actor_subject = '$actor' AND model_id = 'shop' AND workspace_id = 'architecture'
            AND outcome = 'succeeded' AND details->>'definition' = '$id' AND details->>'name' = '$name' AND details->>'author' = '${site.id(author)}'""")

        // An analyst shares a definition of their own. It keeps its identifier and the time it was made.
        val name = "Applications by lifecycle"
        val id = site.keep("analyst", name)
        val one = "$shop/$id"
        val made = site.list("analyst").required("own").single().text("createdAt")
        val seenByViewer = site.revision("viewer")
        val seenAsOwn = site.revision("analyst")
        val shared = site.change("analyst", 200, "PUT", "$one/shared")
        // A request that was prepared while the definition was the author's own does not change the shared one.
        assertEquals("report_definitions_changed", site.change("analyst", 412, "DELETE", one, seen = seenAsOwn).text("code"))
        assertEquals(0, shared.required("own").size())
        val definition = shared.required("definitions").single()
        assertEquals(listOf(id, name, site.id("analyst"), made), listOf("id", "name", "authorId", "createdAt").map { definition.text(it) })
        assertTrue(definition.required("own").asBoolean())
        val seen = site.list("viewer").required("definitions").single()
        assertEquals(listOf(id, "Example Analyst"), listOf("id", "authorName").map { seen.text(it) })
        assertFalse(seen.required("own").asBoolean())
        assertNotEquals(seenByViewer, site.revision("viewer"))
        assertEquals(listOf(id), site.rows("SELECT id FROM hosted_report_definitions"))
        assertEquals(0, site.count("SELECT count(*) FROM hosted_own_report_definitions"))
        assertEquals(1, event("share", "analyst", id, name, "analyst"))

        // A definition that is shared already stays as it is.
        assertEquals(shared.text("revision"), site.change("analyst", 200, "PUT", "$one/shared").text("revision"))
        assertEquals(listOf("share"), site.actions())

        // A shared definition has its name alone among the shared ones.
        val same = site.keep("editor", name.uppercase())
        val taken = site.change("editor", 409, "PUT", "$shop/$same/shared")
        assertEquals(listOf("report_definition_exists", "A shared report definition already has this name."), listOf("code", "message").map { taken.text(it) })
        assertEquals(listOf(name) to listOf(name.uppercase()), site.names("editor"))
        site.change("editor", 200, "DELETE", "$shop/$same")

        // The author stops the sharing, or a curator or an administrator does.
        site.change("viewer", 403, "DELETE", "$one/shared")
        val others = site.change("editor", 403, "DELETE", "$one/shared")
        assertEquals("Stopping the sharing of another account's report definition requires a curator or an administrator.", others.text("message"))
        val own = site.change("analyst", 200, "DELETE", "$one/shared")
        assertEquals(seenAsOwn, own.text("revision"))
        site.change("analyst", 412, "DELETE", one, seen = shared.text("revision"))
        assertEquals(0, own.required("definitions").size())
        assertEquals(listOf(id, name, made), listOf("id", "name", "createdAt").map { own.required("own").single().text(it) })
        for (other in listOf("viewer", "editor", "curator", "admin")) assertEquals(NOTHING, site.names(other), other)
        assertEquals(0, site.count("SELECT count(*) FROM hosted_report_definitions"))
        assertEquals(1, event("unshare", "analyst", id, name, "analyst"))
        assertEquals(own.text("revision"), site.change("analyst", 200, "DELETE", "$one/shared").text("revision"))
        assertEquals(listOf("share", "unshare"), site.actions())

        // A curator stops the sharing of another account's definition, which is its author's own again.
        site.change("analyst", 200, "PUT", "$one/shared")
        val stopped = site.change("curator", 200, "DELETE", "$one/shared")
        assertEquals(listOf(0, 0), listOf("definitions", "own").map { stopped.required(it).size() })
        assertEquals(emptyList<String>() to listOf(name), site.names("analyst"))
        assertEquals(1, event("unshare", "curator", id, name, "analyst"))

        // The author's own names apply to a definition that comes back, whoever stops its sharing.
        site.change("analyst", 200, "PUT", "$one/shared")
        val twin = site.keep("analyst", name)
        val authors = site.change("analyst", 409, "DELETE", "$one/shared")
        assertEquals(listOf("report_definition_exists", "You already have a report definition of your own with this name."),
            listOf("code", "message").map { authors.text(it) })
        val curators = site.change("admin", 409, "DELETE", "$one/shared")
        assertEquals(listOf("report_definition_exists", "The author already has a report definition of their own with this name."),
            listOf("code", "message").map { curators.text(it) })
        assertEquals(listOf(name) to listOf(name), site.names("analyst"))
        site.change("analyst", 200, "DELETE", "$shop/$twin")
        site.change("admin", 200, "DELETE", "$one/shared")
        assertEquals(1, event("unshare", "admin", id, name, "analyst"))
        assertEquals(listOf("share", "unshare", "share", "unshare", "share", "unshare"), site.actions())

        // Removing a shared definition is in the audit log, and removing an account's own is not.
        site.change("analyst", 200, "PUT", "$one/shared")
        site.change("analyst", 200, "DELETE", one)
        assertEquals(1, event("remove", "analyst", id, name, "analyst"))
        assertEquals(NOTHING, site.names("analyst"))
        site.forgetTrail()
    }

    private fun together(site: Site, postgres: PostgreSQLContainer) {
        /**
         * Sends [requests] while another connection holds the row that [held] selects, and returns the statuses of their
         * answers. Every request waits for a lock before the row is released.
         */
        fun send(held: String, requests: List<() -> HttpResponse<ByteArray>>): List<Int> = db(postgres).use { holder ->
            // The common pool has fewer threads than there are requests on a computer with few processors.
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                holder.autoCommit = false
                holder.createStatement().use { it.executeQuery("$held FOR UPDATE").close() }
                val sent = requests.map { request -> executor.submit<HttpResponse<ByteArray>> { request() } }
                site.awaitWaiting(requests.size)
                holder.commit()
                sent.map { it.get().statusCode() }
            }
        }

        // Two requests that were prepared against the same list do not both change it. The limits count on that. The
        // database reads the account's row when it stores a definition of that account. So a request that has read the
        // list waits while that row is held, with its definition not yet kept. A second request that nothing stopped
        // would read the same list meanwhile, and both definitions would be kept.
        val seen = site.revision("editor")
        val statuses = send("SELECT subject FROM principals WHERE subject = 'editor'",
            listOf("First of two", "Second of two").map { name -> { site.response("editor", "POST", shop, own(name), seen) } })
        assertEquals(listOf(201, 412), statuses.sorted())
        val kept = site.list("editor").required("own").single()
        // What an account keeps for itself leaves the list of another account as it was, so neither request is refused.
        val accounts = listOf("viewer", "analyst")
        val seenBy = accounts.associateWith { site.revision(it) }
        assertEquals(listOf(201, 201), send("SELECT id FROM workspaces WHERE tenant_id = 'test' AND id = 'architecture'",
            accounts.map { account -> { site.response(account, "POST", shop, own("Kept by the $account"), seenBy.getValue(account)) } }))

        site.change("editor", 200, "DELETE", "$shop/${kept.text("id")}")
        for (account in accounts) site.change(account, 200, "DELETE", "$shop/${site.list(account).required("own").single().text("id")}")
        assertEquals(0, site.count("SELECT (SELECT count(*) FROM hosted_report_definitions) + (SELECT count(*) FROM hosted_own_report_definitions)"))
        site.forgetTrail()
    }

    private fun limits(site: Site) {
        // An account keeps a bounded number of definitions of its own for a model, whatever the other accounts keep.
        site.fill("analyst", shared = false, 200)
        val full = site.change("analyst", 409, "POST", legacy, own("One more"))
        assertEquals(listOf("report_definition_limit", "You keep at most 200 report definitions of your own for a model. Remove one first."),
            listOf("code", "message").map { full.text(it) })
        site.keep("editor", "One more", legacy)
        assertEquals(200, site.list("analyst", legacy).required("own").size())

        // A definition comes back only to an author who has room for it.
        val shared = site.share("analyst", "Shared at the limit", legacy)
        assertEquals("You keep at most 200 report definitions of your own for a model. Remove one first.",
            site.change("analyst", 409, "DELETE", "$legacy/$shared/shared").text("message"))
        val curators = site.change("curator", 409, "DELETE", "$legacy/$shared/shared")
        assertEquals(listOf("report_definition_limit", "The author already keeps 200 report definitions of their own for this model."),
            listOf("code", "message").map { curators.text(it) })
        assertEquals(listOf("Shared at the limit"), site.names("viewer", legacy).first)

        // A model keeps a bounded number of shared definitions. An account still keeps its own.
        site.fill("editor", shared = true, 199)
        assertEquals(200, site.list("viewer", legacy).required("definitions").size())
        val model = site.change("editor", 409, "POST", legacy, question("Shared beyond the limit"))
        assertEquals(listOf("report_definition_limit", "This model keeps at most 200 shared report definitions. Remove one first."),
            listOf("code", "message").map { model.text(it) })
        val kept = site.keep("editor", "Kept beyond the limit", legacy)
        assertEquals("report_definition_limit", site.change("editor", 409, "PUT", "$legacy/$kept/shared").text("code"))
        assertEquals(listOf("Kept beyond the limit", "One more"), site.names("editor", legacy).second)
        assertEquals(listOf("add"), site.actions())
        site.forgetTrail()
    }

    private fun loweredRole(site: Site) {
        val shared = site.share("analyst", "Shared while an analyst")
        val own = site.keep("analyst", "An analyst's own")
        site.role("analyst", "viewer")

        // The author looks after a shared definition only while the author may still share.
        for ((method, path) in listOf("DELETE" to "$shop/$shared", "DELETE" to "$shop/$shared/shared")) {
            val refused = site.change("analyst", 403, method, path)
            assertTrue(refused.text("message").endsWith("a report definition that you shared requires an analyst, an editor, a curator or an administrator."), refused.text("message"))
        }
        site.change("analyst", 403, "PUT", "$shop/$own/shared")
        site.change("analyst", 403, "POST", shop, question("Shared as a viewer"))
        // What the account keeps for itself does not depend on the role.
        val another = site.keep("analyst", "A viewer's own")
        site.change("analyst", 200, "DELETE", "$shop/$another")
        assertEquals(listOf("Shared while an analyst") to listOf("An analyst's own"), site.names("analyst"))

        // A curator gives the definition back to its author, whatever the author's role is now.
        site.change("curator", 200, "DELETE", "$shop/$shared/shared")
        assertEquals(emptyList<String>() to listOf("An analyst's own", "Shared while an analyst"), site.names("analyst"))
        site.role("analyst", "analyst")
        for (id in listOf(shared, own)) site.change("analyst", 200, "DELETE", "$shop/$id")
        site.forgetTrail()
    }

    private fun removedMember(site: Site) {
        // The colleague is an analyst of the one workspace and a viewer of the other.
        val shared = site.share("colleague", "Shared by a colleague")
        site.keep("colleague", "A colleague's own")
        site.keep("colleague", "A colleague's own for another model", legacy)
        val elsewhere = site.keep("colleague", "A colleague's own in another workspace", secret)
        // Another tenant has a workspace and a model with the same identifiers. The colleague keeps a definition for
        // each of the two models, and each model lists the one that was kept for it.
        val abroad = site.keep("colleague", "A colleague's own in another tenant", abroadShop)
        assertEquals(listOf("Shared by a colleague") to listOf("A colleague's own"), site.names("colleague"))
        assertEquals(listOf(abroad), site.list("colleague", abroadShop).required("own").values().map { it.text("id") })
        site.keep("viewer", "A viewer's own")

        val members = "/api/v1/tenants/test/workspaces/architecture/members"
        site.answer("admin", 200, "DELETE", "$members/${site.id("colleague")}", revision = site.answer("admin", 200, "GET", members).let {
            json.readTree(it.body()).text("revision")
        })

        // The definitions that the member kept for the workspace's models are deleted. What the member keeps for
        // another workspace stays.
        site.answer("colleague", 404, "GET", shop)
        assertEquals(listOf("abroad/shop", "test/secret"),
            site.rows("SELECT tenant_id || '/' || model_id FROM hosted_own_report_definitions WHERE author_subject = 'colleague' ORDER BY 1"))
        assertEquals(listOf(elsewhere), site.list("colleague", secret).required("own").values().map { it.text("id") })
        val inOtherTenant = site.list("colleague", abroadShop)
        assertEquals(listOf(emptyList(), listOf(abroad)), listOf("definitions", "own").map { part -> inOtherTenant.required(part).values().map { it.text("id") } })
        assertEquals(listOf("Shared by a colleague") to listOf("A viewer's own"), site.names("viewer"))

        // The definition that the member shared stays, with the member's name.
        val left = site.list("viewer").required("definitions").single()
        assertEquals(listOf(shared, "Example Colleague", site.id("colleague")), listOf("id", "authorName", "authorId").map { left.text(it) })
        // It cannot go back to an author who would not read it, so a curator removes it.
        val refused = site.change("curator", 409, "DELETE", "$shop/$shared/shared")
        assertEquals(listOf("author_not_member",
            "The author of this report definition is no longer a member of the workspace, so the definition cannot go back to its author. Remove it instead."),
            listOf("code", "message").map { refused.text(it) })
        assertEquals(listOf("Shared by a colleague"), site.names("curator").first)
        assertEquals(0, site.count("SELECT count(*) FROM hosted_own_report_definitions WHERE author_subject = 'colleague' AND tenant_id = 'test' AND model_id = 'shop'"))
        site.change("curator", 200, "DELETE", "$shop/$shared")
        assertEquals(1, site.events("action = 'model.report-definition.remove' AND actor_subject = 'curator' AND details->>'author' = '${site.id("colleague")}'"))
        assertEquals(listOf("add", "remove"), site.actions())
    }

    private fun removedModel(site: Site) {
        val kept = "SELECT (SELECT count(*) FROM hosted_report_definitions WHERE model_id = 'legacy') + (SELECT count(*) FROM hosted_own_report_definitions WHERE model_id = 'legacy')"
        val before = site.count(kept)
        assertTrue(before > 400, "$before")

        // A removed model answers nobody and keeps its report definitions, for the operator who brings it back.
        site.answer("admin", 204, "DELETE", "/api/v1/tenants/test/workspaces/architecture/models/legacy")
        site.answer("viewer", 404, "GET", legacy)
        assertEquals(before, site.count(kept))

        // The definitions are deleted with the model's row, the shared ones and every account's own.
        site.db.createStatement().use { it.executeUpdate("DELETE FROM hosted_model_bindings WHERE model_id = 'legacy'") }
        assertEquals(0, site.count(kept))
    }

    /** The running installation, as its members and its database see it. */
    private class Site(val db: Connection, private val issuer: String, private val accounts: Map<String, HostedTestBrowser>,
                       private val csrf: Map<String, HostedCsrf>) : AutoCloseable {
        fun id(subject: String) = HostedPrincipal(issuer, subject).editingActorId()

        /** Sends a request as [subject] and returns its answer, which has to have [status]. */
        fun answer(subject: String, status: Int, method: String, path: String, body: String? = null, revision: String? = null,
                   token: Boolean = true): HttpResponse<ByteArray> =
            accounts.getValue(subject).expectResponse(status, path, method, body, csrf.getValue(subject).takeIf { token },
                revision?.let { mapOf("If-Match" to "\"$it\"") }.orEmpty())

        /** Sends a change as [subject] with the revision [seen], and returns its answer, whatever its status. */
        fun response(subject: String, method: String, path: String, body: String?, seen: String): HttpResponse<ByteArray> =
            accounts.getValue(subject).response(path, method, body, csrf.getValue(subject), mapOf("If-Match" to "\"$seen\""))

        /** The report definitions of the model at [path] as [subject] sees them. */
        fun list(subject: String, path: String = shop): JsonNode = json.readTree(answer(subject, 200, "GET", path).body())

        fun revision(subject: String, path: String = shop): String = list(subject, path).text("revision")

        /** The names of the shared definitions that [subject] sees, and the names of the account's own. */
        fun names(subject: String, path: String = shop): Pair<List<String>, List<String>> = list(subject, path).let { list ->
            list.required("definitions").values().map { it.text("name") } to list.required("own").values().map { it.text("name") }
        }

        /**
         * Sends a change as [subject] and returns its answer, which has to have [status]. The request names the list as
         * the account sees it now, unless [seen] is another revision, or null for a request that names none.
         */
        fun change(subject: String, status: Int, method: String, path: String, body: String? = null, seen: String? = NOW,
                   token: Boolean = true): JsonNode {
            val revision = if (seen == NOW) revision(subject, path.substringBefore(ROUTE) + ROUTE) else seen
            return answer(subject, status, method, path, body, revision, token).body().let { if (it.isEmpty()) json.nullNode() else json.readTree(it) }
        }

        /** Adds a definition that [subject] keeps as its own, and returns its identifier. */
        fun keep(subject: String, name: String, path: String = shop): String = change(subject, 201, "POST", path, own(name)).text("created")

        /** Adds a definition that [subject] shares, and returns its identifier. */
        fun share(subject: String, name: String, path: String = shop): String = change(subject, 201, "POST", path, question(name)).text("created")

        fun role(subject: String, role: String) =
            mutate(db, "UPDATE workspace_memberships SET role = ? WHERE workspace_id = 'architecture' AND subject = ?", role, subject)

        /** Gives [subject] [count] definitions for the second model, as an account or a model that reached the limit has them. */
        fun fill(subject: String, shared: Boolean, count: Int) = db.prepareStatement("""
            INSERT INTO ${if (shared) "hosted_report_definitions" else "hosted_own_report_definitions"}
                   (tenant_id, model_id, id, name, assets, definition, author_issuer, author_subject)
            SELECT 'test', 'legacy', gen_random_uuid(), ? || n, ?, '{"kind":"roadmap"}'::jsonb, ?, ?
              FROM generate_series(1, ?) AS n
        """.trimIndent()).use {
            it.setString(1, "Filled for $subject, ${if (shared) "shared" else "own"} ")
            it.setString(2, assets)
            it.setString(3, issuer)
            it.setString(4, subject)
            it.setInt(5, count)
            assertEquals(count, it.executeUpdate())
        }

        fun count(sql: String): Int = db.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows -> rows.next(); rows.getInt(1) }
        }

        fun rows(sql: String): List<String> = db.createStatement().use { statement ->
            statement.executeQuery(sql).use { rows -> buildList { while (rows.next()) add(rows.getString(1)) } }
        }

        /** The events of report definitions in the audit log since the part of the test before this one. */
        fun events(where: String = "true") =
            count("SELECT count(*) FROM audit_events WHERE action LIKE 'model.report-definition.%' AND id > $trail AND $where")

        /** What was done to report definitions since the part of the test before this one, in the order of the audit log. */
        fun actions(): List<String> =
            rows("SELECT replace(action, 'model.report-definition.', '') FROM audit_events WHERE action LIKE 'model.report-definition.%' AND id > $trail ORDER BY id")

        /** Later counts leave out the events that are in the audit log now. The log itself cannot be changed. */
        fun forgetTrail() {
            trail = count("SELECT COALESCE(max(id), 0) FROM audit_events")
        }

        private var trail = 0

        /** Waits until [count] requests wait for a lock in this installation's database. */
        fun awaitWaiting(count: Int) {
            val limit = System.nanoTime() + 10_000_000_000
            while (count("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'") != count) {
                assertTrue(System.nanoTime() < limit, "There are not $count requests that wait for a lock")
                Thread.sleep(20)
            }
        }

        override fun close() = accounts.values.forEach(HostedTestBrowser::close)

        companion object {
            fun open(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, db: Connection): Site {
                val accounts = listOf("viewer", "analyst", "editor", "git-editor", "curator", "admin", "colleague").associateWith { browser(app) }
                return Site(db, issuer.issuerUri, accounts, accounts.mapValues { (subject, browser) -> browser.login(issuer, subject) })
            }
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
                "scoped-editor" to "editor", "curator" to "curator", "admin" to "administrator", "colleague" to "analyst")) {
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
            mutate(db, membership, "test", "architecture", issuer, subject, role)
        }
        mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, "outsider")
        mutate(db, membership, "test", "restricted", issuer, "outsider", "administrator")
        mutate(db, membership, "test", "restricted", issuer, "colleague", "viewer")
        val binding = """INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
            VALUES (?, ?, ?, ?, 'git', ?::boolean, ?::boolean)"""
        mutate(db, binding, "test", "shop", "architecture", "https://example.org/shop", "true", "true")
        mutate(db, binding, "test", "legacy", "architecture", "https://example.org/legacy", "false", "false")
        mutate(db, binding, "test", "secret", "restricted", "https://example.org/secret", "false", "false")
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", "abroad", "Another tenant")
        mutate(db, workspace, "abroad", "architecture", "Architecture")
        mutate(db, membership, "abroad", "architecture", issuer, "colleague", "viewer")
        mutate(db, binding, "abroad", "shop", "architecture", "https://example.org/abroad/shop", "false", "false")
        val grant = """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (?, ?, ?, ?, ?::text[], ?::text[])"""
        for (subject in listOf("viewer", "analyst", "curator", "admin", "colleague"))
            mutate(db, grant, "test", "shop", issuer, subject, "{model,semantic,views,provenance}", "{}")
        for (subject in listOf("editor", "git-editor"))
            mutate(db, grant, "test", "shop", issuer, subject, "{model,semantic,views,provenance}", "{model,semantic,views}")
        mutate(db, grant, "test", "shop", issuer, "scoped-editor", "{model}", "{model}")
        db.commit()
    }

    private companion object {
        const val shop = "/api/v1/tenants/test/models/shop/report-definitions"
        const val legacy = "/api/v1/tenants/test/models/legacy/report-definitions"
        const val secret = "/api/v1/tenants/test/models/secret/report-definitions"
        const val abroadShop = "/api/v1/tenants/abroad/models/shop/report-definitions"
        const val ROUTE = "/report-definitions"
        const val ABSENT = "00000000-0000-4000-8000-000000000000"

        /** Stands for the revision of the list as the account sees it when the request is sent. */
        const val NOW = "now"
        val STALE = "0".repeat(64)

        /** The names that an account sees when there are no shared definitions and the account keeps none. */
        val NOTHING = emptyList<String>() to emptyList<String>()
        const val assets = "a8e6be7c7c2d7fafeddf7fb8497293a8bf0b7cd391824594256bc563805e41b3"
        const val questionDefinition = """{"kind":"question","iri":"https://example.org/questions#unshown","bindings":{"scope":"https://example.org/shop","other":""},"tableOnly":false}"""
        val json: JsonMapper = JsonMapper.builder().build()

        fun question(name: String) = """{"name":"$name","assets":"$assets","definition":$questionDefinition}"""

        /** The request for a definition that the account keeps as its own. */
        fun own(name: String) = question(name).dropLast(1) + ",\"shared\":false}"

        fun JsonNode.text(field: String): String = required(field).asString()
    }
}
