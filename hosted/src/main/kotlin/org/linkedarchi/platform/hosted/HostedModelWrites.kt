package org.linkedarchi.platform.hosted

import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import org.linkedarchi.platform.Json
import org.linkedarchi.platform.editing.EditingFailure
import org.linkedarchi.platform.editing.PublishedModelEditor
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

internal enum class ModelWriteAction(val label: String) {
    CREATE_BRANCH("model.branch.create"),
    SUBMIT("model.change.submit"),
    PREVIEW_MERGE("model.merge.preview"),
    PUBLISH("model.review.publish"),
}

internal data class ModelWriteTarget(val branchId: String? = null, val reviewId: String? = null, val versionId: String? = null)

@Service
internal class HostedModelWrites(private val registry: HostedModelRegistry, private val backends: HostedModelBackends) {
    @Transactional
    fun <T> perform(tenant: String, model: String, principal: HostedPrincipal, expectedWorkspace: String,
                    write: (PublishedModelEditor) -> T): T {
        val binding = registry.lock(tenant, model, principal)?.takeIf { it.workspaceId == expectedWorkspace } ?: missingModel()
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
        val curator = binding.role in setOf("curator", "administrator")
        val authorId = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
            .digest(Json.encode(listOf(principal.issuer, principal.subject)).toByteArray(Charsets.UTF_8)))
        return store.editor(tenant, model, "oidc-$authorId", binding.readRoles, binding.writeRoles,
            canEdit = curator || binding.role == "editor", canPublish = curator,
            selfPublish = binding.reviewPolicy == "self-publish", codec = backends.codec)
    }
}

@Service
internal class HostedEditingAudit(private val jdbc: JdbcClient) {
    fun append(operation: UUID, tenant: String, binding: HostedModelBinding, principal: HostedPrincipal,
               action: ModelWriteAction, outcome: String, target: ModelWriteTarget) {
        jdbc.sql("""
            INSERT INTO audit_events (operation_id, tenant_id, workspace_id, model_id, branch_id, review_id, version_id,
                                      actor_issuer, actor_subject, action, outcome)
            VALUES (:operation, :tenant, :workspace, :model, :branch, :review, :version, :issuer, :subject, :action, :outcome)
        """.trimIndent())
            .param("operation", operation).param("tenant", tenant).param("workspace", binding.workspaceId).param("model", binding.id)
            .param("branch", target.branchId).param("review", target.reviewId).param("version", target.versionId)
            .param("issuer", principal.issuer).param("subject", principal.subject)
            .param("action", action.label).param("outcome", outcome).update()
    }
}

internal fun missingModel(): Nothing = throw EditingFailure(404, "not_found", "The requested resource was not found.")
