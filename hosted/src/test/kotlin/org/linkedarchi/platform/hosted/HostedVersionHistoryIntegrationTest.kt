package org.linkedarchi.platform.hosted

import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.linkedarchi.platform.editing.CanonicalModelCodec
import org.linkedarchi.platform.editing.PublishedModelStore
import org.linkedarchi.platform.hosted.HostedTestRuntime.browser
import org.linkedarchi.platform.hosted.HostedTestRuntime.db
import org.linkedarchi.platform.hosted.HostedTestRuntime.mutate
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode

/**
 * History (PD-24): the versions of a branch, newest first, each with the changes that the model codec recorded when it
 * validated the change. Every account that reads the model reads its History, and sees only the changes in the graphs
 * that it reads (PD-11). A stand-in codec gives the changes, so the suite needs neither the kernel nor la-gram.
 */
class HostedVersionHistoryIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `History lists a branch's versions and an element's changes, as each account may see them`() {
        val codec = PassThroughCodec(Files.createDirectory(temporary.resolve("codec")))
        val gitRoot = Files.createDirectory(temporary.resolve("models"))
        val bundles = Files.createDirectory(temporary.resolve("bundles"))
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer, "--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.codec=${codec.entry}",
                    "--linked-archi.models.bundle-directory=$bundles").use { app ->
                    val (main, first) = PublishedModelStore.git(gitRoot).use { store ->
                        val branch = store.provisionNormalized(TENANT, "shop", MODEL, "trig", CanonicalModelCodec(codec.entry, bundles),
                            "la-gram-bundled")
                        branch.getValue("id") as String to branch.getValue("headVersion") as String
                    }
                    db(postgres).use { register(it, issuer.issuerUri) }
                    val browsers = List(4) { browser(app) }
                    try {
                        val (admin, editor, viewer, analyst) = browsers
                        read(Accounts(admin, admin.login(issuer, "admin"), editor, editor.login(issuer, "editor"),
                            viewer.also { it.login(issuer, "viewer") }, analyst.also { it.login(issuer, "analyst") }),
                            codec, issuer, main, first)
                    } finally {
                        browsers.forEach(HostedTestBrowser::close)
                    }
                }
            }
        }
    }

    /**
     * The members who read the model, signed in. The administrator publishes what the editor proposes. The viewer reads
     * every graph, and the analyst reads the model and semantic graphs only.
     */
    private data class Accounts(val admin: HostedTestBrowser, val adminCsrf: HostedCsrf, val editor: HostedTestBrowser,
                                val editorCsrf: HostedCsrf, val viewer: HostedTestBrowser, val analyst: HostedTestBrowser)

    private fun read(accounts: Accounts, codec: PassThroughCodec, issuer: SyntheticOidcIssuer, main: String, first: String) {
        val (admin, _, editor, _, viewer, analyst) = accounts
        val versions = "$MODEL_PATH/branches/$main/versions"
        val publisher = HostedPrincipal(issuer.issuerUri, "admin").editingActorId()
        val author = HostedPrincipal(issuer.issuerUri, "editor").editingActorId()

        // Every account that reads the model reads its History, which needs no codec.
        for (account in listOf(admin, editor, viewer, analyst))
            assertTrue(account.expect(200, "$MODEL_PATH/editing-access").required("history").asBoolean())
        assertEquals(listOf(first), ids(admin.expect(200, versions)))

        // The editor proposes four changes on main, and the administrator publishes each one. The stand-in codec records
        // the changes the test gives it, and none for the third change.
        val (v1, r1) = publish(accounts, codec, main, first, label("payments", "Payments"), label("payments", "Card payments"),
            "Rename payments", "[$RENAMED]")
        val (v2, r2) = publish(accounts, codec, main, v1, "", line(SEMANTIC, "checkout-payments", "Checkout uses payments") +
            line(VIEWS, "overview", "Overview"), null, "[$SERVES,$VIEW_ADDED]")
        val (v3, r3) = publish(accounts, codec, main, v2, label("checkout", "Checkout"), label("checkout", "Web checkout"), null, null)
        val (v4, r4) = publish(accounts, codec, main, v3, line(VIEWS, "overview", "Overview"), line(VIEWS, "overview", "Shop overview"),
            null, "[$VIEW_CHANGED]")

        // The administrator reads every graph: each version with the number of concepts it added, changed and removed,
        // a version without recorded changes, and the model's first version.
        val all = admin.expect(200, versions)
        assertEquals(listOf(v4 to "0 1 0", v3 to "unrecorded", v2 to "2 0 0", v1 to "0 1 0", first to ""),
            all.required("versions").values().map { it.text("id") to counts(it) })
        assertTrue(all.required("unrecorded").asBoolean())
        assertFalse(all.has("next"))

        // A version names who proposed it, from where and why, and who published it and when.
        val renamed = all.required("versions").values().single { it.text("id") == v1 }
        assertEquals(listOf(listOf(first), author, "workspace", "Rename payments", publisher),
            listOf(renamed.required("parents").values().map { it.asString() }, renamed.text("authorId"), renamed.text("origin"),
                renamed.text("message"), renamed.text("publishedBy")))
        assertFalse(renamed.has("authorName"), "A person is not named")
        val proposed = Instant.parse(renamed.text("createdAt"))
        val published = Instant.parse(renamed.text("publishedAt"))
        // A Git commit keeps its time in whole seconds.
        assertTrue(!published.isBefore(proposed.truncatedTo(ChronoUnit.SECONDS)), "$proposed $published")
        assertTrue(Duration.between(published, Instant.now()) < Duration.ofMinutes(5), "$published")
        val seed = all.required("versions").values().last()
        assertEquals(listOf(emptyList(), listOf("publishedAt")), listOf(seed.required("parents").values().map { it.asString() },
            seed.propertyNames().filterNot { it == "id" || it == "parents" }))

        // The review behind a version is named to an account that may open it: its author, and an account that publishes
        // and reads every graph. The viewer sees who proposed and who published each change, and not the review.
        assertEquals(listOf(r4, r3, r2, r1, null), reviews(admin, versions))
        assertEquals(listOf(r4, r3, r2, r1, null), reviews(editor, versions))
        assertEquals(List(5) { null }, reviews(viewer, versions))
        val viewed = viewer.expect(200, versions).required("versions").values().first()
        assertEquals(listOf(v4, author, publisher, "workspace"),
            listOf(viewed.text("id"), viewed.text("authorId"), viewed.text("publishedBy"), viewed.text("origin")))

        // The analyst does not read the views graph: the change to the view is left out of the second version, and the
        // fourth version, which changed the view only, is not listed.
        assertEquals(listOf(v3 to "unrecorded", v2 to "1 0 0", v1 to "0 1 0", first to ""),
            analyst.expect(200, versions).required("versions").values().map { it.text("id") to counts(it) })
        assertEquals(List(4) { null }, reviews(analyst, versions))

        // An element's History lists its own changes and those of a relationship with an end at it, back to the version
        // that added it or to the model's first version.
        val payments = admin.expect(200, "$versions?element=${encode(NAMESPACE + "payments")}")
        assertEquals(listOf(v2 to listOf(tree(SERVES)), v1 to listOf(tree(RENAMED)), first to null),
            payments.required("versions").values().map { it.text("id") to it.get("changes")?.values()?.toList() })
        assertTrue(payments.required("unrecorded").asBoolean())
        // The analyst reads the graph of each of these changes, so gets the same list without the reviews.
        assertEquals(payments.without("review"), analyst.expect(200, "$versions?element=${encode(NAMESPACE + "payments")}"))
        val overview = "$versions?element=${encode(NAMESPACE + "overview")}"
        assertEquals(listOf(v4 to listOf(tree(VIEW_CHANGED)), v2 to listOf(tree(VIEW_ADDED))),
            admin.expect(200, overview).required("versions").values().map { it.text("id") to it.get("changes")?.values()?.toList() })
        assertEquals(emptyList<String>(), ids(analyst.expect(200, overview)))

        // A page ends with `next` while there are older versions, and the next page starts after it.
        val pages = listOf(null, v3, v1).map { before -> admin.expect(200, "$versions?limit=2" + (before?.let { "&before=$it" } ?: "")) }
        assertEquals(listOf(listOf(v4, v3), listOf(v2, v1), listOf(first)), pages.map(::ids))
        assertEquals(listOf(v3, v1, null), pages.map { it.get("next")?.asString() })
        assertEquals(listOf(true, false, false), pages.map { it.required("unrecorded").asBoolean() })
        val elementPages = listOf(null, v2, v1).map { before ->
            admin.expect(200, "$versions?element=${encode(NAMESPACE + "payments")}&limit=1" + (before?.let { "&before=$it" } ?: ""))
        }
        assertEquals(listOf(listOf(v2), listOf(v1), listOf(first)), elementPages.map(::ids))
        assertEquals(listOf(v2, v1, null), elementPages.map { it.get("next")?.asString() })

        // A request the route cannot answer.
        for (query in listOf("limit=0", "limit=101", "limit=many", "element=payments", "before=-1"))
            assertEquals("invalid_change_set", admin.expect(422, "$versions?$query").text("code"), query)
        assertEquals("not_found", admin.expect(404, "$versions?before=version-$ABSENT").text("code"))
        assertEquals("not_found", admin.expect(404, "$MODEL_PATH/branches/branch-$ABSENT/versions").text("code"))
    }

    /**
     * Proposes a change set on branch [main] as the editor and publishes it as the administrator. The stand-in codec
     * records [changes] for it. Returns the published version's id and the review's id.
     */
    private fun publish(accounts: Accounts, codec: PassThroughCodec, main: String, base: String, removed: String, added: String,
                        message: String?, changes: String?): Pair<String, String> {
        changes?.let(codec::recordNext)
        val body = buildMap<String, Any> {
            put("baseVersion", base)
            put("removed", part(removed))
            put("added", part(added))
            message?.let { put("message", it) }
        }
        val review = accounts.editor.expect(201, "$MODEL_PATH/branches/$main/change-sets", "POST", json.writeValueAsString(body),
            accounts.editorCsrf)
        assertEquals("ready", review.text("state"))
        val version = accounts.admin.expect(201, "$MODEL_PATH/reviews/${review.text("id")}/publish", "POST",
            json.writeValueAsString(mapOf("expectedHeadVersion" to base, "candidateSha256" to review.text("candidateSha256"))),
            accounts.adminCsrf)
        return version.text("id") to review.text("id")
    }

    private fun register(db: Connection, issuer: String) {
        db.autoCommit = false
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", TENANT, "Tenant $TENANT")
        mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", TENANT, "architecture", "Architecture")
        val grant = """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (?, ?, ?, ?, ?::text[], ?::text[])"""
        mutate(db, """INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled,
            require_graph_grants) VALUES (?, ?, ?, ?, 'git', true, true)""", TENANT, "shop", "architecture", NAMESPACE + "model")
        for ((subject, role, read, write) in listOf(listOf("admin", "administrator", ALL_GRAPHS, ALL_GRAPHS),
                listOf("editor", "editor", ALL_GRAPHS, ALL_GRAPHS), listOf("viewer", "viewer", ALL_GRAPHS, "{}"),
                listOf("analyst", "analyst", "{model,semantic}", "{}"))) {
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
            mutate(db, "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)",
                TENANT, "architecture", issuer, subject, role)
            mutate(db, grant, TENANT, "shop", issuer, subject, read, write)
        }
        db.commit()
    }

    private companion object {
        const val TENANT = "test"
        const val MODEL_PATH = "/api/v1/tenants/$TENANT/models/shop"
        const val NAMESPACE = "https://example.org/test/shop/"
        const val SEMANTIC = "${NAMESPACE}graph/semantic"
        const val VIEWS = "${NAMESPACE}graph/views"
        const val LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel"
        const val ABSENT = "00000000-0000-4000-8000-000000000000"
        const val ALL_GRAPHS = "{model,semantic,views,provenance}"
        val json: JsonMapper = JsonMapper.builder().build()

        val MODEL = """
            <${NAMESPACE}graph/model> { <${NAMESPACE}model> a <https://meta.linked.archi/core#Model> . }
            <$SEMANTIC> { <${NAMESPACE}payments> <$LABEL> "Payments"@en . <${NAMESPACE}checkout> <$LABEL> "Checkout"@en . }
        """.trimIndent() + "\n"

        // The changes the stand-in codec records, in the form the codec writes them.
        val RENAMED = """{"subject":"${NAMESPACE}payments","kind":"element","status":"changed","graphs":["semantic"],"properties":["$LABEL"]}"""
        val SERVES = """{"subject":"${NAMESPACE}checkout-payments","kind":"relationship","status":"added","graphs":["semantic"],""" +
            """"types":["https://example.org/notation#Serving"],"source":"${NAMESPACE}checkout","target":"${NAMESPACE}payments"}"""
        val VIEW_ADDED = """{"subject":"${NAMESPACE}overview","kind":"view","status":"added","graphs":["views"]}"""
        val VIEW_CHANGED = """{"subject":"${NAMESPACE}overview","kind":"view","status":"changed","graphs":["views"]}"""

        fun line(graph: String, local: String, text: String) = "<$graph> { <$NAMESPACE$local> <$LABEL> \"$text\"@en . }\n"

        fun label(local: String, text: String) = line(SEMANTIC, local, text)

        fun part(trig: String) = mapOf("trig" to trig,
            "sha256" to HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(trig.toByteArray())))

        fun encode(iri: String): String = URLEncoder.encode(iri, Charsets.UTF_8)

        fun ids(page: JsonNode): List<String> = page.required("versions").values().map { it.text("id") }

        /** The ids of the reviews that a page of History names, with null for a version that names none. */
        fun reviews(account: HostedTestBrowser, path: String): List<String?> =
            account.expect(200, path).required("versions").values().map { it.get("review")?.asString() }

        /**
         * The numbers of concepts that a version added, changed and removed, "unrecorded" for a version whose changes
         * were not recorded, and an empty string for the model's first version.
         */
        fun counts(entry: JsonNode): String = when {
            entry.has("counts") -> listOf("added", "changed", "removed").joinToString(" ") {
                entry.required("counts").required(it).asInt().toString()
            }
            entry.has("recorded") -> "unrecorded".also { assertFalse(entry.required("recorded").asBoolean()) }
            else -> ""
        }

        fun tree(text: String): JsonNode = json.readTree(text)

        /** Returns a copy of a page of History without the field [name] in any of its versions. */
        fun JsonNode.without(name: String): JsonNode = deepCopy().also { copy ->
            copy.required("versions").values().forEach { (it as ObjectNode).remove(name) }
        }

        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())
    }
}
