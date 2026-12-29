package org.linkedarchi.platform.editing

import java.nio.file.Files
import java.nio.file.Path
import org.linkedarchi.platform.RdfStore

/** Repositories in this operator-managed directory are inputs to review, never publication targets. */
internal class GitInbox(root: Path, private val modelFile: String) {
    private val root = root.toRealPath()

    init {
        requireGitModelFile(modelFile)
    }

    fun readSeed(key: ModelKey, oid: String): String = read(key, "main", oid)

    /** Reads the model at commit [oid] of the bound ref. [bases] is the condition of [readCommittedGitModel]. */
    fun read(key: ModelKey, branch: String, oid: String, bases: Set<String>? = null): String {
        if (!gitObjectId.matches(oid)) invalidGitChange("An exact Git commit ID is required.")
        val directory = root.resolve(key.tenantId).resolve(key.modelId)
        if (!Files.isDirectory(directory) || directory.toRealPath() != directory ||
            !Files.isDirectory(directory.resolve(".git")) || Files.isSymbolicLink(directory.resolve(".git")))
            invalidGitChange("The model has no registered source checkout.")
        val repo = directory.resolve(".git")
        val ref = "refs/heads/$branch"
        val head = readGitRef(repo, ref) ?: invalidGitChange("The bound Git ref is unavailable.")
        if (!isGitAncestor(repo, oid, head)) invalidGitChange("The commit is outside the bound Git ref.")
        return readCommittedGitModel(repo, oid, modelFile, bases)
    }
}

/**
 * Reads the file [modelFile] from commit [oid].
 *
 * With [bases], the commit is a change of the version that these commits hold, so it has to come after one of them.
 * Other commits can lie in between, because a modeller makes one with every save.
 */
internal fun readCommittedGitModel(repo: Path, oid: String, modelFile: String, bases: Set<String>?): String {
    if (bases != null && bases.none { it != oid && isGitAncestor(repo, it, oid) })
        invalidGitChange("The Git commit does not follow the published version. Merge the published branch into the " +
            "working branch in Git, then submit the new commit.")
    val blob = "$oid:$modelFile"
    val type = runGit(repo, listOf("cat-file", "-t", blob))
    if (type.code != 0 || type.checked() != "blob") invalidGitChange("The commit does not contain the bound model file.")
    val content = runGit(repo, listOf("cat-file", "blob", blob), outputLimit = RdfStore.MAX_RDF_BYTES.toInt())
    if (content.code != 0) invalidGitChange("The committed model file could not be read.")
    return try { Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(content.output)).toString() }
    catch (_: java.nio.charset.CharacterCodingException) { invalidGitChange("The committed model file must be UTF-8 TriG.") }
}

internal fun invalidGitChange(message: String): Nothing = throw EditingFailure(422, "invalid_change_set", message)
