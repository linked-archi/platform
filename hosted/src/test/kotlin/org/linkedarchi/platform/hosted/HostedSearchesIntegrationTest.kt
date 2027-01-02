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

class HostedSearchesIntegrationTest {
    @Test
    fun `accounts keep searches of their own and share them for a model they read whole`() {
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer).use { app ->
                    db(postgres).use { seed(it, issuer.issuerUri) }
                    db(postgres).use { connection ->
                        Site.open(app, issuer, connection).use { site ->
                            strangers(app, issuer, site)
                            ownSearches(site)
                            sharing(site)
                            marks(site)
                            limits(site, postgres)
                            locks(site, postgres)
                            removedMember(site)
                            removedModel(site)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun `the role decides what an account does with searches beyond reading the shared ones`() {
        fun access(role: String, issuer: String = "https://issuer.example.test", read: Set<String> = hostedGraphRoles) =
            HostedModelBinding("shop", "architecture", "https://example.org/shop", "git", role, "four-eyes", true, read, emptySet())
                .searchAccess(HostedPrincipal(issuer, "subject"))
        assertEquals(SearchAccess(add = true, share = false, manage = false), access("viewer"))
        for (role in listOf("analyst", "editor")) assertEquals(SearchAccess(add = true, share = true, manage = false), access(role), role)
        for (role in listOf("curator", "administrator")) assertEquals(SearchAccess(add = true, share = true, manage = true), access(role), role)
        // A program reads the shared searches and does nothing else, whatever the role of its key.
        for (role in listOf("viewer", "analyst", "editor"))
            assertEquals(SearchAccess(add = false, share = false, manage = false), access(role, SERVICE_PRINCIPAL_ISSUER), role)
        // An account that does not read every graph of the model has no searches.
        for (read in listOf(emptySet(), setOf("model"), hostedGraphRoles - "provenance")) assertNull(access("administrator", read = read), "$read")
    }

    private fun strangers(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, site: Site) {
        val kept = site.send("editor", 201, "POST", SHOP, search("Kept by the editor", shared = true))
        val one = "$SHOP/${kept.text("id")}"
        val seen = Site.ifMatch(kept.text("revision"))
        // Every request that changes something: its method, its path, its body and its headers.
        val changes = listOf(
            Change("POST", SHOP, search("Added by a stranger")),
            Change("PATCH", one, """{"name":"Taken over"}""", seen),
            Change("DELETE", one, null, seen),
        ) + MARKS.flatMap { mark -> listOf("PUT", "DELETE").map { Change(it, "$one/$mark", null) } }

        browser(app).use { it.expect(401, SHOP) }
        // A model of a workspace that the account is no member of does not exist for the account.
        browser(app).use { outsider ->
            val csrf = outsider.login(issuer, "outsider")
            outsider.expect(404, SHOP)
            for (change in changes) outsider.expectResponse(404, change.path, change.method, change.body, csrf, change.headers)
        }
        // An account that reads only some of the model's graphs has no searches.
        browser(app).use { scoped ->
            val csrf = scoped.login(issuer, "scoped-editor")
            assertEquals("forbidden", scoped.expect(403, SHOP).text("code"))
            for (change in changes) {
                val refusal = scoped.expectResponse(403, change.path, change.method, change.body, csrf, change.headers)
                assertEquals("forbidden", json.readTree(refusal.body()).text("code"), "${change.method} ${change.path}")
            }
        }
        assertEquals(listOf("Kept by the editor"), site.names("viewer"))
        site.send("editor", 204, "DELETE", one, revision = kept.text("revision"))
        site.forgetTrail()
    }

    private fun ownSearches(site: Site) {
        val listed = site.answer("viewer", 200, "GET", SHOP)
        assertEquals("no-store", listed.headers().firstValue("Cache-Control").orElse(""))
        assertEquals(json.readTree("""{"searches":[]}"""), json.readTree(listed.body()))

        // A change needs the session's CSRF token and a record that the platform can keep.
        site.send("viewer", 403, "POST", SHOP, search("Payment applications"), token = false)
        for (invalid in listOf(
            """{"definition":$DEFINITION}""",
            """{"name":"Payment applications"}""",
            """{"name":" Payment applications","definition":$DEFINITION}""",
            """{"name":"Payment applications ","definition":$DEFINITION}""",
            """{"name":7,"definition":$DEFINITION}""",
            """{"name":null,"definition":$DEFINITION}""",
            """{"name":"","definition":$DEFINITION}""",
            """{"name":"Payment\u0007applications","definition":$DEFINITION}""",
            """{"name":"Payment\napplications","definition":$DEFINITION}""",
            """{"name":"Half a pair \ud800","definition":$DEFINITION}""",
            """{"name":"Payment applications","description":"","definition":$DEFINITION}""",
            """{"name":"Payment applications","description":" Applications","definition":$DEFINITION}""",
            """{"name":"Payment applications","description":7,"definition":$DEFINITION}""",
            """{"name":"Payment applications","description":"Two\nlines","definition":$DEFINITION}""",
            """{"name":"Payment applications","definition":null}""",
            """{"name":"Payment applications","definition":["inventory"]}""",
            """{"name":"Payment applications","definition":{"text":"payment"}}""",
            """{"name":"Payment applications","definition":{"kind":7}}""",
            """{"name":"Payment applications","definition":{"kind":"Inventory search"}}""",
            """{"name":"Payment applications","definition":{"kind":"inventory","limit":1.5}}""",
            """{"name":"Payment applications","definition":{"kind":"inventory","limit":99999999999999999999}}""",
            """{"name":"Payment applications","definition":{"kind":"inventory","text":"a\u0000b"}}""",
            """{"name":"Payment applications","definition":{"kind":"inventory","kind":"report"}}""",
            """{"name":"Payment applications","definition":$DEFINITION,"shared":"yes"}""",
            """{"name":"Payment applications","definition":$DEFINITION,"shared":null}""",
            """{"name":"Payment applications","definition":$DEFINITION,"owner":"curator"}""",
            """{"name":"Payment applications","definition":$DEFINITION} trailing""",
            """["Payment applications"]""",
            "{}",
            "not JSON",
        )) assertEquals("invalid_request", site.send("viewer", 400, "POST", SHOP, invalid).text("code"), invalid)
        site.send("viewer", 400, "POST", SHOP, search("Payment applications", definition = """{"kind":"inventory","text":"${"n".repeat(70 * 1024)}"}"""))
        assertEquals(0, site.list("viewer").size)

        // The search comes back as it was given, under the account that keeps it.
        val added = site.answer("viewer", 201, "POST", SHOP, search("Payment applications", description = "Applications that take payments"))
        var kept = json.readTree(added.body())
        assertEquals("\"${kept.text("revision")}\"", added.headers().firstValue("ETag").orElseThrow())
        assertEquals("no-store", added.headers().firstValue("Cache-Control").orElse(""))
        val id = kept.text("id")
        assertTrue(id.matches(Regex("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}")), id)
        assertTrue(kept.text("revision").matches(Regex("[a-f0-9]{64}")))
        assertEquals(listOf("Payment applications", "Applications that take payments", site.id("viewer"), "Example Viewer"),
            listOf("name", "description", "authorId", "authorName").map { kept.text(it) })
        assertEquals(json.readTree(DEFINITION), kept.required("definition"))
        assertEquals(listOf(false, true, false, false), listOf("shared", "own", "favourite", "opensFirst").map { kept.required(it).asBoolean() })
        assertTrue(kept.text("createdAt").matches(Regex("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ")))
        assertEquals(kept.text("createdAt"), kept.text("changedAt"))
        assertEquals(kept, site.list("viewer").single())
        assertEquals(0, site.list("viewer", LEGACY).size)

        // Nobody else sees it, whatever the role. A request for it is answered as one for a search that does not exist.
        assertEquals(0, site.list("curator").size)
        for ((method, part, body) in listOf(Triple("PATCH", "", """{"name":"Taken over"}"""), Triple("DELETE", "", null),
                Triple("PUT", "/favourite", null), Triple("DELETE", "/favourite", null),
                Triple("PUT", "/opens-first", null), Triple("DELETE", "/opens-first", null))) {
            val revision = kept.text("revision").takeIf { part.isEmpty() }
            val unknown = site.answer("curator", 404, method, "$SHOP/$ABSENT$part", body, revision)
            val hidden = site.answer("curator", 404, method, "$SHOP/$id$part", body, revision)
            assertEquals(unknown.body().decodeToString(), hidden.body().decodeToString(), "$method $part")
        }

        // One name once among an account's own searches, whatever its case. Another account uses the name for its own.
        assertEquals("search_exists", site.send("viewer", 409, "POST", SHOP, search("PAYMENT applications")).text("code"))
        val another = site.send("analyst", 201, "POST", SHOP, search("Payment applications"))
        assertEquals("Example Analyst", another.text("authorName"))

        // A change names the revision of the search that the account saw.
        val rename = """{"name":"Payment systems"}"""
        assertEquals("revision_required", site.send("viewer", 428, "PATCH", "$SHOP/$id", rename).text("code"))
        assertEquals("invalid_request", site.send("viewer", 400, "PATCH", "$SHOP/$id", rename, "not-a-revision").text("code"))
        val refused = site.send("viewer", 412, "PATCH", "$SHOP/$id", rename, STALE)
        assertEquals("search_changed", refused.text("code"))
        assertEquals(kept, refused.required("search"))
        site.send("viewer", 403, "PATCH", "$SHOP/$id", rename, kept.text("revision"), token = false)
        for (unknown in listOf("$SHOP/$ABSENT", "$SHOP/not-a-search", "$LEGACY/$id"))
            assertEquals("not_found", site.send("viewer", 404, "PATCH", unknown, rename, kept.text("revision")).text("code"), unknown)
        for (invalid in listOf("{}", "[]", """{"id":"$ABSENT"}""", """{"name":null}""", """{"name":""}""", """{"definition":null}""",
                """{"description":""}""", """{"shared":null}""", """{"shared":"yes"}""", """{"name":"Payment systems","owner":"curator"}"""))
            assertEquals("invalid_request", site.send("viewer", 400, "PATCH", "$SHOP/$id", invalid, kept.text("revision")).text("code"), invalid)
        assertEquals(kept, site.list("viewer").single())

        // It is changed in place: the identifier stays, and the revision changes with what the search says.
        val before = kept.text("revision")
        val changed = site.answer("viewer", 200, "PATCH", "$SHOP/$id",
            """{"name":"Payment systems","description":null,"definition":$OTHER_DEFINITION}""", before)
        kept = json.readTree(changed.body())
        assertEquals("\"${kept.text("revision")}\"", changed.headers().firstValue("ETag").orElseThrow())
        assertEquals(listOf(id, "Payment systems"), listOf(kept.text("id"), kept.text("name")))
        assertFalse(kept.has("description"))
        assertEquals(json.readTree(OTHER_DEFINITION), kept.required("definition"))
        assertNotEquals(before, kept.text("revision"))
        assertEquals(kept, site.send("viewer", 412, "PATCH", "$SHOP/$id", rename, before).required("search"))
        // A change that says what the search says already writes nothing.
        assertEquals(kept, site.send("viewer", 200, "PATCH", "$SHOP/$id", rename, kept.text("revision")))
        kept = site.send("viewer", 200, "PATCH", "$SHOP/$id", """{"name":"PAYMENT systems","description":"Systems that take payments"}""", kept.text("revision"))
        assertEquals(listOf("PAYMENT systems", "Systems that take payments"), listOf(kept.text("name"), kept.text("description")))
        assertEquals("search_exists", site.send("analyst", 409, "POST", SHOP, search("payment APPLICATIONS")).text("code"))

        // A viewer shares nothing.
        assertEquals("forbidden", site.send("viewer", 403, "PATCH", "$SHOP/$id", """{"shared":true}""", kept.text("revision")).text("code"))
        assertEquals("forbidden", site.send("viewer", 403, "POST", SHOP, search("Shared by a viewer", shared = true)).text("code"))

        // Removing needs the revision as well.
        assertEquals("revision_required", site.send("viewer", 428, "DELETE", "$SHOP/$id").text("code"))
        assertEquals(kept, site.send("viewer", 412, "DELETE", "$SHOP/$id", revision = STALE).required("search"))
        site.send("viewer", 403, "DELETE", "$SHOP/$id", revision = kept.text("revision"), token = false)
        assertEquals(0, site.answer("viewer", 204, "DELETE", "$SHOP/$id", revision = kept.text("revision")).body().size)
        site.send("viewer", 404, "DELETE", "$SHOP/$id", revision = kept.text("revision"))
        assertEquals(0, site.list("viewer").size)
        site.send("analyst", 204, "DELETE", "$SHOP/${another.text("id")}", revision = another.text("revision"))

        // The audit log has nothing of an account's own searches.
        assertEquals(0, site.events())
    }

    private fun sharing(site: Site) {
        // An analyst shares a search, and everybody who reads the whole model reads it.
        var shared = site.send("analyst", 201, "POST", SHOP, search("Payment applications", shared = true))
        val id = shared.text("id")
        assertEquals(listOf(true, true), listOf("shared", "own").map { shared.required(it).asBoolean() })
        val seen = site.list("viewer").single()
        assertEquals(listOf(id, shared.text("revision"), site.id("analyst"), "Example Analyst"),
            listOf("id", "revision", "authorId", "authorName").map { seen.text(it) })
        assertFalse(seen.required("own").asBoolean())
        assertEquals(0, site.list("viewer", LEGACY).size)

        // One name once among the shared searches of a model, whatever its case. An account's own searches are another set.
        assertEquals("search_exists", site.send("editor", 409, "POST", SHOP, search("PAYMENT applications", shared = true)).text("code"))
        val own = site.send("editor", 201, "POST", SHOP, search("payment APPLICATIONS"))
        assertEquals("search_exists",
            site.send("editor", 409, "PATCH", "$SHOP/${own.text("id")}", """{"shared":true}""", own.text("revision")).text("code"))
        var retired = site.send("editor", 200, "PATCH", "$SHOP/${own.text("id")}", """{"shared":true,"name":"Retired applications"}""", own.text("revision"))
        assertEquals(listOf(own.text("id"), "true"), listOf(retired.text("id"), retired.required("shared").asBoolean().toString()))
        assertEquals(listOf("Payment applications", "Retired applications"), site.names("viewer"))

        // The author changes a shared search in place. Another editor and a viewer do not.
        for (subject in listOf("viewer", "git-editor")) {
            assertEquals("forbidden", site.send(subject, 403, "PATCH", "$SHOP/$id", """{"name":"Taken over"}""", shared.text("revision")).text("code"))
            assertEquals("forbidden", site.send(subject, 403, "PATCH", "$SHOP/$id", """{"shared":false}""", shared.text("revision")).text("code"))
            assertEquals("forbidden", site.send(subject, 403, "DELETE", "$SHOP/$id", revision = shared.text("revision")).text("code"))
        }
        shared = site.send("analyst", 200, "PATCH", "$SHOP/$id", """{"name":"Payment systems"}""", shared.text("revision"))
        assertEquals(id, shared.text("id"))

        // A curator and an administrator change any shared search. Of two people who change one search, the second is
        // shown what the first saved.
        val seenByBoth = shared.text("revision")
        shared = site.send("curator", 200, "PATCH", "$SHOP/$id", """{"description":"Systems that take payments"}""", seenByBoth)
        assertEquals(listOf("false", "Example Analyst"), listOf(shared.required("own").asBoolean().toString(), shared.text("authorName")))
        val refused = site.send("analyst", 412, "PATCH", "$SHOP/$id", """{"name":"Payments"}""", seenByBoth)
        assertEquals(listOf("search_changed", shared.text("revision"), "Systems that take payments", "true"),
            listOf(refused.text("code"), refused.required("search").text("revision"), refused.required("search").text("description"),
                refused.required("search").required("own").asBoolean().toString()))
        shared = site.send("admin", 200, "PATCH", "$SHOP/$id", """{"definition":$OTHER_DEFINITION}""", shared.text("revision"))
        // A change that names what the search has already changes nothing, and the audit log gets no event for it.
        assertEquals(shared, site.send("admin", 200, "PATCH", "$SHOP/$id", """{"name":"Payment systems","shared":true}""", shared.text("revision")))

        // The author changes a shared search only while the author may still share. An own search needs no role.
        site.role("analyst", "viewer")
        for (change in listOf("""{"name":"Payments"}""", """{"shared":false}"""))
            assertEquals("forbidden", site.send("analyst", 403, "PATCH", "$SHOP/$id", change, shared.text("revision")).text("code"), change)
        assertEquals("forbidden", site.send("analyst", 403, "DELETE", "$SHOP/$id", revision = shared.text("revision")).text("code"))
        val asViewer = site.send("analyst", 201, "POST", SHOP, search("Kept as a viewer"))
        site.send("analyst", 204, "DELETE", "$SHOP/${asViewer.text("id")}", revision = asViewer.text("revision"))
        site.role("analyst", "analyst")

        // When the author stops sharing, the search is the author's own again, and the marks of the others go.
        for (mark in MARKS) site.send("viewer", 204, "PUT", "$SHOP/$id/$mark")
        site.send("analyst", 204, "PUT", "$SHOP/$id/favourite")
        val again = site.send("analyst", 200, "PATCH", "$SHOP/$id", """{"shared":false}""", shared.text("revision"))
        assertEquals(listOf(id, "false", "true", "true"), listOf(again.text("id")) + listOf("shared", "own", "favourite").map { again.required(it).asBoolean().toString() })
        assertEquals(listOf("Retired applications"), site.names("viewer"))
        for (mark in MARKS) site.send("viewer", 404, "PUT", "$SHOP/$id/$mark")
        assertEquals(listOf("analyst"), site.rows("SELECT subject FROM hosted_search_favourites WHERE search_id = '$id'"))
        assertEquals(0, site.count("SELECT count(*) FROM hosted_first_searches WHERE search_id = '$id'"))
        site.send("analyst", 204, "DELETE", "$SHOP/$id", revision = again.text("revision"))

        // A curator stops the sharing of another account's search, and does not see the search afterwards. The search
        // keeps the names of the author's own searches free of doubles.
        val twin = site.send("editor", 201, "POST", SHOP, search("RETIRED applications"))
        assertEquals("search_exists",
            site.send("curator", 409, "PATCH", "$SHOP/${retired.text("id")}", """{"shared":false}""", retired.text("revision")).text("code"))
        site.send("editor", 204, "DELETE", "$SHOP/${twin.text("id")}", revision = twin.text("revision"))
        assertEquals(0, site.answer("curator", 204, "PATCH", "$SHOP/${retired.text("id")}", """{"shared":false}""", retired.text("revision")).body().size)
        assertEquals(0, site.list("curator").size)
        retired = site.list("editor").single()
        assertEquals(listOf("Retired applications", "false"), listOf(retired.text("name"), retired.required("shared").asBoolean().toString()))

        // An administrator removes a shared search of another account, which another editor cannot.
        retired = site.send("editor", 200, "PATCH", "$SHOP/${retired.text("id")}", """{"shared":true}""", retired.text("revision"))
        site.send("git-editor", 403, "DELETE", "$SHOP/${retired.text("id")}", revision = retired.text("revision"))
        site.send("admin", 204, "DELETE", "$SHOP/${retired.text("id")}", revision = retired.text("revision"))
        assertEquals(0, site.list("editor").size)

        // The audit log has what changed for the other members: who did it, to which search, and whose search it was.
        fun events(action: String, where: String = "true") = site.events("action = 'model.search.$action' AND $where")
        assertEquals(listOf(3, 3, 2, 1), listOf("share", "update", "unshare", "remove").map { events(it) })
        assertEquals(9, site.events("model_id = 'shop' AND workspace_id = 'architecture' AND outcome = 'succeeded'"))
        val analysts = "details->>'search' = '$id' AND details->>'author' = '${site.id("analyst")}'"
        val editors = "details->>'search' = '${retired.text("id")}' AND details->>'author' = '${site.id("editor")}'"
        assertEquals(1, events("share", "actor_subject = 'analyst' AND $analysts AND details->>'name' = 'Payment applications'"))
        assertEquals(2, events("share", "actor_subject = 'editor' AND $editors AND details->>'name' = 'Retired applications'"))
        assertEquals(1, events("update", "actor_subject = 'analyst' AND $analysts AND details->>'name' = 'Payment systems' AND details->>'previousName' = 'Payment applications'"))
        assertEquals(1, events("update", "actor_subject = 'curator' AND $analysts AND details->>'previousName' IS NULL"))
        assertEquals(1, events("update", "actor_subject = 'admin' AND $analysts"))
        assertEquals(1, events("unshare", "actor_subject = 'analyst' AND $analysts AND details->>'name' = 'Payment systems'"))
        assertEquals(1, events("unshare", "actor_subject = 'curator' AND $editors AND details->>'name' = 'Retired applications'"))
        assertEquals(1, events("remove", "actor_subject = 'admin' AND $editors AND details->>'name' = 'Retired applications'"))
        site.forgetTrail()
    }

    private fun marks(site: Site) {
        val first = site.send("editor", 201, "POST", SHOP, search("Applications", shared = true))
        val second = site.send("editor", 201, "POST", SHOP, search("Interfaces", shared = true))
        val mine = site.send("viewer", 201, "POST", SHOP, search("My own"))
        fun marked(subject: String, mark: String) = site.list(subject).filter { it.required(mark).asBoolean() }.map { it.text("name") }

        // A favourite is one account's. Setting a mark twice, or clearing a mark that is not set, changes nothing.
        site.send("viewer", 403, "PUT", "$SHOP/${first.text("id")}/favourite", token = false)
        site.send("viewer", 403, "DELETE", "$SHOP/${first.text("id")}/favourite", token = false)
        repeat(2) { assertEquals(0, site.answer("viewer", 204, "PUT", "$SHOP/${first.text("id")}/favourite").body().size) }
        site.send("viewer", 204, "PUT", "$SHOP/${mine.text("id")}/favourite")
        assertEquals(listOf("Applications", "My own"), marked("viewer", "favourite"))
        assertEquals(emptyList<String>(), marked("editor", "favourite"))
        repeat(2) { site.send("viewer", 204, "DELETE", "$SHOP/${first.text("id")}/favourite") }
        assertEquals(listOf("My own"), marked("viewer", "favourite"))

        // One search opens first for an account and a model: choosing another one replaces the choice.
        site.send("viewer", 403, "PUT", "$SHOP/${first.text("id")}/opens-first", token = false)
        site.send("viewer", 204, "PUT", "$SHOP/${first.text("id")}/opens-first")
        assertEquals(listOf("Applications"), marked("viewer", "opensFirst"))
        repeat(2) { site.send("viewer", 204, "PUT", "$SHOP/${second.text("id")}/opens-first") }
        assertEquals(listOf("Interfaces"), marked("viewer", "opensFirst"))
        // Clearing the mark on a search that does not have it leaves the choice as it is.
        site.send("viewer", 204, "DELETE", "$SHOP/${first.text("id")}/opens-first")
        assertEquals(listOf("Interfaces"), marked("viewer", "opensFirst"))
        site.send("editor", 204, "PUT", "$SHOP/${first.text("id")}/opens-first")
        assertEquals(listOf("Applications") to listOf("Interfaces"), marked("editor", "opensFirst") to marked("viewer", "opensFirst"))
        site.send("editor", 204, "DELETE", "$SHOP/${first.text("id")}/opens-first")
        assertEquals(emptyList<String>() to listOf("Interfaces"), marked("editor", "opensFirst") to marked("viewer", "opensFirst"))

        // A mark changes nothing for the other accounts: the search keeps its revision.
        assertEquals(listOf(first, second).map { it.text("revision") }, site.list("editor").map { it.text("revision") })
        for (unknown in listOf("$SHOP/$ABSENT", "$SHOP/not-a-search", "$LEGACY/${first.text("id")}")) for (mark in MARKS)
            for (method in listOf("PUT", "DELETE")) site.send("viewer", 404, method, "$unknown/$mark")

        // The marks go with the search.
        assertEquals(listOf(1, 1), MARK_TABLES.map { site.count("SELECT count(*) FROM $it") })
        site.send("editor", 204, "DELETE", "$SHOP/${second.text("id")}", revision = second.text("revision"))
        site.send("viewer", 204, "DELETE", "$SHOP/${mine.text("id")}", revision = mine.text("revision"))
        assertEquals(listOf(0, 0), MARK_TABLES.map { site.count("SELECT count(*) FROM $it") })
        site.send("editor", 204, "DELETE", "$SHOP/${first.text("id")}", revision = first.text("revision"))
        // Nothing of an account's marks is in the audit log.
        assertEquals(listOf(2, 2), listOf("share", "remove").map { site.events("action = 'model.search.$it'") })
        assertEquals(4, site.events())
        site.forgetTrail()
    }

    private fun limits(site: Site, postgres: PostgreSQLContainer) {
        // The longest name and description, the largest definition and the deepest one that a search can have. A letter
        // outside the basic plane is one character, though Kotlin counts two.
        val name = "𝒜".repeat(120)
        val description = "d".repeat(500)
        fun sized(bytes: Int) = """{"kind":"inventory","text":""}""".let { it.replace("\"\"", "\"${"n".repeat(bytes - it.length)}\"") }
        fun nested(levels: Int) = """{"kind":"inventory","group":${"[".repeat(levels - 1)}${"]".repeat(levels - 1)}}"""
        assertEquals(16 * 1024, sized(16 * 1024).length)
        val largest = site.send("viewer", 201, "POST", LEGACY, search(name, description = description, definition = sized(16 * 1024)))
        assertEquals(listOf(name, description), listOf(largest.text("name"), largest.text("description")))
        assertEquals(16 * 1024 - 30, largest.required("definition").text("text").length)
        val deepest = site.send("viewer", 201, "POST", LEGACY, search("Deepest", definition = nested(8)))
        for (kept in listOf(largest, deepest)) site.send("viewer", 204, "DELETE", "$LEGACY/${kept.text("id")}", revision = kept.text("revision"))
        for ((reason, refused) in listOf("name" to search(name + "𝒜"), "description" to search("Long", description = description + "d"),
                "size" to search("Large", definition = sized(16 * 1024 + 1)), "depth" to search("Deep", definition = nested(9))))
            assertEquals("invalid_request", site.send("viewer", 400, "POST", LEGACY, refused).text("code"), reason)

        // An account keeps a bounded number of searches of its own for a model. Another account's are not counted.
        site.fill("viewer", shared = false, count = 200)
        assertEquals(200, site.list("viewer", LEGACY).size)
        assertEquals("search_limit", site.send("viewer", 409, "POST", LEGACY, search("One more")).text("code"))
        val analysts = site.send("analyst", 201, "POST", LEGACY, search("One more", shared = true))

        // A search that is no longer shared is one of its author's own, so it needs room among them.
        site.fill("analyst", shared = false, count = 200)
        for (subject in listOf("analyst", "curator")) assertEquals("search_limit",
            site.send(subject, 409, "PATCH", "$LEGACY/${analysts.text("id")}", """{"shared":false}""", analysts.text("revision")).text("code"), subject)

        // A model keeps a bounded number of shared searches. Four members ask for the last place at the same moment, and
        // one of them gets it.
        site.fill("editor", shared = true, count = 198)
        val racers = listOf("editor", "git-editor", "curator", "admin")
        var answers = together(site, postgres, racers.map { subject -> { site.response(subject, "POST", LEGACY, search("Last place for $subject", shared = true)) } })
        assertEquals(listOf(201, 409, 409, 409), answers.map { it.statusCode() }.sorted())
        assertEquals(setOf("search_limit"), answers.filter { it.statusCode() == 409 }.map { json.readTree(it.body()).text("code") }.toSet())
        assertEquals(200, site.count("SELECT count(*) FROM hosted_searches WHERE model_id = 'legacy' AND shared"))
        val waiting = site.send("editor", 201, "POST", LEGACY, search("Waiting for a place"))
        assertEquals("search_limit",
            site.send("editor", 409, "PATCH", "$LEGACY/${waiting.text("id")}", """{"shared":true}""", waiting.text("revision")).text("code"))

        // A name is taken once, also when several members ask for it at the same moment.
        answers = together(site, postgres, racers.map { subject -> { site.response(subject, "POST", SHOP, search("Asked for together", shared = true)) } })
        assertEquals(listOf(201, 409, 409, 409), answers.map { it.statusCode() }.sorted())
        assertEquals(setOf("search_exists"), answers.filter { it.statusCode() == 409 }.map { json.readTree(it.body()).text("code") }.toSet())
        val taken = site.list("viewer").single()
        site.send("admin", 204, "DELETE", "$SHOP/${taken.text("id")}", revision = taken.text("revision"))
        site.forgetTrail()
    }

    /** The order in which a change to a search locks what other requests lock as well, and what it waits for. */
    private fun locks(site: Site, postgres: PostgreSQLContainer) {
        var kept = site.send("analyst", 201, "POST", SHOP, search("Changed while others work", shared = true))
        val path = "$SHOP/${kept.text("id")}"
        db(postgres).use { holder ->
            Executors.newVirtualThreadPerTaskExecutor().use { requests ->
                holder.autoCommit = false
                fun hold(table: String, where: String, nowait: Boolean = false) = holder.createStatement().use {
                    it.executeQuery("SELECT 1 FROM $table WHERE tenant_id = 'test' AND $where FOR UPDATE${if (nowait) " NOWAIT" else ""}").close()
                }

                // A change to the model holds the model's row for as long as the change takes. The changes to a search
                // that is there do not wait for it.
                hold("hosted_model_bindings", "model_id = 'shop'")
                kept = site.send("analyst", 200, "PATCH", path, """{"name":"Changed during a publication"}""", kept.text("revision"))
                for (method in listOf("PUT", "DELETE")) site.send("viewer", 204, method, "$path/favourite")

                // A new search refers to the model, so it waits. It holds nothing of the workspace meanwhile. Otherwise
                // a request that holds the model and asks for the workspace next, as the removal of a model does, would
                // wait for the new search, and the new search for that request.
                val adding = requests.submit<HttpResponse<ByteArray>> { site.response("viewer", "POST", SHOP, search("Added after the publication")) }
                site.awaitWaiting(1)
                hold("workspaces", "id = 'architecture'", nowait = true)
                assertFalse(adding.isDone)
                holder.commit()
                assertEquals(201, adding.get().statusCode())
                val added = json.readTree(adding.get().body())
                site.send("viewer", 204, "DELETE", "$SHOP/${added.text("id")}", revision = added.text("revision"))

                // A change to the members holds the workspace. A change to a search waits for it, and is then made with
                // the role that the account has afterwards.
                hold("workspaces", "id = 'architecture'")
                val changing = requests.submit<HttpResponse<ByteArray>> {
                    site.response("analyst", "PATCH", path, """{"name":"Changed by a former analyst"}""", kept.text("revision"))
                }
                site.awaitWaiting(1)
                mutate(holder, "UPDATE workspace_memberships SET role = 'viewer' WHERE workspace_id = 'architecture' AND subject = ?", "analyst")
                holder.commit()
                assertEquals(403, changing.get().statusCode())
                assertEquals("Changed during a publication", site.list("viewer").single().text("name"))
            }
        }
        site.role("analyst", "analyst")
        site.send("analyst", 204, "DELETE", path, revision = kept.text("revision"))
        site.forgetTrail()
    }

    private fun removedMember(site: Site) {
        // The colleague is an analyst of the one workspace and a viewer of the other.
        val shared = site.send("colleague", 201, "POST", SHOP, search("Shared by a colleague", shared = true))
        site.send("colleague", 201, "POST", SHOP, search("A colleague's own"))
        site.send("colleague", 201, "POST", LEGACY, search("A colleague's own for another model"))
        val elsewhere = site.send("colleague", 201, "POST", SECRET, search("A colleague's own in another workspace"))
        val editors = site.send("editor", 201, "POST", SHOP, search("Shared by the editor", shared = true))
        site.send("viewer", 201, "POST", SHOP, search("A viewer's own"))
        for (mark in MARKS) {
            site.send("colleague", 204, "PUT", "$SHOP/${editors.text("id")}/$mark")
            site.send("colleague", 204, "PUT", "$SHOP/${shared.text("id")}/$mark")
            site.send("colleague", 204, "PUT", "$SECRET/${elsewhere.text("id")}/$mark")
            site.send("viewer", 204, "PUT", "$SHOP/${shared.text("id")}/$mark")
        }

        val members = "/api/v1/tenants/test/workspaces/architecture/members"
        site.send("admin", 200, "DELETE", "$members/${site.id("colleague")}", revision = site.send("admin", 200, "GET", members).text("revision"))

        // The member's own searches for the workspace's models are deleted, and so are the member's marks. What the
        // member keeps for another workspace stays.
        site.send("colleague", 404, "GET", SHOP)
        assertEquals(listOf("secret"), site.rows("SELECT model_id FROM hosted_searches WHERE author_subject = 'colleague' AND NOT shared"))
        for (table in MARK_TABLES) assertEquals(listOf("secret"), site.rows("SELECT model_id FROM $table WHERE subject = 'colleague'"), table)
        val stays = site.list("colleague", SECRET).single()
        assertEquals(listOf(true, true), listOf("favourite", "opensFirst").map { stays.required(it).asBoolean() })

        // The search that the member shared stays, with the member's name, and the other members keep their marks on it.
        assertEquals(listOf("A viewer's own", "Shared by a colleague", "Shared by the editor"), site.names("viewer"))
        val left = site.list("viewer").single { it.text("id") == shared.text("id") }
        assertEquals(listOf("Example Colleague", site.id("colleague"), shared.text("revision")), listOf("authorName", "authorId", "revision").map { left.text(it) })
        assertEquals(listOf(false, true, true), listOf("own", "favourite", "opensFirst").map { left.required(it).asBoolean() })
        // It cannot go back to an author who would not read it, so a curator removes it.
        val refused = site.send("curator", 409, "PATCH", "$SHOP/${shared.text("id")}", """{"shared":false}""", left.text("revision"))
        assertEquals(listOf("author_not_member",
            "The author of this search is no longer a member of the workspace, so the search cannot go back to its author. Remove it instead."),
            listOf("code", "message").map { refused.text(it) })
        assertEquals(listOf("Shared by a colleague"), site.rows("SELECT name FROM hosted_searches WHERE author_subject = 'colleague' AND model_id = 'shop'"))
        assertTrue(site.list("curator").single { it.text("id") == shared.text("id") }.required("shared").asBoolean())
        site.send("curator", 204, "DELETE", "$SHOP/${shared.text("id")}", revision = left.text("revision"))
        assertEquals(1, site.events("action = 'model.search.remove' AND actor_subject = 'curator' AND details->>'author' = '${site.id("colleague")}'"))
    }

    private fun removedModel(site: Site) {
        val kept = "SELECT count(*) FROM hosted_searches WHERE model_id = 'legacy'"
        site.send("viewer", 204, "PUT", "$LEGACY/${site.list("viewer", LEGACY).first().text("id")}/favourite")
        val before = site.count(kept)
        assertTrue(before > 600, "$before")

        // A removed model answers nobody and keeps its searches, for the operator who brings it back.
        site.send("admin", 204, "DELETE", "/api/v1/tenants/test/workspaces/architecture/models/legacy")
        site.send("viewer", 404, "GET", LEGACY)
        assertEquals(before, site.count(kept))

        // The searches and their marks are deleted with the model's row.
        site.db.createStatement().use { it.executeUpdate("DELETE FROM hosted_model_bindings WHERE model_id = 'legacy'") }
        assertEquals(0, site.count(kept))
        assertEquals(0, site.count("SELECT count(*) FROM hosted_search_favourites WHERE model_id = 'legacy'"))
    }

    /** Sends [requests] so that they reach the database's locks together, and returns their answers. */
    private fun together(site: Site, postgres: PostgreSQLContainer, requests: List<() -> HttpResponse<ByteArray>>): List<HttpResponse<ByteArray>> =
        db(postgres).use { holder ->
            // The common pool has fewer threads than there are requests on a computer with few processors.
            Executors.newVirtualThreadPerTaskExecutor().use { executor ->
                holder.autoCommit = false
                holder.createStatement().use { it.executeQuery("SELECT id FROM workspaces WHERE id = 'architecture' FOR UPDATE").close() }
                val sent = requests.map { request -> executor.submit<HttpResponse<ByteArray>> { request() } }
                site.awaitWaiting(requests.size)
                holder.commit()
                sent.map { it.get() }
            }
        }

    /** A request that changes something, with the headers that it needs beside the session's. */
    private class Change(val method: String, val path: String, val body: String?, val headers: Map<String, String> = emptyMap())

    /** The running installation, as its members and its database see it. */
    private class Site(val db: Connection, private val issuer: String, private val accounts: Map<String, HostedTestBrowser>,
                       private val csrf: Map<String, HostedCsrf>) : AutoCloseable {
        fun id(subject: String) = HostedPrincipal(issuer, subject).editingActorId()

        /** Sends a request as [subject] and returns its answer, which has to have [status]. */
        fun answer(subject: String, status: Int, method: String, path: String, body: String? = null, revision: String? = null,
                   token: Boolean = true): HttpResponse<ByteArray> =
            accounts.getValue(subject).expectResponse(status, path, method, body, csrf.getValue(subject).takeIf { token }, ifMatch(revision))

        fun send(subject: String, status: Int, method: String, path: String, body: String? = null, revision: String? = null,
                 token: Boolean = true): JsonNode =
            answer(subject, status, method, path, body, revision, token).body().let { if (it.isEmpty()) json.nullNode() else json.readTree(it) }

        /** Sends a request as [subject] and returns its answer, whatever its status. */
        fun response(subject: String, method: String, path: String, body: String?, revision: String? = null): HttpResponse<ByteArray> =
            accounts.getValue(subject).response(path, method, body, csrf.getValue(subject), ifMatch(revision))

        fun list(subject: String, path: String = SHOP): List<JsonNode> = send(subject, 200, "GET", path).required("searches").toList()

        fun names(subject: String): List<String> = list(subject).map { it.text("name") }

        fun role(subject: String, role: String) =
            mutate(db, "UPDATE workspace_memberships SET role = ? WHERE workspace_id = 'architecture' AND subject = ?", role, subject)

        /** Gives [subject] [count] searches for the second model, as an account that reached the limit has them. */
        fun fill(subject: String, shared: Boolean, count: Int) = db.prepareStatement("""
            INSERT INTO hosted_searches (tenant_id, model_id, id, name, definition, shared, author_issuer, author_subject)
            SELECT 'test', 'legacy', gen_random_uuid(), ? || n, '{"kind":"inventory"}'::jsonb, ?, ?, ?
              FROM generate_series(1, ?) AS n
        """.trimIndent()).use {
            it.setString(1, "Filled for $subject, ${if (shared) "shared" else "own"} ")
            it.setBoolean(2, shared)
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

        /** The events of searches in the audit log since the part of the test before this one. */
        fun events(where: String = "true") = count("SELECT count(*) FROM audit_events WHERE action LIKE 'model.search.%' AND id > $trail AND $where")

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
                val accounts = (ROLES.keys - "scoped-editor").associateWith { browser(app) }
                return Site(db, issuer.issuerUri, accounts, accounts.mapValues { (subject, browser) -> browser.login(issuer, subject) })
            }

            fun ifMatch(revision: String?) = revision?.let { mapOf("If-Match" to "\"$it\"") }.orEmpty()
        }
    }

    private fun seed(db: Connection, issuer: String) {
        db.autoCommit = false
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", "test", "Test tenant")
        val workspace = "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)"
        mutate(db, workspace, "test", "architecture", "Architecture")
        mutate(db, workspace, "test", "restricted", "Restricted")
        val membership = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
        for ((subject, role) in ROLES) {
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
        val grant = """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (?, ?, ?, ?, ?::text[], ?::text[])"""
        for ((subject, role) in ROLES - "scoped-editor")
            mutate(db, grant, "test", "shop", issuer, subject, ALL_GRAPHS, if (role == "viewer" || role == "analyst") "{}" else ALL_GRAPHS)
        mutate(db, grant, "test", "shop", issuer, "scoped-editor", "{model}", "{model}")
        db.commit()
    }

    private companion object {
        const val SHOP = "/api/v1/tenants/test/models/shop/searches"
        const val LEGACY = "/api/v1/tenants/test/models/legacy/searches"
        const val SECRET = "/api/v1/tenants/test/models/secret/searches"
        const val ABSENT = "00000000-0000-4000-8000-000000000000"
        const val ALL_GRAPHS = "{model,semantic,views,provenance}"
        const val DEFINITION = """{"kind":"inventory","version":1,"text":"payment","types":["https://example.org/types#Application"],"conditions":[{"field":"https://example.org/fields#lifecycle","is":"production"}],"sort":{"by":"name","descending":false}}"""
        const val OTHER_DEFINITION = """{"kind":"inventory","version":1,"text":"","types":[],"conditions":[]}"""
        val STALE = "0".repeat(64)
        val MARKS = listOf("favourite", "opens-first")
        val MARK_TABLES = listOf("hosted_search_favourites", "hosted_first_searches")

        /** The members of the workspace that the searches' models belong to, and their roles. */
        val ROLES = mapOf("viewer" to "viewer", "analyst" to "analyst", "editor" to "editor", "git-editor" to "editor",
            "scoped-editor" to "editor", "curator" to "curator", "admin" to "administrator", "colleague" to "analyst")
        val json: JsonMapper = JsonMapper.builder().build()

        fun search(name: String, shared: Boolean = false, description: String? = null, definition: String = DEFINITION) =
            "{\"name\":\"$name\"" + (description?.let { ",\"description\":\"$it\"" } ?: "") + ",\"definition\":$definition" +
                (if (shared) ",\"shared\":true" else "") + "}"

        fun JsonNode.text(field: String): String = required(field).asString()
    }
}
