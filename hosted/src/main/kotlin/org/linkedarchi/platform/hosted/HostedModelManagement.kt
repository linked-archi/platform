package org.linkedarchi.platform.hosted

import java.util.UUID
import org.linkedarchi.platform.editing.EditingFailure
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

internal data class ModelSettingsRequest(val editingEnabled: Boolean? = null)

/** Turns editing on for a workspace's model and removes a model, for the workspace's administrators (PD-30). */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}/models/{modelId}")
internal class HostedModelManagementApi(private val management: ModelManagement) {
    @PatchMapping
    fun update(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable modelId: String,
               principal: HostedPrincipal, @RequestBody request: ModelSettingsRequest): Map<String, Any> {
        if (request.editingEnabled != true)
            throw EditingFailure(400, "invalid_request", "Set editingEnabled to true. Only an operator turns editing off.")
        return management.enableEditing(tenantId, workspaceId, modelId, principal)
    }

    @DeleteMapping
    fun remove(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable modelId: String,
               principal: HostedPrincipal): ResponseEntity<Void> {
        management.remove(tenantId, workspaceId, modelId, principal)
        return ResponseEntity.noContent().build()
    }

    @ExceptionHandler(EditingFailure::class)
    fun refused(failure: EditingFailure): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("code" to failure.code, "message" to (failure.message ?: failure.code)))
}

/** What an administrator changes about a model besides its content, which only change sets change (PD-08, PD-30). */
@Service
internal class ModelManagement(private val jdbc: JdbcClient, private val registry: HostedModelRegistry,
                               private val backends: HostedModelBackends, private val git: HostedGitBindings,
                               private val members: WorkspaceMembers, private val audit: HostedEditingAudit) {
    private data class ManagedModel(val modelIri: String, val editingEnabled: Boolean, val requireGraphGrants: Boolean)

    /**
     * Turns editing on, and returns the model as the list of members describes it, with its IRI. If editing is on
     * already, nothing is changed.
     *
     * A model that can be edited is open only to those who have access of their own. So if the model was open to every
     * member until now, each member and each open invitation gets the access that the role allows. Those who have access
     * of their own already, or are denied the model, keep what they have. If the model was not open to every member, the
     * access stays as it is.
     */
    @Transactional
    fun enableEditing(tenantId: String, workspaceId: String, modelId: String, principal: HostedPrincipal): Map<String, Any> {
        val model = lock(tenantId, workspaceId, modelId, principal)
        if (!model.editingEnabled) {
            if (backends.codec == null)
                throw EditingFailure(503, "unavailable", "This installation has no model codec, so models cannot be edited.")
            if (!model.requireGraphGrants) members.grantModel(tenantId, workspaceId, modelId, only = null)
            jdbc.sql("""
                UPDATE hosted_model_bindings SET editing_enabled = true, require_graph_grants = true
                 WHERE tenant_id = :tenantId AND model_id = :modelId
            """.trimIndent()).param("tenantId", tenantId).param("modelId", modelId).update()
            record(tenantId, workspaceId, modelId, principal, "workspace.model.update", mapOf("editingEnabled" to "true"))
        }
        return linkedMapOf("id" to modelId, "workspaceId" to workspaceId, "modelIri" to model.modelIri,
            "editingEnabled" to true, "requireGraphGrants" to true)
    }

    /**
     * Hides the model from everybody. Its versions, its access, its shared report definitions and its searches stay, so
     * that an operator can bring it back.
     */
    @Transactional
    fun remove(tenantId: String, workspaceId: String, modelId: String, principal: HostedPrincipal) {
        lock(tenantId, workspaceId, modelId, principal)
        if (git.find(tenantId, modelId) != null)
            throw EditingFailure(409, "model_connected_to_git",
                "The installation's settings connect this model to a Git repository. An operator has to end that connection before the model can be removed.")
        // The Workspace opens Administration from a model, so an administrator without one could not add another.
        if (registry.list(tenantId, workspaceId, principal).none { it.id != modelId })
            throw EditingFailure(409, "last_model",
                "You cannot open another model in this workspace, and Administration opens from a model. Add another model first.")
        jdbc.sql("""
            UPDATE hosted_model_bindings
               SET removed_at = CURRENT_TIMESTAMP, removed_by_issuer = :issuer, removed_by_subject = :subject
             WHERE tenant_id = :tenantId AND model_id = :modelId
        """.trimIndent()).param("tenantId", tenantId).param("modelId", modelId)
            .param("issuer", principal.issuer).param("subject", principal.subject).update()
        record(tenantId, workspaceId, modelId, principal, "workspace.model.remove", emptyMap())
    }

    /**
     * Refuses an account that does not administer the workspace, and locks the model. The model is locked before the
     * workspace, as for a change to the model or to the members, so these requests wait for each other and cannot
     * block each other.
     */
    private fun lock(tenantId: String, workspaceId: String, modelId: String, principal: HostedPrincipal): ManagedModel {
        jdbc.requireModelAdministrator(tenantId, workspaceId, principal, lock = false)
        val model = jdbc.sql("""
            SELECT model_iri, editing_enabled, require_graph_grants FROM hosted_model_bindings
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND model_id = :modelId AND removed_at IS NULL
             FOR UPDATE
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId).param("modelId", modelId)
            .query { row, _ -> ManagedModel(row.getString(1), row.getBoolean(2), row.getBoolean(3)) }
            .optional().orElse(null) ?: missingModel()
        jdbc.requireModelAdministrator(tenantId, workspaceId, principal, lock = true)
        return model
    }

    private fun record(tenantId: String, workspaceId: String, modelId: String, principal: HostedPrincipal, action: String,
                       details: Map<String, String>) =
        audit.append(UUID.randomUUID(), tenantId, workspaceId, modelId, principal, action, "succeeded", ModelWriteTarget(details = details))
}
