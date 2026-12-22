package org.linkedarchi.platform.hosted

import jakarta.servlet.http.HttpServletRequest
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID
import java.util.concurrent.Semaphore
import org.linkedarchi.platform.RdfStore
import org.linkedarchi.platform.editing.AdoptedAssetBundle
import org.linkedarchi.platform.editing.EditingFailure
import org.linkedarchi.platform.editing.PublishedModelEditor
import org.slf4j.LoggerFactory
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/models/{modelId}")
internal class HostedEditingApi(private val registry: HostedModelRegistry, private val writes: HostedModelWrites,
                                 private val audit: HostedEditingAudit, private val assetBundles: PublishedAssetBundles) {
    private val mutationSlots = Semaphore(2)

    @PostMapping("/branches", consumes = ["application/json"])
    fun createBranch(@PathVariable tenantId: String, @PathVariable modelId: String,
                     principal: HostedPrincipal, request: HttpServletRequest) =
        mutate(tenantId, modelId, principal, ModelWriteAction.CREATE_BRANCH, ModelWriteTarget(), request,
            setOf("name", "fromVersion")) { editor, body, _ ->
            MutationResponse(editor.createBranch(body.text("name"), body.text("fromVersion")))
        }

    @PostMapping("/branches/{branchId}/change-sets", consumes = ["application/json"])
    fun submit(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable branchId: String,
               principal: HostedPrincipal, request: HttpServletRequest) =
        mutate(tenantId, modelId, principal, ModelWriteAction.SUBMIT, ModelWriteTarget(branchId = pathId(branchId)), request,
            setOf("baseVersion", "removed", "added"), setOf("message", "origin", "assetBundle")) { editor, body, mutation ->
            val removed = body.path("removed").part()
            val added = body.path("added").part()
            val message = if (body.has("message")) body.text("message") else null
            val origin = if (body.has("origin")) body.text("origin") else "workspace"
            // A change set that names a metamodel set puts the model on it: one its own workspace published.
            val adopt = if (body.has("assetBundle")) body.path("assetBundle").adoptedSet() else null
            if (adopt != null && assetBundles.pin(tenantId, mutation.workspaceId, adopt.id) != adopt.sha256)
                throw EditingFailure(422, "invalid_change_set", "The workspace of this model has not published that metamodel set.")
            MutationResponse(editor.submit(branchId, body.text("baseVersion"), removed.first, removed.second, added.first, added.second,
                origin, message, adopt))
        }

    @PostMapping("/branches/{branchId}/source-refresh", consumes = ["application/json"])
    fun refreshSource(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable branchId: String,
                      principal: HostedPrincipal, request: HttpServletRequest) =
        mutate(tenantId, modelId, principal, ModelWriteAction.REFRESH_SOURCE, ModelWriteTarget(branchId = pathId(branchId)), request,
            setOf("expectedHeadVersion", "sourceRevision", "snapshot")) { editor, body, _ ->
            val (trig, sha256) = body.path("snapshot").part()
            MutationResponse(editor.refreshSource(branchId, body.text("expectedHeadVersion"), body.text("sourceRevision"), trig, sha256))
        }

    @PostMapping("/branches/{branchId}/merges", consumes = ["application/json"])
    fun merge(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable branchId: String,
              principal: HostedPrincipal, request: HttpServletRequest) =
        mutate(tenantId, modelId, principal, ModelWriteAction.PREVIEW_MERGE, ModelWriteTarget(branchId = pathId(branchId)), request,
            setOf("sourceBranchId", "sourceVersion", "expectedHeadVersion")) { editor, body, _ ->
            MutationResponse(editor.previewMerge(branchId, body.text("sourceBranchId"), body.text("expectedHeadVersion"), body.text("sourceVersion")))
        }

    @PostMapping("/branches/{branchId}/git", consumes = ["application/json"])
    fun ingestGit(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable branchId: String,
                  principal: HostedPrincipal, request: HttpServletRequest) =
        mutate(tenantId, modelId, principal, ModelWriteAction.INGEST_GIT, ModelWriteTarget(branchId = pathId(branchId)), request,
            setOf("expectedHeadVersion", "gitCommit")) { editor, body, _ ->
            MutationResponse(editor.ingestGit(branchId, body.text("expectedHeadVersion"), body.text("gitCommit")))
        }

    @PostMapping("/branches/{branchId}/git-publication", consumes = ["application/json"])
    fun deliverGit(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable branchId: String,
                   principal: HostedPrincipal, request: HttpServletRequest) =
        mutate(tenantId, modelId, principal, ModelWriteAction.DELIVER_GIT, ModelWriteTarget(branchId = pathId(branchId)), request,
            setOf("expectedHeadVersion")) { editor, body, _ ->
            MutationResponse(editor.deliverGit(branchId, body.text("expectedHeadVersion")))
        }

    @GetMapping("/branches/{branchId}/git")
    fun gitStatus(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable branchId: String,
                  principal: HostedPrincipal) = writes.read(tenantId, modelId, principal).gitStatus(branchId)

    @GetMapping("/branches/{branchId}/reviews")
    fun listReviews(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable branchId: String,
                    principal: HostedPrincipal) =
        mapOf("reviews" to writes.read(tenantId, modelId, principal).listReviews(branchId))

    /**
     * Lists the branch's versions for History, newest first (PD-24). The page size is [limit] versions, 20 when it is
     * not given. [before] is the `next` of the page before, and [element] an element's IRI.
     */
    @GetMapping("/branches/{branchId}/versions")
    fun listVersions(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable branchId: String,
                     @RequestParam(name = "element", required = false) element: String?,
                     @RequestParam(name = "before", required = false) before: String?,
                     @RequestParam(name = "limit", required = false) limit: String?,
                     principal: HostedPrincipal) =
        // The limit is read here, because a value Spring cannot convert would be answered as a failure of the service.
        writes.read(tenantId, modelId, principal).versions(branchId, element, before,
            limit?.let { it.toIntOrNull() ?: invalid() } ?: DEFAULT_HISTORY_PAGE)

    @GetMapping("/reviews/{reviewId}")
    fun review(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable reviewId: String,
               principal: HostedPrincipal) = writes.read(tenantId, modelId, principal).getReview(reviewId)

    @PostMapping("/reviews/{reviewId}/resolve", consumes = ["application/json"])
    fun resolveMerge(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable reviewId: String,
                     principal: HostedPrincipal, request: HttpServletRequest) =
        mutate(tenantId, modelId, principal, ModelWriteAction.RESOLVE_MERGE, ModelWriteTarget(reviewId = pathId(reviewId)), request,
            setOf("expectedHeadVersion", "expectedSourceHeadVersion", "choices")) { editor, body, _ ->
            MutationResponse(editor.resolveMerge(reviewId, body.text("expectedHeadVersion"),
                body.text("expectedSourceHeadVersion"), body.path("choices").resolutionChoices()))
        }

    @GetMapping("/reviews/{reviewId}/rdf", produces = ["application/trig"])
    fun reviewRdf(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable reviewId: String,
                  principal: HostedPrincipal) = ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("application/trig; charset=UTF-8"))
        .body(writes.read(tenantId, modelId, principal).reviewRdf(reviewId).toByteArray(UTF_8))

    @PostMapping("/reviews/{reviewId}/publish", consumes = ["application/json"])
    fun publish(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable reviewId: String,
                principal: HostedPrincipal, request: HttpServletRequest) =
        mutate(tenantId, modelId, principal, ModelWriteAction.PUBLISH, ModelWriteTarget(reviewId = pathId(reviewId)), request,
            setOf("expectedHeadVersion", "candidateSha256"), setOf("mode")) { editor, body, mutation ->
            val direct = body.has("mode")
            if (direct && body.text("mode") != "direct") invalid()
            // A program's changes are always reviewed, also where review is optional (MOD-06, PD-23).
            if (direct && mutation.principal.isService)
                throw EditingFailure(403, "review_policy", "A change made with a key is reviewed and published by a person.")
            val publication = editor.publish(reviewId, body.text("expectedHeadVersion"), body.digest("candidateSha256"),
                mutation.operation, direct)
            MutationResponse(publication.manifest, publication.branchId, repeated = !publication.created,
                assets = publication.assetDetails)
        }

    /**
     * [assets] is what the audit entry of a publication says of the assets its version pins: the metamodel set it
     * put the model on, and the bundled set where it is another one than that of the version before.
     */
    private data class MutationResponse(val body: Map<String, Any>, val publishedBranch: String? = null, val repeated: Boolean = false,
                                        val assets: Map<String, String> = emptyMap())

    /** What a mutation is given beside its request: its audit operation, the workspace its model is bound to, its principal. */
    private class Mutation(val operation: UUID, val workspaceId: String, val principal: HostedPrincipal)

    private fun mutate(tenant: String, model: String, principal: HostedPrincipal, action: ModelWriteAction, target: ModelWriteTarget,
                       request: HttpServletRequest, required: Set<String>, optional: Set<String> = emptySet(),
                       apply: (PublishedModelEditor, JsonNode, Mutation) -> MutationResponse): ResponseEntity<Map<String, Any>> {
        val binding = registry.find(tenant, model, principal) ?: missingModel()
        if (!mutationSlots.tryAcquire()) throw EditingFailure(503, "unavailable", "Model editing is busy. Retry shortly.")
        try {
            val operation = UUID.randomUUID()
            // Decode before locking, retaining failures so every recognized attempt still has an audit outcome.
            val input = try { Result.success(readBody(request, required, optional)) }
                catch (failure: Exception) { Result.failure(failure) }
            val policy = binding.reviewPolicy.takeIf { action == ModelWriteAction.PUBLISH }
            val audited = if (policy == null) {
                // A submission that adopts a metamodel set says which, from its first audit entry on.
                val adopted = input.getOrNull()?.takeIf { action == ModelWriteAction.SUBMIT }?.path("assetBundle")?.path("id")
                    ?.takeIf { it.isString }?.stringValue()?.takeIf(publishedBundleId::matches)
                if (adopted == null) target else target.copy(details = mapOf("assetBundle" to adopted))
            } else {
                val body = input.getOrNull()
                val mode = when {
                    body == null -> "invalid"
                    !body.has("mode") -> "review"
                    body.path("mode").asString("") == "direct" -> "direct"
                    else -> "invalid"
                }
                target.copy(details = mapOf("reviewPolicy" to policy, "mode" to mode))
            }
            audit.append(operation, tenant, binding, principal, action, "started", audited)
            val response = try {
                val body = input.getOrThrow()
                writes.perform(tenant, model, principal, binding.workspaceId, policy) { editor ->
                    val result = apply(editor, body, Mutation(operation, binding.workspaceId, principal))
                    // Recovery uses the same model lock as the live publication and its audit outcome.
                    if (action == ModelWriteAction.PUBLISH) recordOutcome(operation, tenant, binding, principal, action, audited, result)
                    result
                }
            } catch (failure: Exception) {
                val rejected = failure is EditingFailure && failure.status in 400..499
                audit.append(operation, tenant, binding, principal, action, if (rejected) "rejected" else "failed", audited)
                throw failure
            }
            if (action != ModelWriteAction.PUBLISH) recordOutcome(operation, tenant, binding, principal, action, audited, response)
            return ResponseEntity.status(201).body(response.body)
        } finally {
            mutationSlots.release()
        }
    }

    private fun recordOutcome(operation: UUID, tenant: String, binding: HostedModelBinding, principal: HostedPrincipal,
                              action: ModelWriteAction, target: ModelWriteTarget, response: MutationResponse) {
        val result = response.body
        val outcome = when {
            response.repeated -> "repeated"
            result["state"] == "blocked" -> "blocked"
            result["state"] == "conflicted" -> "conflicted"
            else -> "succeeded"
        }
        val resource = when (action) {
            ModelWriteAction.CREATE_BRANCH -> ModelWriteTarget(branchId = result["id"] as String, versionId = result["headVersion"] as String)
            // The publication of an adoption names the set the version now pins, and one made on a newer bundled
            // set than the version before names both.
            ModelWriteAction.PUBLISH -> target.copy(branchId = response.publishedBranch, versionId = result["id"] as String,
                details = target.details + response.assets)
            ModelWriteAction.DELIVER_GIT -> target.copy(versionId = result["versionId"] as String)
            else -> target.copy(branchId = result["branchId"] as String, reviewId = result["id"] as String,
                versionId = result["targetVersion"] as String)
        }
        audit.append(operation, tenant, binding, principal, action, outcome, resource)
    }

    @ExceptionHandler(EditingFailure::class)
    fun editingFailure(failure: EditingFailure): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("code" to failure.code, "message" to (failure.message ?: failure.code)))

    @ExceptionHandler(Exception::class)
    fun unavailable(failure: Exception): ResponseEntity<Map<String, String>> {
        logger.warn("Hosted model editing failed ({}, cause {})", failure.javaClass.simpleName, failure.cause?.javaClass?.simpleName)
        return editingFailure(EditingFailure(503, "unavailable", "The editing operation could not complete."))
    }

    private companion object {
        val logger = LoggerFactory.getLogger(HostedEditingApi::class.java)
        val json = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        val id = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        val sha256 = Regex("[a-f0-9]{64}")

        /** Number of versions on a page of History when the request does not say. */
        const val DEFAULT_HISTORY_PAGE = 20

        fun pathId(value: String): String = if (id.matches(value)) value else missingModel()
        fun invalid(): Nothing = throw EditingFailure(422, "invalid_change_set", "The request does not match the editing contract.")

        fun readBody(request: HttpServletRequest, required: Set<String>, optional: Set<String>): JsonNode {
            val limit = RdfStore.MAX_RDF_BYTES.toInt()
            if (request.contentLengthLong > limit) invalid()
            val bytes = request.inputStream.readNBytes(limit + 1)
            if (bytes.size > limit) invalid()
            val body = try { json.readTree(UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()) }
                catch (_: CharacterCodingException) { invalid() }
                catch (_: JacksonException) { invalid() }
            if (body == null || !body.isObject || !body.propertyNames().containsAll(required) ||
                body.propertyNames().any { it !in required && it !in optional }) invalid()
            return body
        }

        fun JsonNode.text(name: String): String = try { path(name).stringValue() ?: invalid() }
            catch (_: JacksonException) { invalid() }
        fun JsonNode.digest(name: String): String = text(name).takeIf(sha256::matches) ?: invalid()
        fun JsonNode.resolutionChoices(): Map<String, String> {
            if (!isArray || size() !in 1..128) invalid()
            val choices = values().associate { choice ->
                if (!choice.isObject || choice.propertyNames().toSet() != setOf("id", "side")) invalid()
                val side = choice.text("side")
                if (side != "target" && side != "source") invalid()
                choice.digest("id") to side
            }
            if (choices.size != size()) invalid()
            return choices
        }
        fun JsonNode.part(): Pair<String, String> {
            if (!isObject || propertyNames().toSet() != setOf("trig", "sha256")) invalid()
            return text("trig") to digest("sha256")
        }
        /** A published set, by the identifier and the pin the list of the workspace's sets gives it. */
        fun JsonNode.adoptedSet(): AdoptedAssetBundle {
            if (!isObject || propertyNames().toSet() != setOf("id", "sha256")) invalid()
            return AdoptedAssetBundle(text("id").takeIf(publishedBundleId::matches) ?: invalid(), digest("sha256"))
        }
    }
}
