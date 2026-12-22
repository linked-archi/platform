package org.linkedarchi.platform.editing

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir

/**
 * History (PD-24): a branch's versions newest first along their first parents, each with what it changed, as the review
 * it was published from recorded it. The hosted editing qualification checks History in the RDF4J store too.
 */
class VersionHistoryTest {
    @TempDir
    lateinit var root: Path

    // Both tests start the git program, which the pinned build image does not have: make verify-api-contracts sets the
    // variable.
    @Test
    @DisabledIfEnvironmentVariable(named = "LINKED_ARCHI_TEST_WITHOUT_GIT", matches = "1")
    fun `the Git store lists a branch's versions with what each changed`() {
        GitEditingStore(root).use(::history)
    }

    @Test
    @DisabledIfEnvironmentVariable(named = "LINKED_ARCHI_TEST_WITHOUT_GIT", matches = "1")
    fun `an element's list ends with the first version only when the element is in it`() {
        GitEditingStore(root).use { store ->
            // A page reads at most four versions here, instead of 500.
            val service = provision(store, historyRead = 4)
            // A version published before changes were recorded, and then three recorded versions, none of which changes
            // the elements asked for. The first page reads four records and ends with the unrecorded version.
            val legacy = Version("version-review-legacy", listOf(SEED), MODEL, reviewerId = CURATOR)
            assertTrue(store.publish(KEY, MAIN, SEED, legacy))
            var head = legacy.id
            repeat(3) { index ->
                val next = Version("version-review-filler-$index", listOf(head), MODEL, reviewerId = CURATOR, reviewId = "review-filler-$index",
                    changes = listOf(ConceptChange("$NS/filler", "element", "changed", listOf("semantic"), listOf(LABEL))))
                assertTrue(store.publish(KEY, MAIN, head, next))
                head = next.id
            }
            for ((element, listed) in listOf("$NS/payments" to listOf(SEED), "$NS/checkout" to emptyList())) {
                val first = service.versions(KEY, curator, MAIN, element, null, 20)
                assertEquals(emptyList<String>(), ids(first), element)
                assertEquals(legacy.id, first["next"], element)
                assertEquals(true, first["unrecorded"], element)
                // The next page passes no unrecorded version, but the page before did, so it reads the first version:
                // the payments element is in it, and the checkout element, which an unrecorded version may have added, is not.
                val second = service.versions(KEY, curator, MAIN, element, legacy.id, 20)
                assertEquals(false, second["unrecorded"], element)
                assertEquals(listed, ids(second), element)
                assertFalse("next" in second, element)
            }
        }
    }

    /** Publishes the versions of [StoreHistory] in [store] and checks what History lists of them. */
    private fun history(store: EditingStore) {
        val service = provision(store, authorNames = { id -> "Importer".takeIf { id == PROGRAM } })
        val published = StoreHistory(store, service)

        // The records name their review and keep its changes. A version from before they did has neither.
        for (review in published.reviews.filter { it.id != LEGACY }) {
            assertEquals(review.changes, store.review(KEY, review.id)?.changes, review.id)
            val version = checkNotNull(store.version(KEY, "version-${review.id}"))
            assertEquals(review.id to review.changes, version.reviewId to version.changes, review.id)
        }
        checkNotNull(store.version(KEY, "version-$LEGACY")).let { assertEquals(null to null, it.reviewId to it.changes) }

        // A curator reads every version of main along its first parents: a merge is one entry, with what it brought.
        val all = service.versions(KEY, curator, MAIN, null, null, 20)
        val v = published.versions
        assertEquals(listOf(v[7], v[6], v[4], v[3], v[2], v[1], SEED), ids(all))
        assertFalse("next" in all)
        assertEquals(true, all["unrecorded"])
        val entries = entries(all)
        assertEquals(listOf(v[4], v[5]), entries.getValue(v[6])["parents"])
        assertEquals(listOf(0, 1, 0), counts(entries.getValue(v[7])))
        assertEquals(listOf(0, 1, 0), counts(entries.getValue(v[6])))
        assertEquals(listOf(1, 0, 0), counts(entries.getValue(v[4])))
        assertEquals(false, entries.getValue(v[3])["recorded"])
        assertEquals(listOf(1, 1, 0), counts(entries.getValue(v[2])))
        assertEquals(listOf(0, 1, 0), counts(entries.getValue(v[1])))
        // Every version says when it was published, the first one when it was stored; a published one says by whom.
        for ((id, entry) in entries) {
            assertTrue(entry["publishedAt"] is String, id)
            assertEquals(if (id == SEED) null else CURATOR, entry["publishedBy"], id)
        }
        val seed = entries.getValue(SEED)
        assertEquals(setOf("id", "parents", "publishedAt"), seed.keys)
        // The review's author, origin, message and time, with its id for an account that may open it.
        val renamed = entries.getValue(v[1])
        assertEquals(listOf("workspace", AUTHOR, "Rename payments", "review-1"),
            listOf("origin", "authorId", "message", "review").map { renamed[it] })
        assertTrue(renamed["createdAt"] is String)
        assertEquals("merge", entries.getValue(v[6])["origin"])
        assertEquals("Importer", entries.getValue(v[4])["authorName"])
        assertFalse("authorName" in renamed)
        // A version published before versions named their review takes it from its own id.
        assertEquals(LEGACY, entries.getValue(v[3])["review"])

        // Pages follow one another, each from the next of the page before.
        val pages = generateSequence(service.versions(KEY, curator, MAIN, null, null, 2)) { page ->
            (page["next"] as String?)?.let { service.versions(KEY, curator, MAIN, null, it, 2) }
        }.map(::ids).toList()
        assertEquals(listOf(listOf(v[7], v[6]), listOf(v[4], v[3]), listOf(v[2], v[1]), listOf(SEED)), pages)
        assertEquals(listOf(v[5], v[4]), ids(service.versions(KEY, curator, "side-branch", null, null, 2)))

        // An element's list: its own changes and its relationships', newest first, to the version that added it.
        val payments = service.versions(KEY, curator, MAIN, "$NS/payments", null, 20)
        assertEquals(listOf(v[2], v[1], SEED), ids(payments))
        assertEquals(true, payments["unrecorded"])
        assertEquals(listOf(published.serves.json()), entries(payments).getValue(v[2])["changes"])
        assertEquals(listOf(published.renamed.json()), entries(payments).getValue(v[1])["changes"])
        assertEquals(listOf(v[6], v[2], SEED), ids(service.versions(KEY, curator, MAIN, "$NS/web-shop", null, 20)))
        val checkout = service.versions(KEY, curator, MAIN, "$NS/checkout", null, 20)
        assertEquals(listOf(v[4]), ids(checkout))
        assertEquals(false, checkout["unrecorded"])
        assertEquals(listOf(listOf(v[2]), listOf(v[1]), listOf(SEED)), generateSequence(service.versions(KEY, curator, MAIN, "$NS/payments", null, 1)) { page ->
            (page["next"] as String?)?.let { service.versions(KEY, curator, MAIN, "$NS/payments", it, 1) }
        }.map(::ids).toList())

        // A reader of the model and semantic graphs sees no change to a view, nor a version that only changed views,
        // and cannot open a review that is not its own.
        val scoped = service.versions(KEY, reader, MAIN, null, null, 20)
        assertEquals(listOf(v[6], v[4], v[3], v[2], v[1], SEED), ids(scoped))
        assertEquals(listOf(1, 0, 0), counts(entries(scoped).getValue(v[2])))
        assertTrue(entries(scoped).values.none { "review" in it })
        assertEquals("Rename payments", entries(scoped).getValue(v[1])["message"])

        // Requests outside the contract.
        for (limit in listOf(0, 101)) assertStatus(422) { service.versions(KEY, curator, MAIN, null, null, limit) }
        assertStatus(422) { service.versions(KEY, curator, MAIN, "payments", null, 20) }
        assertStatus(404) { service.versions(KEY, curator, MAIN, null, "version-unknown", 20) }
        assertStatus(404) { service.versions(KEY, curator, "unknown-branch", null, null, 20) }
        assertStatus(404) { service.versions(KEY, curator.copy(tenantId = "other"), MAIN, null, null, 20) }
        assertEquals(emptyMap<String, ReviewSummary>(), store.reviewSummariesOf(KEY, setOf("review-unknown")))
    }

    /**
     * The versions published in a store, as [versions] by their number: on main, a rename (1), a relationship and a view
     * (2), a version from before changes were recorded (3), an element a program added (4), and a merge (6) of a change on
     * a side branch (5), then a change to a view (7).
     */
    private class StoreHistory(store: EditingStore, service: EditingService) {
        val renamed = ConceptChange("$NS/payments", "element", "changed", listOf("semantic"), listOf(LABEL))
        val serves = ConceptChange("$NS/serves", "relationship", "added", listOf("semantic"), types = listOf("$NS/Serving"),
            source = "$NS/payments", target = "$NS/web-shop")
        private val view = ConceptChange("$NS/main-view", "view", "changed", listOf("views"))
        private val described = ConceptChange("$NS/web-shop", "element", "changed", listOf("semantic"), listOf(DESCRIPTION))
        val versions = mutableListOf(SEED)
        val reviews = mutableListOf<Review>()

        init {
            fun publish(id: String, branch: String, changes: List<ConceptChange>?, author: String = AUTHOR, source: String? = null,
                        origin: String = "workspace", message: String? = null) {
                val target = store.branches(KEY).single { it.id == branch }.headVersion
                val review = Review(id, branch, target, target, source, "ready", author, origin, MODEL, message = message, changes = changes)
                store.saveReview(KEY, review)
                reviews.add(review)
                service.publishVersion(KEY, curator, id, target, sha256(MODEL))
                versions.add("version-$id")
            }
            publish("review-1", MAIN, listOf(renamed), message = "Rename payments")
            publish("review-2", MAIN, listOf(serves, view))
            // Published before versions recorded their review and changes: no review id, no list.
            val legacy = Review(LEGACY, MAIN, versions[2], versions[2], null, "ready", AUTHOR, "workspace", MODEL)
            store.saveReview(KEY, legacy)
            reviews.add(legacy)
            assertTrue(store.publish(KEY, MAIN, versions[2], Version("version-$LEGACY", listOf(versions[2]), MODEL, reviewerId = CURATOR)))
            versions.add("version-$LEGACY")
            publish("review-4", MAIN, listOf(ConceptChange("$NS/checkout", "element", "added", listOf("semantic"))), author = PROGRAM)
            assertTrue(store.createBranch(KEY, Branch("side-branch", "side", versions[4])))
            publish("review-5", "side-branch", listOf(described))
            publish("review-6", MAIN, listOf(described), source = versions[5], origin = "merge")
            publish("review-7", MAIN, listOf(view))
        }
    }

    private fun provision(store: EditingStore, authorNames: (String) -> String? = { null }, historyRead: Int = 500): EditingService {
        assertTrue(store.provision(KEY, DEFINITION, Branch(MAIN, "main", SEED), Version(SEED, emptyList(), MODEL)))
        return EditingService(store, EditingRdf(null), authorNames = authorNames, historyRead = historyRead)
    }

    private fun assertStatus(status: Int, request: () -> Unit) {
        assertEquals(status, assertThrows(EditingFailure::class.java, request).status)
    }

    private companion object {
        const val NS = "https://example.test/shop"
        const val LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel"
        const val DESCRIPTION = "http://purl.org/dc/terms/description"
        const val SEED = "version-seed"
        const val MAIN = "main-branch"
        const val CURATOR = "curator"
        const val AUTHOR = "author"
        const val PROGRAM = "svc-program"
        const val LEGACY = "review-3"
        val KEY = ModelKey("tenant", "model")
        val DEFINITION = ModelDefinition("$NS/model", AssetBundle(BUNDLED_ASSETS_ID, "0".repeat(64)), graphRoles.associateWith { "$NS/graph/$it" })
        val MODEL = """
            <$NS/graph/model> { <$NS/model> a <https://meta.linked.archi/core#Model> . }
            <$NS/graph/semantic> { <$NS/payments> <$LABEL> "Payments"@en . <$NS/web-shop> <$LABEL> "Web shop"@en . }
        """.trimIndent() + "\n"
        val curator = Editor(CURATOR, KEY.tenantId, setOf("edit", "publish"), graphRoles.toSet(), graphRoles.toSet(), WorkspaceReview(false))
        val reader = Editor("reader", KEY.tenantId, emptySet(), setOf("model", "semantic"), emptySet(), WorkspaceReview(false))

        @Suppress("UNCHECKED_CAST")
        fun entries(page: Map<String, Any>): Map<String, Map<String, Any>> =
            (page.getValue("versions") as List<Map<String, Any>>).associateBy { it.getValue("id") as String }

        fun ids(page: Map<String, Any>): List<String> = entries(page).keys.toList()

        @Suppress("UNCHECKED_CAST")
        fun counts(entry: Map<String, Any>): List<Int> =
            (entry.getValue("counts") as Map<String, Int>).let { counts -> changeStatuses.map(counts::getValue) }
    }
}
