package org.linkedarchi.platform.editing

import java.nio.file.Path
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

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
