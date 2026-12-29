package org.linkedarchi.platform.editing

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.MessageDigest
import java.time.Instant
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
        val oid = readGitRef(repo, MODEL_REF) ?: throw IOException("Editing repository is missing its model definition")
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
            val modelBlob = writeGitBlob(staged, EditingRecords.encodeModel(definition))
            val branchBlob = writeGitBlob(staged, EditingRecords.encodeBranch(main))
            updateGitRefs(staged, listOf(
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
            val recordOid = readGitRef(repo, recordRef) ?: throw IOException("Editing branch is missing its definition")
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
        if (readGitRef(repo, ref) != null || readGitRef(repo, name) != null) return false
        val record = writeGitBlob(repo, EditingRecords.encodeBranch(branch))
        // A visible branch always has its definition, even during concurrent ref reads.
        if (!saveImmutableRef(repo, branchRecordRef(branch.id), record)) return false
        val result = updateGitRefs(repo, listOf("create $name $record", "create $ref $head"))
        if (result.code == 0) return true
        if (readGitRef(repo, ref) != null || readGitRef(repo, name) != null) return false
        result.checked()
        return false
    }

    override fun review(key: ModelKey, id: String): Review? {
        val repo = repository(key) ?: return null
        val oid = readGitRef(repo, reviewRef(id)) ?: return null
        return EditingRecords.decodeReview(readBlob(repo, oid))
    }

    override fun reviewSummaries(key: ModelKey, branchId: String): List<ReviewSummary> {
        val repo = repository(key) ?: return emptyList()
        val refs = runGit(repo, listOf("for-each-ref", "--format=%(refname) %(objectname)", REVIEWS,
            SUMMARIES), outputLimit = BLOB_LIMIT).checked().lineSequence().filter(String::isNotEmpty)
            .associate { it.substringBefore(' ') to it.substringAfter(' ') }
        val indexed = mutableSetOf<String>()
        val branchSummaries = mutableListOf<String>()
        val branchPrefix = "$SUMMARIES/${safeId(branchId)}/"
        for ((ref, oid) in refs) if (ref.startsWith("$SUMMARIES/")) {
            indexed.add(ref.substringAfterLast('/'))
            if (ref.startsWith(branchPrefix)) branchSummaries.add(oid)
        }
        val summaries = mutableListOf<ReviewSummary>()
        // cat-file --batch emits one header, the single-line JSON blob and a newline per object.
        if (branchSummaries.isNotEmpty()) {
            val result = runGit(repo, listOf("cat-file", "--batch"), utf8(branchSummaries.joinToString("\n", postfix = "\n")),
                outputLimit = BLOB_LIMIT).checked().lineSequence().iterator()
            for (oid in branchSummaries) {
                check(result.next().startsWith("$oid blob ")) { "Missing review summary" }
                summaries.add(EditingRecords.decodeReviewSummary(result.next()))
            }
        }
        // Pre-index repositories keep all fields, including the candidate, in a single blob.
        for ((ref, oid) in refs) if (ref.startsWith("$REVIEWS/") && ref.substringAfterLast('/') !in indexed) {
            val legacy = EditingRecords.decodeReviewSummary(readBlob(repo, oid))
            if (legacy.branchId == branchId) summaries.add(legacy)
        }
        // The branch history is authoritative even if a legacy version index was interrupted.
        val published = runGit(repo, listOf("log", "--format=%s", "--glob=$BRANCHES/*", "--"),
            outputLimit = BLOB_LIMIT).checked().lineSequence().toSet()
        return summaries.map { if ("version version-${it.id}" in published) it.copy(state = "published") else it }
    }

    override fun reviewSummariesOf(key: ModelKey, ids: Set<String>): Map<String, ReviewSummary> {
        val repo = repository(key) ?: return emptyMap()
        if (ids.isEmpty()) return emptyMap()
        val wanted = ids.map(::safeId).toSet()
        val oids = runGit(repo, listOf("for-each-ref", "--format=%(refname) %(objectname)", SUMMARIES), outputLimit = BLOB_LIMIT)
            .checked().lineSequence().filter(String::isNotEmpty)
            .filter { it.substringBefore(' ').substringAfterLast('/') in wanted }.map { it.substringAfter(' ') }.toList()
        val summaries = mutableMapOf<String, ReviewSummary>()
        if (oids.isNotEmpty()) {
            // cat-file --batch emits one header, the single-line JSON blob and a newline per object.
            val result = runGit(repo, listOf("cat-file", "--batch"), utf8(oids.joinToString("\n", postfix = "\n")),
                outputLimit = BLOB_LIMIT).checked().lineSequence().iterator()
            for (oid in oids) {
                check(result.next().startsWith("$oid blob ")) { "Missing review summary" }
                EditingRecords.decodeReviewSummary(result.next()).takeIf { it.id in ids }?.let { summaries[it.id] = it }
            }
        }
        // Pre-index repositories keep all fields, including the candidate, in a single blob.
        for (id in ids - summaries.keys) readGitRef(repo, reviewRef(id))?.let { oid ->
            summaries[id] = EditingRecords.decodeReviewSummary(readBlob(repo, oid))
        }
        return summaries
    }

    override fun saveReview(key: ModelKey, review: Review) {
        val repo = repository(key) ?: throw IOException("Editing model does not exist")
        val blob = writeGitBlob(repo, EditingRecords.encodeReview(review))
        val summary = writeGitBlob(repo, EditingRecords.encodeReviewSummary(review))
        val ref = reviewRef(review.id)
        val index = "$SUMMARIES/${safeId(review.branchId)}/${safeId(review.id)}"
        val result = updateGitRefs(repo, listOf("create $ref $blob", "create $index $summary"))
        if (result.code != 0 && (readGitRef(repo, ref) != blob || readGitRef(repo, index) != summary)) result.checked()
    }

    override fun publish(key: ModelKey, branchId: String, expectedHead: String, version: Version): Boolean {
        require(version.parents.size in 1..2 && version.parents.first() == expectedHead) { "Invalid publication parents" }
        require(version.parents.distinct().size == version.parents.size) { "Duplicate publication parents" }
        val repo = repository(key) ?: return false
        val branch = branchRef(branchId)
        val oldHead = readGitRef(repo, branch) ?: return false
        val versionRef = versionRef(version.id)
        if (versionId(repo, oldHead) != expectedHead) return false
        val indexed = readGitRef(repo, versionRef)
        if (publishedCommit(repo, version.id, indexed) != null) return false
        val parents = mutableListOf(oldHead)
        version.parents.drop(1).forEach { id ->
            parents += publishedCommit(repo, id) ?: throw IOException("Publication parent is not visible")
        }
        // A legacy or interrupted index can point to an unpublished attempt. Store this attempt's metadata.
        val next = writeVersion(repo, version, parents)
        val indexUpdate = if (indexed == null) "create $versionRef $next" else "update $versionRef $next $indexed"
        val result = updateGitRefs(repo, listOf(indexUpdate, "update $branch $next $oldHead"))
        if (result.code == 0) return true
        if (readGitRef(repo, branch) != oldHead) return false
        result.checked()
        return false
    }

    override fun firstParents(key: ModelKey, start: String, limit: Int, visit: (VersionRecord) -> Boolean) {
        require(limit > 0) { "Invalid history limit" }
        val repo = repository(key) ?: return
        val oid = publishedCommit(repo, start) ?: return
        // The first parent of a version's commit is the commit of the version's first parent. A commit is dated when
        // its version was published, or for a model's first version when it was stored.
        val commits = runGit(repo, listOf("log", "--first-parent", "--format=%H %ct", "--max-count=$limit", gitOid(oid), "--"))
            .checked().lineSequence().filter(String::isNotEmpty).map { it.split(' ', limit = 2) }.toList()
        // A record can hold a long list of changes, so the records are read a few at a time and only as far as needed.
        for (chunk in commits.chunked(RECORDS_PER_READ)) {
            // cat-file --batch emits one header, the single-line JSON blob and a newline per object.
            val records = runGit(repo, listOf("cat-file", "--batch"),
                utf8(chunk.joinToString("") { (commit, _) -> "$commit:$VERSION_METADATA\n" }), outputLimit = BLOB_LIMIT)
                .checked().lineSequence().iterator()
            for ((_, time) in chunk) {
                check(records.next().contains(" blob ")) { "Missing version record" }
                if (!visit(EditingRecords.decodeVersionRecord(records.next(), Instant.ofEpochSecond(time.toLong())))) return
            }
        }
    }

    override fun modelNames(key: ModelKey, modelIri: String, branch: String): List<ModelName>? {
        val repo = repository(key) ?: return null
        // A list of models reads this for each model, and starting Git takes most of the time. So the first Git process
        // reads two records: the model's, and the branch's, which gives the id that leads to the branch's head.
        val (model, named) = readRecords(repo, listOf(MODEL_REF, branchNameRef(branch)))
        if (model == null || named == null || EditingRecords.decodeModel(model).modelIri != modelIri) return null
        val head = "${branchRef(EditingRecords.decodeBranch(named).id)}:$VERSION_METADATA"
        return readRecords(repo, listOf(head)).single()?.let(EditingRecords::decodeVersionNames)
    }

    private fun repositoryPath(key: ModelKey): Path =
        root.resolve(safeId(key.tenantId)).resolve(safeId(key.modelId) + ".git")

    private fun repository(key: ModelKey): Path? =
        repositoryPath(key).takeIf { Files.isDirectory(it, NOFOLLOW_LINKS) }

    private fun publishedCommit(repo: Path, id: String, index: String? = readGitRef(repo, versionRef(id))): String? {
        safeId(id)
        if (index != null) {
            val containing = runGit(repo, listOf(
                "for-each-ref", "--count=1", "--contains=$index", "--format=%(objectname)", BRANCHES,
            )).checked()
            if (containing.isNotEmpty()) return index
        }
        // Branch history is authoritative when an index is missing or still points at an interrupted attempt.
        val history = runGit(repo, listOf(
            "log", "--format=%H", "--max-count=1", "--grep=^version $id$", "--glob=$BRANCHES/*", "--",
        )).checked()
        return history.takeIf(String::isNotEmpty)?.let(::gitOid)
    }

    private fun versionId(repo: Path, oid: String): String {
        val subject = runGit(repo, listOf("show", "-s", "--format=%s", gitOid(oid), "--")).checked()
        if (!subject.startsWith("version ")) throw IOException("Editing branch does not point to a model version")
        return subject.removePrefix("version ").also(::safeId)
    }

    private fun writeVersion(repo: Path, version: Version, parents: List<String>): String {
        val metadata = writeGitBlob(repo, EditingRecords.encodeVersion(version))
        val rdf = writeGitBlob(repo, version.trig)
        val tree = gitOid(runGit(repo, listOf("mktree"), utf8(
            "100644 blob $rdf\t$VERSION_RDF\n100644 blob $metadata\t$VERSION_METADATA\n",
        )).checked())
        val args = mutableListOf("commit-tree", tree)
        parents.forEach { args.addAll(listOf("-p", gitOid(it))) }
        safeId(version.id)
        args.addAll(listOf("-m", "version ${version.id}"))
        return gitOid(runGit(repo, args).checked())
    }

    private fun readBlob(repo: Path, oid: String): String =
        runGit(repo, listOf("cat-file", "blob", gitOid(oid)), outputLimit = BLOB_LIMIT).text()

    /** Reads the records that [names] name to Git, with one Git process. A record that is not there is `null`. */
    private fun readRecords(repo: Path, names: List<String>): List<String?> {
        // cat-file --batch emits one header, the single-line JSON blob and a newline per object, or that it is missing.
        val lines = runGit(repo, listOf("cat-file", "--batch"), utf8(names.joinToString("\n", postfix = "\n")),
            outputLimit = BLOB_LIMIT).checked().lineSequence().iterator()
        return names.map { name -> if (lines.next() == "$name missing") null else lines.next() }
    }

    private fun readTreeBlob(repo: Path, oid: String, file: String): String =
        runGit(repo, listOf("cat-file", "blob", "${gitOid(oid)}:$file"), outputLimit = BLOB_LIMIT).text()

    private fun saveImmutableRef(repo: Path, ref: String, oid: String): Boolean {
        readGitRef(repo, ref)?.let { return it == oid }
        val result = updateGitRefs(repo, listOf("create $ref $oid"))
        if (result.code == 0) return true
        readGitRef(repo, ref)?.let { return it == oid }
        result.checked()
        return false
    }

    private companion object {
        const val PREFIX = "refs/linked-archi"
        const val MODEL_REF = "$PREFIX/model"
        const val REVIEWS = "$PREFIX/reviews"
        const val SUMMARIES = "$PREFIX/review-summaries"
        const val BRANCHES = "$PREFIX/branches"
        const val BRANCH_RECORDS = "$PREFIX/branch-records"
        const val VERSION_METADATA = "version.json"
        const val VERSION_RDF = "model.trig"

        /**
         * Number of version records read by one Git process. A record holds at most 4 MiB of changes, so eight of
         * them stay well under the output limit of a Git read.
         */
        const val RECORDS_PER_READ = 8
        val ID = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")

        fun branchRef(id: String) = "$BRANCHES/${safeId(id)}"
        fun branchRecordRef(id: String) = "$BRANCH_RECORDS/${safeId(id)}"
        fun branchNameRef(name: String) = "$PREFIX/branch-names/${digest(name)}"
        fun versionRef(id: String) = "$PREFIX/versions/${safeId(id)}"
        fun reviewRef(id: String) = "$REVIEWS/${safeId(id)}"

        fun safeId(id: String): String {
            require(ID.matches(id)) { "Invalid editing identifier" }
            return digest(id)
        }

        fun digest(text: String): String =
            HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(utf8(text)))

        fun utf8(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)
    }
}

internal fun writeGitBlob(repo: Path, text: String): String =
    gitOid(runGit(repo, listOf("hash-object", "-w", "--stdin"), text.toByteArray(Charsets.UTF_8)).checked())

internal fun readGitRef(repo: Path, ref: String): String? {
    val result = runGit(repo, listOf("rev-parse", "--verify", "--quiet", "--end-of-options", ref))
    if (result.code == 1) return null
    return gitOid(result.checked())
}

/** Returns whether [commit] is [ancestor] or comes after it. Returns `false` when the repository lacks one of them. */
internal fun isGitAncestor(repo: Path, ancestor: String, commit: String): Boolean =
    runGit(repo, listOf("merge-base", "--is-ancestor", ancestor, commit)).code == 0

internal fun updateGitRefs(repo: Path, commands: List<String>): GitResult =
    runGit(repo, listOf("update-ref", "--no-deref", "--stdin"), commands.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8))

internal fun gitOid(oid: String): String {
    if (!gitObjectId.matches(oid)) throw IOException("Git did not return an object identifier")
    return oid
}

private const val BLOB_LIMIT = 64 * 1024 * 1024
private const val OUTPUT_LIMIT = 1024 * 1024

internal fun runGit(repo: Path, args: List<String>, input: ByteArray = byteArrayOf(), outputLimit: Int = OUTPUT_LIMIT,
                    sshCommand: String? = null): GitResult {
    require(input.size <= BLOB_LIMIT) { "Editing object exceeds the storage limit" }
    val command = listOf(
        "git", "--no-replace-objects", "--git-dir=$repo",
        "-c", "core.hooksPath=/dev/null", "-c", "core.filesRefLockTimeout=5000",
        "-c", "gc.auto=0", "-c", "maintenance.auto=false",
        "-c", "user.name=Linked.Archi", "-c", "user.email=editing@linked.archi",
    ) + (if (sshCommand == null) emptyList() else listOf("-c", "protocol.allow=never", "-c", "protocol.ssh.allow=always")) + args
    val process = ProcessBuilder(command).apply {
        environment().apply {
            keys.removeIf { it.startsWith("GIT_") }
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", "/dev/null")
            put("GIT_TERMINAL_PROMPT", "0")
            put("LC_ALL", "C")
            if (sshCommand != null) {
                put("GIT_SSH_VARIANT", "ssh")
                put("GIT_SSH_COMMAND", sshCommand)
            }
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

private fun readBounded(stream: InputStream, limit: Int): ByteArray = stream.use {
    val bytes = it.readNBytes(limit + 1)
    if (bytes.size > limit) throw IOException("Git output exceeds the storage limit")
    bytes
}

internal data class GitResult(val operation: String, val code: Int, val output: ByteArray, val error: ByteArray) {
    fun text(): String {
        if (code != 0) throw IOException("Git $operation failed ($code): ${error.toString(Charsets.UTF_8).trim().take(500)}")
        return output.toString(Charsets.UTF_8)
    }

    fun checked(): String = text().trimEnd()
}
