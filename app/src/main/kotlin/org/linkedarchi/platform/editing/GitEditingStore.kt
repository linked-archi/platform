package org.linkedarchi.platform.editing

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Git owns version history and publication. Only the service can open these bare repositories. */
internal class GitEditingStore(root: Path) : EditingStore {
    private val root = root.toAbsolutePath().normalize()

    override fun model(key: ModelKey): ModelDefinition? {
        val repo = repository(key) ?: return null
        val oid = readRef(repo, MODEL_REF) ?: throw IOException("Editing repository is missing its model definition")
        return EditingRecords.decodeModel(readBlob(repo, oid))
    }

    override fun provision(key: ModelKey, definition: ModelDefinition, main: Branch, seed: Version): Boolean {
        require(main.headVersion == seed.id && seed.parents.isEmpty()) { "Invalid seed and branch" }
        val dest = repositoryPath(key)
        Files.createDirectories(dest.parent)
        if (Files.exists(dest, NOFOLLOW_LINKS)) return false
        val staged = Files.createTempDirectory(dest.parent, ".editing-")
        try {
            runGit(staged, listOf("init", "--bare", "--template=", "--quiet")).checked()
            val seedCommit = writeVersion(staged, seed, emptyList())
            val modelBlob = writeBlob(staged, EditingRecords.encodeModel(definition))
            val branchBlob = writeBlob(staged, EditingRecords.encodeBranch(main))
            updateRefs(staged, listOf(
                "create $MODEL_REF $modelBlob",
                "create ${versionRef(seed.id)} $seedCommit",
                "create ${branchRecordRef(main.id)} $branchBlob",
                "create ${branchNameRef(main.name)} $branchBlob",
                "create ${branchRef(main.id)} $seedCommit",
            )).checked()
            try {
                Files.move(staged, dest, ATOMIC_MOVE)
            } catch (failure: IOException) {
                if (Files.isDirectory(dest, NOFOLLOW_LINKS)) return false
                throw failure
            }
            return true
        } finally {
            if (Files.exists(staged, NOFOLLOW_LINKS)) {
                Files.walk(staged).use { paths ->
                    paths.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists)
                }
            }
        }
    }

    override fun branches(key: ModelKey): List<Branch> {
        val repo = repository(key) ?: return emptyList()
        val refs = runGit(repo, listOf("for-each-ref", "--format=%(refname) %(objectname)", BRANCHES)).checked()
        return refs.lineSequence().filter(String::isNotEmpty).map { line ->
            val (ref, oid) = line.split(' ', limit = 2)
            val recordRef = "$BRANCH_RECORDS/${ref.substringAfterLast('/')}"
            val recordOid = readRef(repo, recordRef) ?: throw IOException("Editing branch is missing its definition")
            val branch = EditingRecords.decodeBranch(readBlob(repo, recordOid))
            branch.copy(headVersion = versionId(repo, oid))
        }.sortedBy(Branch::name).toList()
    }

    override fun version(key: ModelKey, id: String): Version? {
        val repo = repository(key) ?: return null
        val oid = publishedCommit(repo, id) ?: return null
        val metadata = readTreeBlob(repo, oid, VERSION_METADATA)
        val trig = readTreeBlob(repo, oid, VERSION_RDF)
        return EditingRecords.decodeVersion(metadata, trig)
    }

    override fun createBranch(key: ModelKey, branch: Branch): Boolean {
        val repo = repository(key) ?: return false
        val head = publishedCommit(repo, branch.headVersion) ?: return false
        val ref = branchRef(branch.id)
        val name = branchNameRef(branch.name)
        if (readRef(repo, ref) != null || readRef(repo, name) != null) return false
        val record = writeBlob(repo, EditingRecords.encodeBranch(branch))
        // A visible branch always has its definition, even during concurrent ref reads.
        if (!saveImmutableRef(repo, branchRecordRef(branch.id), record)) return false
        val result = updateRefs(repo, listOf("create $name $record", "create $ref $head"))
        if (result.code == 0) return true
        if (readRef(repo, ref) != null || readRef(repo, name) != null) return false
        result.checked()
        return false
    }

    override fun review(key: ModelKey, id: String): Review? {
        val repo = repository(key) ?: return null
        val oid = readRef(repo, reviewRef(id)) ?: return null
        return EditingRecords.decodeReview(readBlob(repo, oid))
    }

    override fun saveReview(key: ModelKey, review: Review) {
        val repo = repository(key) ?: throw IOException("Editing model does not exist")
        val blob = writeBlob(repo, EditingRecords.encodeReview(review))
        if (!saveImmutableRef(repo, reviewRef(review.id), blob)) {
            throw IOException("A different review already has this identifier")
        }
    }

    override fun publish(key: ModelKey, branchId: String, expectedHead: String, version: Version): Boolean {
        require(version.parents.size in 1..2 && version.parents.first() == expectedHead) { "Invalid publication parents" }
        require(version.parents.distinct().size == version.parents.size) { "Duplicate publication parents" }
        val repo = repository(key) ?: return false
        val branch = branchRef(branchId)
        val oldHead = readRef(repo, branch) ?: return false
        val versionRef = versionRef(version.id)
        if (versionId(repo, oldHead) != expectedHead) return false
        val parents = mutableListOf(oldHead)
        version.parents.drop(1).forEach { id ->
            parents += publishedCommit(repo, id) ?: throw IOException("Publication parent is not visible")
        }
        var prepared = readRef(repo, versionRef)
        if (prepared == null) {
            val commit = writeVersion(repo, version, parents)
            prepared = if (saveImmutableRef(repo, versionRef, commit)) commit else readRef(repo, versionRef)
        }
        val next = checkNotNull(prepared)
        val saved = EditingRecords.decodeVersion(readTreeBlob(repo, next, VERSION_METADATA), readTreeBlob(repo, next, VERSION_RDF))
        // A prepared version survives interruption. Only a branch ref makes it public.
        check(saved.copy(reviewerId = version.reviewerId) == version) { "Prepared publication differs from its review" }
        val result = updateRefs(repo, listOf("update $branch $next $oldHead"))
        if (result.code == 0) return true
        if (readRef(repo, branch) != oldHead) return false
        result.checked()
        return false
    }

    private fun repositoryPath(key: ModelKey): Path =
        root.resolve(safeId(key.tenantId)).resolve(safeId(key.modelId) + ".git")

    private fun repository(key: ModelKey): Path? =
        repositoryPath(key).takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) }

    private fun publishedCommit(repo: Path, id: String): String? {
        val index = readRef(repo, versionRef(id))
        if (index != null) {
            val containing = runGit(repo, listOf(
                "for-each-ref", "--count=1", "--contains=$index", "--format=%(objectname)", BRANCHES,
            )).checked()
            return index.takeIf { containing.isNotEmpty() }
        }
        // A concurrent reader can briefly see the new branch ref before the index ref.
        val history = runGit(repo, listOf(
            "log", "--format=%H", "--max-count=1", "--grep=^version $id$", "--glob=$BRANCHES/*", "--",
        )).checked()
        return history.takeIf(String::isNotEmpty)?.let(::objectId)
    }

    private fun versionId(repo: Path, oid: String): String {
        val subject = runGit(repo, listOf("show", "-s", "--format=%s", objectId(oid), "--")).checked()
        if (!subject.startsWith("version ")) throw IOException("Editing branch does not point to a model version")
        return subject.removePrefix("version ").also(::safeId)
    }

    private fun writeVersion(repo: Path, version: Version, parents: List<String>): String {
        val metadata = writeBlob(repo, EditingRecords.encodeVersion(version))
        val rdf = writeBlob(repo, version.trig)
        val tree = objectId(runGit(repo, listOf("mktree"), utf8(
            "100644 blob $rdf\t$VERSION_RDF\n100644 blob $metadata\t$VERSION_METADATA\n",
        )).checked())
        val args = mutableListOf("commit-tree", tree)
        parents.forEach { args.addAll(listOf("-p", objectId(it))) }
        safeId(version.id)
        args.addAll(listOf("-m", "version ${version.id}"))
        return objectId(runGit(repo, args).checked())
    }

    private fun writeBlob(repo: Path, text: String): String =
        objectId(runGit(repo, listOf("hash-object", "-w", "--stdin"), utf8(text)).checked())

    private fun readBlob(repo: Path, oid: String): String =
        runGit(repo, listOf("cat-file", "blob", objectId(oid)), outputLimit = BLOB_LIMIT).text()

    private fun readTreeBlob(repo: Path, oid: String, file: String): String =
        runGit(repo, listOf("cat-file", "blob", "${objectId(oid)}:$file"), outputLimit = BLOB_LIMIT).text()

    private fun readRef(repo: Path, ref: String): String? {
        val result = runGit(repo, listOf("rev-parse", "--verify", "--quiet", "--end-of-options", ref))
        if (result.code == 1) return null
        return objectId(result.checked())
    }

    private fun updateRefs(repo: Path, commands: List<String>): GitResult =
        runGit(repo, listOf("update-ref", "--no-deref", "--stdin"), utf8(commands.joinToString("\n", postfix = "\n")))

    private fun saveImmutableRef(repo: Path, ref: String, oid: String): Boolean {
        readRef(repo, ref)?.let { return it == oid }
        val result = updateRefs(repo, listOf("create $ref $oid"))
        if (result.code == 0) return true
        readRef(repo, ref)?.let { return it == oid }
        result.checked()
        return false
    }

    private companion object {
        const val PREFIX = "refs/linked-archi"
        const val MODEL_REF = "$PREFIX/model"
        const val BRANCHES = "$PREFIX/branches"
        const val BRANCH_RECORDS = "$PREFIX/branch-records"
        const val VERSION_METADATA = "version.json"
        const val VERSION_RDF = "model.trig"
        const val BLOB_LIMIT = 64 * 1024 * 1024
        const val OUTPUT_LIMIT = 1024 * 1024
        val ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        val OBJECT_ID = Regex("(?:[0-9a-f]{40}|[0-9a-f]{64})")

        fun branchRef(id: String) = "$BRANCHES/${safeId(id)}"
        fun branchRecordRef(id: String) = "$BRANCH_RECORDS/${safeId(id)}"
        fun branchNameRef(name: String) = "$PREFIX/branch-names/${digest(name)}"
        fun versionRef(id: String) = "$PREFIX/versions/${safeId(id)}"
        fun reviewRef(id: String) = "$PREFIX/reviews/${safeId(id)}"

        fun safeId(id: String): String {
            require(ID.matches(id)) { "Invalid editing identifier" }
            return digest(id)
        }

        fun objectId(oid: String): String {
            if (!OBJECT_ID.matches(oid)) throw IOException("Git did not return an object identifier")
            return oid
        }

        fun digest(text: String): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(utf8(text)))

        fun utf8(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

        fun runGit(repo: Path, args: List<String>, input: ByteArray = byteArrayOf(), outputLimit: Int = OUTPUT_LIMIT): GitResult {
            require(input.size <= BLOB_LIMIT) { "Editing object exceeds the storage limit" }
            val command = listOf(
                "git", "--no-replace-objects", "--git-dir=$repo",
                "-c", "core.hooksPath=/dev/null", "-c", "core.filesRefLockTimeout=5000",
                "-c", "gc.auto=0", "-c", "maintenance.auto=false",
                "-c", "user.name=Linked.Archi", "-c", "user.email=editing@linked.archi",
            ) + args
            val process = ProcessBuilder(command).apply {
                environment().apply {
                    keys.removeIf { it.startsWith("GIT_") }
                    put("GIT_CONFIG_NOSYSTEM", "1")
                    put("GIT_CONFIG_GLOBAL", "/dev/null")
                    put("GIT_TERMINAL_PROMPT", "0")
                    put("LC_ALL", "C")
                }
            }.start()
            Executors.newVirtualThreadPerTaskExecutor().use { io ->
                val output = io.submit<ByteArray> { readBounded(process.inputStream, outputLimit) }
                val error = io.submit<ByteArray> { readBounded(process.errorStream, OUTPUT_LIMIT) }
                val write = io.submit<Unit> { process.outputStream.use { it.write(input) } }
                try {
                    if (!process.waitFor(30, TimeUnit.SECONDS)) throw IOException("Git ${args.first()} timed out")
                    val code = process.exitValue()
                    if (code == 0) write.get(2, TimeUnit.SECONDS)
                    return GitResult(args.first(), code, output.get(2, TimeUnit.SECONDS), error.get(2, TimeUnit.SECONDS))
                } catch (failure: ExecutionException) {
                    throw IOException("Git ${args.first()} I/O failed", failure.cause)
                } catch (failure: TimeoutException) {
                    throw IOException("Git ${args.first()} output stream timed out", failure)
                } finally {
                    if (process.isAlive) {
                        process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                        process.destroyForcibly()
                    }
                }
            }
        }

        fun readBounded(stream: InputStream, limit: Int): ByteArray = stream.use {
            val bytes = it.readNBytes(limit + 1)
            if (bytes.size > limit) throw IOException("Git output exceeds the storage limit")
            bytes
        }
    }

    private data class GitResult(val operation: String, val code: Int, val output: ByteArray, val error: ByteArray) {
        fun text(): String {
            if (code != 0) throw IOException("Git $operation failed ($code): ${error.toString(Charsets.UTF_8).trim().take(500)}")
            return output.toString(Charsets.UTF_8)
        }

        fun checked(): String = text().trimEnd()
    }
}
