package org.linkedarchi.platform.editing

import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

/** Git locations and credentials are selected by service configuration for one registered model. */
class HostedGitBinding(
    workUrl: String,
    publicationUrl: String,
    identityFile: Path,
    knownHosts: Path,
    outboxRoot: Path,
    private val modelFile: String,
    /** The service identity may write the working repository and starts each branch's working ref on delivery. */
    private val startsWorkingRefs: Boolean = false,
) {
    private val work = sshUrl(workUrl)
    private val publication = sshUrl(publicationUrl)
    private val ssh = listOf(
        "ssh", "-F", "/dev/null", "-i", credentialFile(identityFile),
        "-o", "UserKnownHostsFile=\"${credentialFile(knownHosts)}\"",
        "-o", "GlobalKnownHostsFile=/dev/null", "-o", "StrictHostKeyChecking=yes",
        "-o", "BatchMode=yes", "-o", "IdentitiesOnly=yes", "-o", "IdentityAgent=none",
        "-o", "PreferredAuthentications=publickey", "-o", "ClearAllForwardings=yes",
        "-o", "ConnectTimeout=5",
    ).joinToString(" ", transform = ::shellArgument)
    internal val outbox = GitOutbox(outboxRoot, modelFile)

    /**
     * Reads the model at [commit], the newest commit on the branch's working ref, as a change of the head version
     * [base]. The commit has to come after the delivery of that version, or after the commit that the version was
     * submitted from. An editor who saves again while a submission is reviewed continues from the submitted commit.
     */
    internal fun read(key: ModelKey, branch: Branch, base: Version, commit: String): String {
        if (!gitObjectId.matches(commit)) invalidGitChange("An exact Git commit ID is required.")
        val delivery = outbox.publishedCommit(key, base.id)
            ?: invalidGitChange("Deliver the current branch head before submitting Git changes.")
        val outbound = checkNotNull(outbox.repository(key))
        val published = "refs/heads/published/${branch.name}"
        if (tip(outbound, publication, published) != delivery)
            refChanged("The protected Git ref differs from the current branch head. Deliver the current version and retry.")

        return scratch { repo ->
            runGit(repo, listOf("init", "--bare", "--template=", "--quiet")).checked()
            // The repository borrows the deliveries from the outbox, so the fetch transfers only the commits after them.
            Files.writeString(repo.resolve("objects/info/alternates"), "${outbound.resolve("objects")}\n")
            val working = "refs/heads/work/${branch.name}"
            if (tip(repo, work, working) != commit)
                invalidGitChange("The commit must be the current tip of the bound Git working ref.")
            if (network(repo, "fetch", "--no-tags", "--no-recurse-submodules", "--no-write-fetch-head",
                    "--depth=$SUBMITTED_HISTORY", "--", work, "$working:$SCRATCH_REF").code != 0) unavailable()
            if (readGitRef(repo, SCRATCH_REF) != commit)
                invalidGitChange("The Git working ref changed during submission. Submit its current tip.")
            readCommittedGitModel(repo, commit, modelFile, setOfNotNull(delivery, base.gitCommit))
        }
    }

    /**
     * What the forge holds for one branch. The working ref is `absent`, `current` (the delivered head: nothing to
     * submit), `behind` (an earlier delivery or a reviewed submission) or `ahead` (a commit not reviewed yet).
     */
    internal fun status(key: ModelKey, branch: Branch, reviewed: Set<String>): Map<String, Any> {
        val delivery = outbox.publishedCommit(key, branch.headVersion)
        val outbound = outbox.repository(key)
        val (published, working) = scratch { repo ->
            runGit(repo, listOf("init", "--bare", "--template=", "--quiet")).checked()
            tip(repo, publication, publishedRef(branch)) to tip(repo, work, workingRef(branch))
        }
        val delivered = delivery != null && delivery == published
        return buildMap {
            put("branchId", branch.id)
            put("headVersion", branch.headVersion)
            put("publicationRepository", publication)
            put("publicationRef", publishedRef(branch))
            published?.let { put("publishedCommit", it) }
            put("delivered", delivered)
            put("workingRepository", work)
            put("workingRef", workingRef(branch))
            working?.let { put("workingCommit", it) }
            put("startsWorkingRef", startsWorkingRefs)
            put("modelFile", modelFile)
            put("workingState", when {
                working == null -> "absent"
                delivered && working == delivery -> "current"
                working in reviewed || (outbound != null && published != null && isGitAncestor(outbound, working, published)) -> "behind"
                else -> "ahead"
            })
        }
    }

    internal fun deliver(
        key: ModelKey, branch: Branch, version: (String) -> Version, manifest: (Version) -> Map<String, Any>,
        reviewed: () -> Set<String> = ::emptySet,
    ): Map<String, Any> {
        val prepared = outbox.publish(key, branch, version, manifest)
        val repo = checkNotNull(outbox.repository(key))
        val ref = "refs/heads/published/${branch.name}"
        val commit = prepared.gitCommit
        val previous = tip(repo, publication, ref)
        if (previous != commit) {
            if (previous != null && runGit(repo, listOf("merge-base", "--is-ancestor", previous, commit)).code != 0)
                refChanged("The protected Git ref diverges from the published version history.")
            // The ancestry test enforces fast-forward. The lease also detects a concurrent ref change.
            val push = network(repo, "push", "--no-follow-tags", "--force-with-lease=$ref:${previous.orEmpty()}",
                "--", publication, "$commit:$ref")
            val confirmed = tip(repo, publication, ref)
            if (confirmed != commit) {
                if (confirmed != previous || push.code == 0) refChanged("The protected Git ref changed during delivery.")
                unavailable()
            }
        }
        if (startsWorkingRefs) startWorking(repo, workingRef(branch), commit, reviewed)
        // The receipt names what a repeat delivery of this head returns again; the working ref's tip is in the status.
        return prepared.json() + mapOf(
            "gitRef" to ref, "gitRepository" to publication, "workingRef" to workingRef(branch), "workingRepository" to work,
        )
    }

    /**
     * Starts the working ref at the delivered commit, so that an editor's next commit follows the published version.
     * The ref moves only from nothing, an earlier delivery or a reviewed submission: work not reviewed yet stays.
     * The delivery stands when the forge refuses or cannot be reached; the branch status then shows the ref as it is.
     */
    private fun startWorking(repo: Path, ref: String, commit: String, reviewed: () -> Set<String>) {
        try {
            val current = tip(repo, work, ref)
            if (current == commit || (current != null && current !in reviewed() && !isGitAncestor(repo, current, commit))) return
            network(repo, "push", "--no-follow-tags", "--force-with-lease=$ref:${current.orEmpty()}", "--", work, "$commit:$ref")
        } catch (_: EditingFailure) {
        }
    }

    private fun publishedRef(branch: Branch) = "refs/heads/published/${branch.name}"
    private fun workingRef(branch: Branch) = "refs/heads/work/${branch.name}"

    private fun tip(repo: Path, url: String, ref: String): String? {
        val result = network(repo, "ls-remote", "--refs", "--exit-code", "--", url, ref)
        if (result.code == 2) return null
        if (result.code != 0) unavailable()
        val fields = result.checked().split('\t')
        return fields.firstOrNull()?.takeIf { fields.size == 2 && fields[1] == ref && gitObjectId.matches(it) }
            ?: unavailable()
    }

    private fun network(repo: Path, vararg args: String): GitResult =
        try { runGit(repo, args.toList(), sshCommand = ssh) } catch (_: IOException) { unavailable() }

    private companion object {
        const val SCRATCH_REF = "refs/heads/fetched"

        /** Maximum depth of the history that is searched, from a submitted commit back, for the version it starts from. */
        const val SUBMITTED_HISTORY = 1000
        val account = Regex("[A-Za-z0-9][A-Za-z0-9_.-]*")
        val pathPart = Regex("[A-Za-z0-9][A-Za-z0-9_.-]*")

        fun sshUrl(value: String): String {
            val url = URI(value)
            require(url.scheme == "ssh" && url.host != null && url.rawUserInfo?.let(account::matches) == true &&
                (url.port == -1 || url.port in 1..65535) && url.rawFragment == null && url.rawQuery == null &&
                url.rawPath?.let { it.startsWith("/") && it.drop(1).split('/').all(pathPart::matches) } == true) {
                "A hosted Git repository must be a fixed ssh://user@host/repository URL."
            }
            return value
        }

        fun credentialFile(path: Path): String = path.toRealPath().also {
            require(Files.isRegularFile(it) && Files.isReadable(it)) { "The hosted Git credentials must be readable files." }
        }.toString().also {
            require(it.none { character -> character in "\\\"\r\n\t%" }) { "Invalid hosted Git credential path." }
        }

        fun shellArgument(value: String) = "'${value.replace("'", "'\\''")}'"
        fun refChanged(message: String): Nothing = throw EditingFailure(409, "git_reference_changed", message)
        fun unavailable(): Nothing = throw EditingFailure(503, "unavailable", "The configured Git service could not complete the request.")
    }
}
