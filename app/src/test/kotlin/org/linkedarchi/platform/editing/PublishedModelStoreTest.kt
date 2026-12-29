package org.linkedarchi.platform.editing

import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir

// Starts the git program, which the pinned build image does not have: make verify-api-contracts sets the variable.
@DisabledIfEnvironmentVariable(named = "LINKED_ARCHI_TEST_WITHOUT_GIT", matches = "1")
class PublishedModelStoreTest {
    @Test
    fun `version manifests keep explicit asset pins and support legacy records`(@TempDir root: Path) {
        val key = ModelKey("tenant", "model")
        val namespace = "https://example.test/architecture/"
        val defaultAssets = AssetBundle("definition-assets", "0".repeat(64))
        val versionAssets = AssetBundle("version-assets", "1".repeat(64))
        val definition = ModelDefinition("${namespace}model", defaultAssets, graphRoles.associateWith { "${namespace}graph/$it" })
        val trig = "<${definition.graphs.getValue("model")}> { <${definition.modelIri}> <urn:kind> <urn:Model> . }\n"
        val seed = Version("legacy-version", emptyList(), trig)
        val next = Version("pinned-version", listOf(seed.id), trig, assetBundle = versionAssets)
        val main = Branch("main-branch", "main", seed.id)
        GitEditingStore(root).use { store ->
            assertTrue(store.provision(key, definition, main, seed))
            assertTrue(store.publish(key, main.id, seed.id, next))
            assertNull(store.version(key, seed.id)?.assetBundle)
            assertEquals(versionAssets, store.version(key, next.id)?.assetBundle)
        }

        PublishedModelStore.git(root).use { store ->
            assertEquals(defaultAssets.json(), store.version(key.tenantId, key.modelId, seed.id)?.manifest?.get("assetBundle"))
            val version = checkNotNull(store.version(key.tenantId, key.modelId, next.id))
            assertEquals(versionAssets.json(), version.manifest["assetBundle"])
            assertEquals(definition.graphs.map { (role, graph) -> mapOf("role" to role, "iri" to graph) }, version.manifest["graphs"])
            assertEquals(versionAssets.json(), store.storageManifest(key.tenantId, key.modelId, next.id)?.get("assetBundle"))
            assertNull(store.version(key.tenantId, key.modelId, "bad/version"))
            assertNull(store.storageManifest(key.tenantId, key.modelId, "bad/version"))
        }
    }

    @Test
    fun `a version records the bundled set that validated it, and a publication says when it is another one`(@TempDir root: Path) {
        val key = ModelKey("tenant", "model")
        val namespace = "https://example.test/architecture/"
        val earlier = AssetBundle(BUNDLED_ASSETS_ID, "1".repeat(64))
        val installed = "2".repeat(64)
        val set = AssetBundle("a".repeat(64), "3".repeat(64))
        val definition = ModelDefinition("${namespace}model", earlier, graphRoles.associateWith { "${namespace}graph/$it" })
        val trig = "<${definition.graphs.getValue("model")}> { <${definition.modelIri}> <urn:kind> <urn:Model> . }\n"
        val seed = Version("seed", emptyList(), trig, assetBundle = earlier)
        val main = Branch("main-branch", "main", seed.id)
        // In turn: validated before the kernel changed, a review stored before reviews recorded the bundled set,
        // validated after the change, an adoption, and a change to the model that is on the set.
        val steps = listOf(
            Triple(Review("r1", main.id, seed.id, seed.id, null, "ready", "author", "workspace", trig, bundledAssetsSha256 = earlier.sha256),
                earlier to null, null to null),
            Triple(Review("r2", main.id, "version-r1", "version-r1", null, "ready", "author", "workspace", trig),
                earlier to null, null to null),
            Triple(Review("r3", main.id, "version-r2", "version-r2", null, "ready", "author", "workspace", trig, bundledAssetsSha256 = installed),
                AssetBundle(BUNDLED_ASSETS_ID, installed) to null, installed to earlier.sha256),
            Triple(Review("r4", main.id, "version-r3", "version-r3", null, "ready", "author", "workspace", trig, assetBundle = set,
                bundledAssetsSha256 = installed), set to installed, installed to null),
            Triple(Review("r5", main.id, "version-r4", "version-r4", null, "ready", "author", "workspace", trig, bundledAssetsSha256 = "4".repeat(64)),
                set to "4".repeat(64), "4".repeat(64) to installed),
        )
        val reviewer = Editor("reviewer", key.tenantId, setOf("publish"), graphRoles.toSet(), graphRoles.toSet())
        GitEditingStore(root).use { store ->
            assertTrue(store.provision(key, definition, main, seed))
            val service = EditingService(store, EditingRdf(null))
            for ((review, pinned, audited) in steps) {
                store.saveReview(key, review)
                assertEquals(review, store.review(key, review.id))
                val operation = UUID.randomUUID()
                val publication = service.publishVersion(key, reviewer, review.id, review.targetVersion, sha256(trig), operation)
                val version = checkNotNull(store.version(key, "version-${review.id}"))
                assertEquals(pinned, version.pinnedAssets(definition) to version.bundledAssetsSha256, review.id)
                assertEquals(pinned.first.json(), publication.manifest["assetBundle"], review.id)
                assertEquals(pinned.second, publication.manifest["bundledAssetsSha256"], review.id)
                assertEquals(audited, publication.bundledAssets to publication.previousBundledAssets, review.id)
                assertEquals(buildMap {
                    review.assetBundle?.let { put("assetBundle", it.id) }
                    audited.first?.let { put("bundledAssetsSha256", it) }
                    audited.second?.let { put("previousBundledAssetsSha256", it) }
                }, publication.assetDetails, review.id)
                // A publication found again after an interruption says the same as the live one.
                PublishedModelStore.git(root).use { published ->
                    val receipt = checkNotNull(published.publicationReceipt(key.tenantId, key.modelId, review.id, operation, reviewer.id))
                    assertEquals(publication.assetDetails, receipt.assetDetails, review.id)
                    assertEquals(pinned.second, published.storageManifest(key.tenantId, key.modelId, version.id)?.get("bundledAssetsSha256"))
                }
            }
        }
    }

    @Test
    fun `adding a model again finds the same one, and never replaces another`(@TempDir root: Path) {
        val namespace = "https://example.test/architecture/"
        fun checked(kind: String, blocked: Boolean = false) = CheckedModel(
            ModelDefinition("${namespace}model", AssetBundle(BUNDLED_ASSETS_ID, "0".repeat(64)), graphRoles.associateWith { "${namespace}graph/$it" }),
            "<${namespace}graph/model> { <${namespace}model> <urn:kind> <$kind> . }\n", "0".repeat(64), listOf(ModelName("Shop", "en")),
            blocked, emptyList())
        val shop = checked("urn:Model")
        val reviewer = Editor("reviewer", "tenant", setOf("publish"), graphRoles.toSet(), graphRoles.toSet())
        PublishedModelStore.git(root).use { store ->
            assertFalse(store.holds("tenant", "shop", shop))
            assertEquals(AddedModel.STORED, store.add("tenant", "shop", shop))
            assertEquals(listOf(mapOf("value" to "Shop", "language" to "en")), store.names("tenant", "shop", shop.modelIri))
            val branches = store.branches("tenant", "shop")
            assertEquals(AddedModel.SAME, store.add("tenant", "shop", shop))
            assertEquals(AddedModel.ANOTHER, store.add("tenant", "shop", checked("urn:Other")))
            assertEquals(branches, store.branches("tenant", "shop"))
            assertEquals(AddedModel.STORED, store.add("other", "shop", checked("urn:Other")))
            assertThrows(IllegalArgumentException::class.java) { store.add("tenant", "broken", checked("urn:Model", blocked = true)) }
            // Once somebody has published a change, the model is no longer the one that was added.
            GitEditingStore(root).use { editing ->
                val key = ModelKey("tenant", "shop")
                val main = editing.branches(key).single()
                val review = Review("review", main.id, main.headVersion, main.headVersion, null, "ready", "author", "workspace", shop.rdf)
                editing.saveReview(key, review)
                EditingService(editing, EditingRdf(null)).publishVersion(key, reviewer, review.id, main.headVersion, sha256(shop.rdf))
            }
            assertFalse(store.holds("tenant", "shop", shop))
            assertEquals(AddedModel.ANOTHER, store.add("tenant", "shop", shop))
        }
    }

    @Test
    fun `the names of a model are those that the head of main records`(@TempDir root: Path) {
        val key = ModelKey("tenant", "model")
        val namespace = "https://example.test/architecture/"
        val definition = ModelDefinition("${namespace}model", AssetBundle(BUNDLED_ASSETS_ID, "0".repeat(64)),
            graphRoles.associateWith { "${namespace}graph/$it" })
        val trig = "<${definition.graphs.getValue("model")}> { <${definition.modelIri}> <urn:kind> <urn:Model> . }\n"
        val shop = listOf(ModelName("Shop", "en"), ModelName("Boutique", "fr"))
        val renamed = listOf(ModelName("Shop and café", "en"))
        val reviewer = Editor("reviewer", key.tenantId, setOf("publish"), graphRoles.toSet(), graphRoles.toSet())
        GitEditingStore(root).use { store ->
            val main = provisionModelSeed(store, key, definition, trig, names = shop)
            val service = EditingService(store, EditingRdf(null))
            fun publish(id: String, branch: String, names: List<ModelName>?) {
                val target = store.branches(key).single { it.id == branch }.headVersion
                val review = Review(id, branch, target, target, null, "ready", "author", "workspace", trig, names = names)
                store.saveReview(key, review)
                assertEquals(names, store.review(key, id)?.names, id)
                service.publishVersion(key, reviewer, id, target, sha256(trig))
                assertEquals(names, store.version(key, "version-$id")?.names, id)
            }
            PublishedModelStore.git(root).use { published ->
                fun names() = published.names(key.tenantId, key.modelId, definition.modelIri)
                assertEquals(listOf(mapOf("value" to "Shop", "language" to "en"), mapOf("value" to "Boutique", "language" to "fr")), names())
                // A branch keeps its own name of the model until it is merged.
                assertTrue(store.createBranch(key, Branch("side-branch", "side", main.headVersion)))
                publish("review-side", "side-branch", listOf(ModelName("Shop on the side", "en")))
                assertEquals(shop.map(ModelName::json), names())
                publish("review-1", main.id, renamed)
                assertEquals(renamed.map(ModelName::json), names())
                // The model lost its name: an empty list. The version after it comes from a review stored before names were
                // recorded: none.
                publish("review-2", main.id, emptyList())
                assertEquals(emptyList<Map<String, String>>(), names())
                publish("review-3", main.id, null)
                assertNull(names())
                // No such model, a model of another tenant, and a store that holds another model under this identifier.
                publish("review-4", main.id, shop)
                assertNull(published.names(key.tenantId, "unknown", definition.modelIri))
                assertNull(published.names("other", key.modelId, definition.modelIri))
                assertNull(published.names(key.tenantId, key.modelId, "${namespace}another"))
                assertNull(store.modelNames(key, definition.modelIri, "unknown"))
                assertEquals(listOf(ModelName("Shop on the side", "en")), store.modelNames(key, definition.modelIri, "side"))
            }
        }
    }

    @Test
    fun `publication receipts follow the branch history and identify only the winning attempt`(@TempDir root: Path) {
        val key = ModelKey("tenant", "model")
        val namespace = "https://example.test/architecture/"
        val assets = AssetBundle("definition-assets", "0".repeat(64))
        val definition = ModelDefinition("${namespace}model", assets, graphRoles.associateWith { "${namespace}graph/$it" })
        val trig = "<${definition.graphs.getValue("model")}> { <${definition.modelIri}> <urn:kind> <urn:Model> . }\n"
        val seed = Version("seed", emptyList(), trig)
        val main = Branch("main-branch", "main", seed.id)
        val review = Review("review-test", main.id, seed.id, seed.id, null, "ready", "author", "workspace", trig)
        val versionId = "version-${review.id}"
        val interruptedAttempt = UUID.randomUUID()
        val winningAttempt = UUID.randomUUID()
        val interrupted = Version(versionId, listOf(seed.id), trig, reviewerId = "first-reviewer", assetBundle = assets,
            publicationOperationId = interruptedAttempt)
        val winner = interrupted.copy(reviewerId = "second-reviewer", publicationOperationId = winningAttempt)
        val repo = root.resolve(sha256(key.tenantId)).resolve("${sha256(key.modelId)}.git")
        val branchRef = "refs/linked-archi/branches/${sha256(main.id)}"
        val versionRef = "refs/linked-archi/versions/${sha256(versionId)}"
        GitEditingStore(root).use { store ->
            assertTrue(store.provision(key, definition, main, seed))
            store.saveReview(key, review)
            // Simulate a review created before the compact summary and submission date were recorded.
            val legacy = review.copy(createdAt = null)
            val legacyBlob = writeGitBlob(repo, EditingRecords.encodeReview(legacy))
            updateGitRefs(repo, listOf("update refs/linked-archi/reviews/${sha256(review.id)} $legacyBlob",
                "delete refs/linked-archi/review-summaries/${sha256(main.id)}/${sha256(review.id)}")).checked()
            assertEquals(listOf(legacy.summary()), store.reviewSummaries(key, main.id))
            val seedCommit = checkNotNull(readGitRef(repo, branchRef))
            val rdfBlob = writeGitBlob(repo, trig)
            val metadataBlob = writeGitBlob(repo, EditingRecords.encodeVersion(interrupted))
            val tree = runGit(repo, listOf("mktree"),
                "100644 blob $rdfBlob\tmodel.trig\n100644 blob $metadataBlob\tversion.json\n".toByteArray()).checked()
            val prepared = runGit(repo, listOf("commit-tree", tree, "-p", seedCommit, "-m", "version $versionId")).checked()
            updateGitRefs(repo, listOf("create $versionRef $prepared")).checked()

            PublishedModelStore.git(root).use { published ->
                assertEquals("ready", store.reviewSummaries(key, main.id).single().state)
                assertNull(published.publicationReceipt(key.tenantId, key.modelId, review.id, interruptedAttempt, "first-reviewer"))
                assertTrue(store.publish(key, main.id, seed.id, winner))
                assertEquals(winner, store.version(key, versionId))
                assertTrue(store.publish(key, main.id, versionId, Version("later-version", listOf(versionId), trig)))
                val publishedCommit = checkNotNull(readGitRef(repo, versionRef))
                updateGitRefs(repo, listOf("update $versionRef $prepared $publishedCommit")).checked()

                assertEquals("published", store.reviewSummaries(key, main.id).single().state)
                assertEquals(PublishedModelReceipt(main.id, versionId),
                    published.publicationReceipt(key.tenantId, key.modelId, review.id, winningAttempt, "second-reviewer"))
                assertNull(published.publicationReceipt(key.tenantId, key.modelId, review.id, winningAttempt, "first-reviewer"))
                assertNull(published.publicationReceipt(key.tenantId, key.modelId, review.id, interruptedAttempt, "first-reviewer"))
                val publishedVersion = checkNotNull(published.version(key.tenantId, key.modelId, versionId))
                assertFalse("publicationOperationId" in publishedVersion.manifest)
            }
        }
    }
}
