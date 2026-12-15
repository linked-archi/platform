package org.linkedarchi.platform.editing

import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir

// Starts the git program, which the pinned build image does not have: make verify-api-contracts sets the variable.
@DisabledIfEnvironmentVariable(named = "LINKED_ARCHI_TEST_WITHOUT_GIT", matches = "1")
class GitOutboxTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `concurrent first publications agree on one Git history with an exact nested file`() {
        val key = ModelKey("tenant", "model")
        val outbox = GitOutbox(root, "architecture/diagrams/model.trig")
        val seed = Version("seed", emptyList(), "")
        val left = Version("left", listOf(seed.id), "")
        val right = Version("right", listOf(seed.id), "")
        val candidate = Version("merged", listOf(left.id, right.id),
            "<urn:g> {\r\n <urn:s> <urn:p> \"Papier-mâché\" .\r\n}\r\n")
        val versions = listOf(seed, left, right, candidate).associateBy(Version::id)
        val branch = Branch("branch", "main", candidate.id)
        val start = CountDownLatch(1)
        val receipts = Executors.newFixedThreadPool(2).use { workers ->
            val attempts = List(2) {
                workers.submit<GitPublication> {
                    start.await()
                    outbox.publish(key, branch, versions::getValue, ::manifest)
                }
            }
            start.countDown()
            attempts.map { it.get(30, TimeUnit.SECONDS) }
        }

        val receipt = receipts.first()
        val repo = root.resolve(receipt.gitRepository)
        assertEquals(receipt, receipts.last())
        assertEquals(candidate.trig, runGit(repo, listOf("cat-file", "blob", "${receipt.gitCommit}:architecture/diagrams/model.trig")).text())
        val reopened = GitOutbox(root, "architecture/diagrams/model.trig")
        val parentIds = candidate.parents.map { reopened.publishedCommit(key, it) }
        val history = runGit(repo, listOf("rev-list", "--parents", "-n1", receipt.gitCommit)).checked().split(' ')
        assertEquals(listOf(receipt.gitCommit) + parentIds, history)
        assertEquals(receipt, reopened.publish(key, branch, versions::getValue, ::manifest))

        val divergent = Version("divergent", listOf(seed.id), "")
        val failure = assertThrows(EditingFailure::class.java) {
            reopened.publish(key, branch.copy(headVersion = divergent.id), (versions + (divergent.id to divergent))::getValue, ::manifest)
        }
        assertEquals("git_reference_changed", failure.code)
        assertEquals(receipt.gitCommit, readGitRef(repo, receipt.gitRef))
        assertNull(reopened.publishedCommit(key, divergent.id))
    }

    private fun manifest(version: Version): Map<String, Any> = mapOf("id" to version.id, "sha256" to sha256(version.trig))
}
