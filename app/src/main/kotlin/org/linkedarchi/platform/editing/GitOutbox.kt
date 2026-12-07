package org.linkedarchi.platform.editing

import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.PosixFilePermissions
import org.linkedarchi.platform.Json

internal data class GitPublication(val versionId: String, val gitRef: String, val gitCommit: String, val gitRepository: String) {
    fun json() = mapOf("versionId" to versionId, "gitRef" to gitRef, "gitCommit" to gitCommit, "gitRepository" to gitRepository)
}

private const val VERSION_MANIFEST = "linked-archi-version.json"

internal fun requireGitModelFile(modelFile: String) {
    val parts = modelFile.split('/')
    require(modelFile.endsWith(".trig") && parts.all { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.-]*")) }) {
        "Invalid Git model file path"
    }
}

/** Publishes approved snapshots in bare repositories dedicated to delivery. */
internal class GitOutbox(root: Path, modelFile: String) {
    private val root: Path
    private val modelPath = modelFile.split('/')

    init {
        requireGitModelFile(modelFile)
        require(!modelPath.first().equals(VERSION_MANIFEST, ignoreCase = true)) { "The Git model cannot use the version manifest path" }
        require(!Files.isSymbolicLink(root)) { "The Git publication root must be a dedicated directory" }
        this.root = Files.createDirectories(root).toRealPath()
    }

    fun publish(
        key: ModelKey,
        branch: Branch,
        version: (String) -> Version,
        manifest: (Version) -> Map<String, Any>,
    ): GitPublication {
        val ref = "$HEADS/${branch.name}"
        if (runGit(root, listOf("check-ref-format", ref)).code != 0)
            throw EditingFailure(422, "invalid_change_set", "This branch name cannot be used as a Git ref.")
        val repo = repository(key) ?: createRepository(key)
        val previous = branchTip(repo, ref)
        val commit = prepareHistory(repo, branch.headVersion, version, manifest)
        advance(repo, ref, previous, commit)
        return GitPublication(branch.headVersion, ref, commit, repo.fileName.toString())
    }

    fun publishedCommit(key: ModelKey, versionId: String): String? {
        val repo = repository(key) ?: return null
        val oid = readGitRef(repo, versionRef(versionId)) ?: return null
        val containing = runGit(repo, listOf("for-each-ref", "--count=1", "--contains=$oid", "--format=%(objectname)", HEADS)).checked()
        return oid.takeIf { containing.isNotEmpty() }
    }

    private fun advance(repo: Path, ref: String, previous: String?, commit: String) {
        if (previous == commit) {
            if (readGitRef(repo, ref) != commit) refChanged()
            return
        }
        if (previous != null) {
            val ancestry = runGit(repo, listOf("merge-base", "--is-ancestor", previous, commit))
            if (ancestry.code == 1) refChanged()
            ancestry.checked()
        }
        val command = if (previous == null) "create $ref $commit" else "update $ref $commit $previous"
        val result = updateGitRefs(repo, listOf(command))
        if (result.code == 0) return
        val current = branchTip(repo, ref)
        if (current == commit) return
        if (current != previous) refChanged()
        result.checked()
    }

    private fun branchTip(repo: Path, ref: String): String? {
        val tip = readGitRef(repo, ref) ?: return null
        // A loose ref can resolve under a different spelling on a case-insensitive filesystem.
        val directRefs = runGit(repo, listOf("for-each-ref", "--format=%(refname):%(symref)", "--", ref)).checked()
        if ("$ref:" !in directRefs.lineSequence()) refChanged()
        return tip
    }

    private data class PendingVersion(val parents: List<String>, val tree: String)

    private fun prepareHistory(
        repo: Path,
        head: String,
        lookup: (String) -> Version,
        manifest: (Version) -> Map<String, Any>,
    ): String {
        val remaining = ArrayDeque(listOf(head))
        val commits = mutableMapOf<String, String>()
        val visiting = mutableMapOf<String, PendingVersion>()
        while (remaining.isNotEmpty()) {
            val id = remaining.last()
            if (id in commits) {
                remaining.removeLast()
                continue
            }
            val pending = visiting.remove(id)
            if (pending != null) {
                commits[id] = saveCommit(repo, id, pending.tree, pending.parents.map(commits::getValue))
                remaining.removeLast()
                continue
            }
            val prepared = readGitRef(repo, versionRef(id))
            if (prepared != null) {
                commits[id] = prepared
                remaining.removeLast()
                continue
            }
            val version = lookup(id)
            check(version.id == id && version.parents.distinct() == version.parents) { "Invalid Git publication ancestry" }
            visiting[id] = PendingVersion(version.parents, writeTree(repo, version.trig, Json.encode(manifest(version)) + "\n"))
            for (parent in version.parents.asReversed()) {
                check(parent !in visiting) { "A model version cannot be its own ancestor" }
                if (parent !in commits) remaining.addLast(parent)
            }
        }
        return commits.getValue(head)
    }

    private fun writeTree(repo: Path, trig: String, manifest: String): String {
        val model = writeGitBlob(repo, trig)
        val metadata = writeGitBlob(repo, manifest)
        fun tree(entries: String) = gitOid(runGit(repo, listOf("mktree"), entries.toByteArray(Charsets.UTF_8)).checked())
        var entry = "100644 blob $model\t${modelPath.last()}\n"
        for (folder in modelPath.dropLast(1).asReversed()) entry = "040000 tree ${tree(entry)}\t$folder\n"
        return tree(entry + "100644 blob $metadata\t$VERSION_MANIFEST\n")
    }

    private fun saveCommit(repo: Path, versionId: String, tree: String, parents: List<String>): String {
        val ref = versionRef(versionId)
        readGitRef(repo, ref)?.let { return it }
        val args = mutableListOf("commit-tree", tree)
        parents.forEach { args.addAll(listOf("-p", it)) }
        args.addAll(listOf("-m", "Published model version $versionId"))
        val commit = gitOid(runGit(repo, args).checked())
        val result = updateGitRefs(repo, listOf("create $ref $commit"))
        if (result.code == 0) return commit
        // A concurrent publication of the same version has already chosen the immutable commit.
        readGitRef(repo, ref)?.let { return it }
        result.checked()
        throw IOException("Could not register the outbound Git version")
    }

    private fun repositoryPath(key: ModelKey): Path = root.resolve("${sha256("${key.tenantId}/${key.modelId}")}.git")

    private fun repository(key: ModelKey): Path? {
        val repo = repositoryPath(key)
        if (!Files.exists(repo, NOFOLLOW_LINKS)) return null
        val markerFile = repo.resolve(MARKER)
        val hook = repo.resolve("hooks/pre-receive")
        if (!Files.isDirectory(repo, NOFOLLOW_LINKS) || repo.toRealPath() != repo ||
            !Files.isRegularFile(markerFile, NOFOLLOW_LINKS) || Files.readString(markerFile) != marker(key) ||
            !Files.isDirectory(hook.parent, NOFOLLOW_LINKS) || !Files.isRegularFile(hook, NOFOLLOW_LINKS) ||
            !Files.isExecutable(hook) || Files.readString(hook) != REFUSE_PUSH ||
            !Files.isRegularFile(repo.resolve("config"), NOFOLLOW_LINKS) ||
            !Files.isDirectory(repo.resolve("objects"), NOFOLLOW_LINKS) || !Files.isDirectory(repo.resolve("refs"), NOFOLLOW_LINKS) ||
            Files.exists(repo.resolve("commondir"), NOFOLLOW_LINKS) || Files.exists(repo.resolve("objects/info/alternates"), NOFOLLOW_LINKS)) {
            throw IOException("The Git publication repository is not a dedicated, protected repository")
        }
        return repo
    }

    private fun createRepository(key: ModelKey): Path {
        val dest = repositoryPath(key)
        val staged = Files.createTempDirectory(root, ".git-publication-")
        try {
            runGit(staged, listOf("init", "--bare", "--template=", "--initial-branch=main", "--quiet")).checked()
            runGit(staged, listOf("config", "--local", "transfer.hideRefs", MAPPING_REFS)).checked()
            runGit(staged, listOf("config", "--local", "core.hooksPath", "hooks")).checked()
            val hooks = Files.createDirectories(staged.resolve("hooks"))
            val hook = Files.writeString(hooks.resolve("pre-receive"), REFUSE_PUSH)
            Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"))
            Files.writeString(staged.resolve(MARKER), marker(key))
            try {
                return Files.move(staged, dest, ATOMIC_MOVE)
            } catch (failure: IOException) {
                return repository(key) ?: throw failure
            }
        } finally {
            if (Files.exists(staged, NOFOLLOW_LINKS)) {
                Files.walk(staged).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
            }
        }
    }

    private companion object {
        const val HEADS = "refs/heads"
        const val MAPPING_REFS = "refs/linked-archi/versions"
        const val MARKER = "linked-archi-publication"
        const val REFUSE_PUSH = "#!/bin/sh\necho 'Only the Linked.Archi publisher can update this repository.' >&2\nexit 1\n"

        fun versionRef(id: String): String {
            require(editingId.matches(id)) { "Invalid publication version identifier" }
            return "$MAPPING_REFS/${sha256(id)}"
        }

        fun marker(key: ModelKey) = "linked-archi-git-publication-v1\n${key.tenantId}/${key.modelId}\n"

        fun refChanged(): Nothing = throw EditingFailure(409, "git_reference_changed", "The Git publication ref has changed.")
    }
}
