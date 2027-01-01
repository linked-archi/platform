package org.linkedarchi.platform.hosted

import java.security.MessageDigest
import java.util.HexFormat
import java.util.Optional
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.linkedarchi.platform.Json
import org.linkedarchi.platform.editing.EditingFailure
import org.linkedarchi.platform.editing.PublishedModelEditor
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

internal enum class ModelWriteAction(val label: String) {
    CREATE_BRANCH("model.branch.create"),
    SUBMIT("model.change.submit"),
    REFRESH_SOURCE("model.source.refresh"),
    PREVIEW_MERGE("model.merge.preview"),
    RESOLVE_MERGE("model.merge.resolve"),
    PUBLISH("model.review.publish"),
    INGEST_GIT("model.git.ingest"),
    DELIVER_GIT("model.git.deliver"),
}

internal data class ModelWriteTarget(val branchId: String? = null, val reviewId: String? = null, val versionId: String? = null,
                                     val details: Map<String, String> = emptyMap())

@Service
internal class HostedModelWrites(private val registry: HostedModelRegistry, private val backends: HostedModelBackends,
                                 private val git: HostedGitBindings, private val assetBundles: PublishedAssetBundles,
                                 private val servicePrincipals: ServicePrincipals, private val accounts: Accounts) {
    @Transactional
    fun <T> perform(tenant: String, model: String, principal: HostedPrincipal, expectedWorkspace: String, expectedReviewPolicy: String?,
                    write: (PublishedModelEditor) -> T): T {
        val binding = registry.lock(tenant, model, principal)?.takeIf { it.workspaceId == expectedWorkspace } ?: missingModel()
        if (expectedReviewPolicy != null && binding.reviewPolicy != expectedReviewPolicy)
            throw EditingFailure(409, "policy_changed", "The workspace review policy changed. Refresh the settings and retry.")
        if (!binding.editingEnabled) throw EditingFailure(403, "forbidden", "This model is read-only.")
        if (backends.codec == null) throw EditingFailure(503, "unavailable", "Hosted editing requires the model codec.")
        return write(editor(tenant, model, principal, binding))
    }

    fun read(tenant: String, model: String, principal: HostedPrincipal): PublishedModelEditor {
        val binding = registry.find(tenant, model, principal) ?: missingModel()
        return editor(tenant, model, principal, binding)
    }

    private fun editor(tenant: String, model: String, principal: HostedPrincipal, binding: HostedModelBinding): PublishedModelEditor {
        val store = backends.store(binding.backend)
            ?: throw EditingFailure(503, "unavailable", "The model storage is unavailable.")
        if (store.modelIri(tenant, model) != binding.modelIri)
            throw EditingFailure(503, "unavailable", "The model storage is unavailable.")
        // Read only when a review is answered, and each name at most once a request.
        val programs by lazy { servicePrincipals.names(tenant, binding.workspaceId) }
        val people = ConcurrentHashMap<String, Optional<String>>()
        return store.editor(tenant, model, principal.editingActorId(), binding.readRoles, binding.writeRoles,
            canEdit = binding.canDraft, canPublish = binding.canReview,
            selfPublish = binding.reviewPolicy == "self-publish", codec = backends.codec, git = git.find(tenant, model),
            sourceBranchId = binding.sourceBranchId, canRefreshSource = binding.role == "administrator",
            // A program's changes are always reviewed, also where review is optional (MOD-06, PD-23).
            optionalReview = binding.reviewPolicy == "optional" && !principal.isService,
            // The revisions of the sets the model's own workspace published: a model moves between them.
            revisions = { bundleId -> assetBundles.revision(tenant, binding.workspaceId, bundleId) },
            // A review that a program wrote carries the program's name, as its workspace's administrators set it
            // (PD-23). A review that a person wrote carries the person's name, and never the address, which only
            // administrators see (PD-31).
            authorNames = { id ->
                if (id.startsWith(SERVICE_ACTOR_PREFIX)) programs[id]
                else people.computeIfAbsent(id) { Optional.ofNullable(accounts.nameOfAuthor(it)) }.orElse(null)
            })
    }
}

/** The start of the author id of a service principal's changes. A person's starts with `oidc-` (PD-23). */
internal const val SERVICE_ACTOR_PREFIX = "svc-"

/** The editing stores, the review screen and Git tell a program's changes from a person's by the prefix (PD-23). */
internal fun HostedPrincipal.editingActorId(): String {
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(Json.encode(listOf(issuer, subject)).toByteArray(Charsets.UTF_8))
    return (if (isService) SERVICE_ACTOR_PREFIX else "oidc-") + HexFormat.of().formatHex(digest)
}

@Service
internal class HostedEditingAudit(private val jdbc: JdbcClient) {
    fun append(operation: UUID, tenant: String, binding: HostedModelBinding, principal: HostedPrincipal,
               action: ModelWriteAction, outcome: String, target: ModelWriteTarget) =
        append(operation, tenant, binding.workspaceId, binding.id, principal, action.label, outcome, target)

    fun append(operation: UUID, tenant: String, workspace: String, model: String, principal: HostedPrincipal,
               action: String, outcome: String, target: ModelWriteTarget) {
        jdbc.sql("""
            INSERT INTO audit_events (operation_id, tenant_id, workspace_id, model_id, branch_id, review_id, version_id,
                                      actor_issuer, actor_subject, action, outcome, details)
            VALUES (:operation, :tenant, :workspace, :model, :branch, :review, :version, :issuer, :subject, :action, :outcome, CAST(:details AS jsonb))
        """.trimIndent())
            .param("operation", operation).param("tenant", tenant).param("workspace", workspace).param("model", model)
            .param("branch", target.branchId).param("review", target.reviewId).param("version", target.versionId)
            .param("issuer", principal.issuer).param("subject", principal.subject)
            .param("action", action).param("outcome", outcome).param("details", Json.encode(auditDetails(target.details))).update()
    }
}

internal fun missingModel(): Nothing = throw EditingFailure(404, "not_found", "The requested resource was not found.")
