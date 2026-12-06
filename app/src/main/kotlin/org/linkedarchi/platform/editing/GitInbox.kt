package org.linkedarchi.platform.editing

import java.nio.file.Files
import java.nio.file.Path
import java.nio.ByteBuffer
import org.linkedarchi.platform.RdfStore

/** Repositories in this operator-managed directory are inputs to review, never publication targets. */
internal class GitInbox(root: Path, private val modelFile: String) {
    private val root = root.toRealPath()

    init {
        require(modelFile.split('/').all { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]*")) } && modelFile.endsWith(".trig"))
    }

    fun readSeed(key: ModelKey, oid: String): String = read(key, "main", oid)

    fun read(key: ModelKey, branch: String, oid: String, expectedParent: String? = null): String {
        if (!gitObjectId.matches(oid)) invalid("An exact Git commit ID is required.")
        val directory = root.resolve(key.tenantId).resolve(key.modelId)
        if (!Files.isDirectory(directory) || directory.toRealPath() != directory ||
            !Files.isDirectory(directory.resolve(".git")) || Files.isSymbolicLink(directory.resolve(".git")))
            invalid("The model has no registered source checkout.")
        fun git(vararg args: String, outputLimit: Int = 1024 * 1024): ToolResult =
            tool(directory, listOf("git", "--no-replace-objects", "--git-dir=.git") + args, outputLimit)
        val ref = "refs/heads/$branch"
        val head = git("rev-parse", "--verify", "--end-of-options", ref)
        if (head.code != 0 || !gitObjectId.matches(head.text.trim())) invalid("The bound Git ref is unavailable.")
        if (git("merge-base", "--is-ancestor", oid, head.text.trim()).code != 0)
            invalid("The commit is outside the bound Git ref.")
        if (expectedParent != null) {
            val parents = git("rev-list", "--parents", "--max-count=1", oid, "--")
            if (parents.code != 0 || parents.text.trim().split(' ') != listOf(oid, expectedParent))
                invalid("The Git commit must follow the base version's Git commit.")
        }
        val blob = "$oid:$modelFile"
        val type = git("cat-file", "-t", blob)
        if (type.code != 0 || type.text.trim() != "blob") invalid("The commit does not contain the bound model file.")
        val content = git("cat-file", "blob", blob, outputLimit = RdfStore.MAX_RDF_BYTES.toInt())
        if (content.code != 0) invalid("The committed model file could not be read.")
        return try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(content.bytes)).toString() }
        catch (_: java.nio.charset.CharacterCodingException) { invalid("The committed model file must be UTF-8 TriG.") }
    }

    private fun invalid(message: String): Nothing = throw EditingFailure(422, "invalid_change_set", message)
}
