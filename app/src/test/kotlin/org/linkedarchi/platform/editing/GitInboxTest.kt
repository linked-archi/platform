package org.linkedarchi.platform.editing

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir

// Starts the git program, which the pinned build image does not have: make verify-api-contracts sets the variable.
@DisabledIfEnvironmentVariable(named = "LINKED_ARCHI_TEST_WITHOUT_GIT", matches = "1")
class GitInboxTest {
    @TempDir
    lateinit var root: Path

    private lateinit var repo: Path

    @BeforeEach
    fun createCheckout() {
        repo = Files.createDirectories(root.toRealPath().resolve("tenant/model")).resolve(".git")
        runGit(repo, listOf("init", "--template=", "--quiet")).checked()
    }

    @Test
    fun `reads a commit that any number of saves lie before`() {
        val published = commit("published")
        val first = commit("first save", published)
        val second = commit("second save", first)

        assertEquals("first save", read(first, published))
        assertEquals("second save", read(second, published))
    }

    @Test
    fun `reads a commit that continues from the submission of the version instead of its delivery`() {
        val older = commit("older version")
        val submitted = commit("submission", older)
        val delivered = commit("delivery", older)
        val next = commit("save during the review", submitted)

        assertRefused(next, delivered)
        assertEquals("save during the review", read(next, delivered, submitted))
    }

    @Test
    fun `refuses a change of an older version until the published version is merged into it`() {
        val older = commit("older version")
        val published = commit("published", older)
        val change = commit("change of the older version", older)

        assertRefused(change, published)
        assertEquals("both", read(commit("both", change, published), published))
    }

    @Test
    fun `refuses the published commit itself and a commit with a history of its own`() {
        val published = commit("published")

        assertRefused(published, published)
        assertRefused(commit("unrelated"), published)
    }

    /** Makes a commit whose model file and message are [text]. */
    private fun commit(text: String, vararg parents: String): String {
        val tree = runGit(repo, listOf("mktree"), "100644 blob ${writeGitBlob(repo, text)}\t$MODEL_FILE\n".toByteArray()).checked()
        return gitOid(runGit(repo, listOf("commit-tree", tree) + parents.flatMap { listOf("-p", it) } + listOf("-m", text)).checked())
    }

    /** Reads [commit] as the newest commit of the branch, on top of one of the commits [bases]. */
    private fun read(commit: String, vararg bases: String): String {
        updateGitRefs(repo, listOf("update refs/heads/main $commit")).checked()
        return GitInbox(root, MODEL_FILE).read(ModelKey("tenant", "model"), "main", commit, bases.toSet())
    }

    private fun assertRefused(commit: String, vararg bases: String) =
        assertEquals("invalid_change_set", assertThrows(EditingFailure::class.java) { read(commit, *bases) }.code)

    private companion object {
        const val MODEL_FILE = "model.trig"
    }
}
