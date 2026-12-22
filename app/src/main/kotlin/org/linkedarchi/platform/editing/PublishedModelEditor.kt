package org.linkedarchi.platform.editing

import java.util.UUID

/**
 * [adopted] is the identifier of the metamodel set the published change put the model on, when it adopted one.
 * [bundledAssets] is the bundled set the version records, by its SHA-256, when the change adopted a set or the
 * bundled set is another one than that of the version it follows; [previousBundledAssets] is then that earlier one.
 */
data class PublishedModelPublication(val manifest: Map<String, Any>, val branchId: String, val created: Boolean,
                                     val adopted: String? = null, val bundledAssets: String? = null,
                                     val previousBundledAssets: String? = null) {
    /** What the audit record of the publication says of the assets the version pins. */
    val assetDetails: Map<String, String> get() = publicationAssetDetails(adopted, bundledAssets, previousBundledAssets)
}

internal fun publicationAssetDetails(adopted: String?, bundled: String?, previous: String?): Map<String, String> = buildMap {
    adopted?.let { put("assetBundle", it) }
    bundled?.let { put("bundledAssetsSha256", it) }
    previous?.let { put("previousBundledAssetsSha256", it) }
}

/** A metamodel set a change set adopts, by the identifier and the pin its publication answered. */
data class AdoptedAssetBundle(val id: String, val sha256: String)

/** Editing operations scoped to one model and one request's authenticated actor and grants. */
class PublishedModelEditor internal constructor(
    private val service: EditingService,
    private val key: ModelKey,
    private val actor: Editor,
    private val git: HostedGitBinding? = null,
) {
    fun createBranch(name: String, fromVersion: String): Map<String, Any> =
        service.createBranch(key, actor, name, requestId(fromVersion)).json(key)

    /** [adopt] is a set the caller has found to be one this model may take: the change puts the model on it. */
    fun submit(branchId: String, baseVersion: String, removed: String, removedSha256: String, added: String,
               addedSha256: String, origin: String, message: String? = null, adopt: AdoptedAssetBundle? = null): Map<String, Any> {
        if (origin != "workspace") throw EditingFailure(422, "invalid_change_set", "This edit must use the workspace origin.")
        val assets = adopt?.let {
            if (!editingId.matches(it.id) || !sha256Pattern.matches(it.sha256))
                throw EditingFailure(422, "invalid_change_set", "The request names an invalid metamodel set.")
            AssetBundle(it.id, it.sha256)
        }
        val review = service.submit(key, actor, pathId(branchId), requestId(baseVersion), removed, removedSha256,
            added, addedSha256, origin, message, assets)
        return service.getReview(key, actor, review.id)
    }

    fun refreshSource(branchId: String, expectedHeadVersion: String, sourceRevision: String, trig: String, sha256: String): Map<String, Any> {
        val review = service.refreshSource(key, actor, pathId(branchId), requestId(expectedHeadVersion), sourceRevision, trig, sha256)
        return service.getReview(key, actor, review.id)
    }

    fun previewMerge(targetBranch: String, sourceBranch: String, targetVersion: String, sourceVersion: String): Map<String, Any> {
        val review = service.previewMerge(key, actor, pathId(targetBranch), requestId(sourceBranch),
            requestId(targetVersion), requestId(sourceVersion))
        return service.getReview(key, actor, review.id)
    }

    fun listReviews(branchId: String): List<Map<String, Any>> = service.listReviews(key, actor, pathId(branchId))

    /**
     * Lists the versions of a branch for History (PD-24): at most [limit] of them, after version [before] when it is
     * given, and with [element] only those that changed that element.
     */
    fun versions(branchId: String, element: String?, before: String?, limit: Int): Map<String, Any> =
        service.versions(key, actor, pathId(branchId), element, before?.let(::requestId), limit)

    fun getReview(id: String): Map<String, Any> = service.getReview(key, actor, pathId(id))

    fun resolveMerge(id: String, expectedHeadVersion: String, expectedSourceHeadVersion: String,
                     choices: Map<String, String>): Map<String, Any> =
        service.reviewJson(key, service.resolveMerge(key, actor, pathId(id), requestId(expectedHeadVersion),
            requestId(expectedSourceHeadVersion), choices))

    fun reviewRdf(id: String): String = service.reviewRdf(key, actor, pathId(id))

    fun publish(id: String, expectedHeadVersion: String, candidateSha256: String,
                operationId: UUID? = null, direct: Boolean = false): PublishedModelPublication =
        service.publishVersion(key, actor, pathId(id), requestId(expectedHeadVersion), candidateSha256, operationId, direct)

    fun ingestGit(branchId: String, expectedHeadVersion: String, gitCommit: String): Map<String, Any> {
        val binding = git ?: throw EditingFailure(404, "not_found", "The model has no registered Git binding.")
        val review = service.ingestHostedGit(key, actor, pathId(branchId), requestId(expectedHeadVersion), gitCommit, binding)
        return service.getReview(key, actor, review.id)
    }

    fun deliverGit(branchId: String, expectedHeadVersion: String): Map<String, Any> =
        service.deliverHostedGit(key, actor, pathId(branchId), requestId(expectedHeadVersion),
            git ?: throw EditingFailure(404, "not_found", "The model has no registered Git binding."))

    fun gitStatus(branchId: String): Map<String, Any> =
        service.hostedGitStatus(key, actor, pathId(branchId),
            git ?: throw EditingFailure(404, "not_found", "The model has no registered Git binding."))

    private fun pathId(id: String): String = id.takeIf(editingId::matches)
        ?: throw EditingFailure(404, "not_found", "The requested resource was not found.")

    private fun requestId(id: String): String = id.takeIf(editingId::matches)
        ?: throw EditingFailure(422, "invalid_change_set", "The request contains an invalid editing identifier.")
}
