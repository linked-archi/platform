package org.linkedarchi.platform.editing

import java.util.UUID

data class PublishedModelPublication(val manifest: Map<String, Any>, val branchId: String, val created: Boolean)

/** Editing operations scoped to one model and one request's authenticated actor and grants. */
class PublishedModelEditor internal constructor(
    private val service: EditingService,
    private val key: ModelKey,
    private val actor: Editor,
    private val git: HostedGitBinding? = null,
) {
    fun createBranch(name: String, fromVersion: String): Map<String, Any> =
        service.createBranch(key, actor, name, requestId(fromVersion)).json(key)

    fun submit(branchId: String, baseVersion: String, removed: String, removedSha256: String, added: String,
               addedSha256: String, origin: String, message: String? = null): Map<String, Any> {
        if (origin != "workspace") throw EditingFailure(422, "invalid_change_set", "This edit must use the workspace origin.")
        val review = service.submit(key, actor, pathId(branchId), requestId(baseVersion), removed, removedSha256,
            added, addedSha256, origin, message)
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

    fun getReview(id: String): Map<String, Any> = service.getReview(key, actor, pathId(id))

    fun resolveMerge(id: String, expectedHeadVersion: String, expectedSourceHeadVersion: String,
                     choices: Map<String, String>): Map<String, Any> =
        service.resolveMerge(key, actor, pathId(id), requestId(expectedHeadVersion), requestId(expectedSourceHeadVersion), choices).json(key)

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

    private fun pathId(id: String): String = id.takeIf(editingId::matches)
        ?: throw EditingFailure(404, "not_found", "The requested resource was not found.")

    private fun requestId(id: String): String = id.takeIf(editingId::matches)
        ?: throw EditingFailure(422, "invalid_change_set", "The request contains an invalid editing identifier.")
}
