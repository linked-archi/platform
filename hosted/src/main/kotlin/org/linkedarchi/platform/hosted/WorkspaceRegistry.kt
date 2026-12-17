package org.linkedarchi.platform.hosted

import org.linkedarchi.platform.Json
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

data class HostedPrincipal(val issuer: String, val subject: String)

data class WorkspaceMembership(val id: String, val name: String, val role: String, val reviewPolicy: String)

class WorkspaceNotFound : RuntimeException()

class WorkspaceForbidden : RuntimeException()
class WorkspacePolicyChanged : RuntimeException()

@Service
class WorkspaceRegistry(private val jdbc: JdbcClient) {
    fun list(tenantId: String, principal: HostedPrincipal): List<WorkspaceMembership> =
        memberships(SELECT_MEMBERSHIPS + " ORDER BY w.id", tenantId, principal)
            .query(WORKSPACE_MEMBERSHIP).list()

    fun find(tenantId: String, workspaceId: String, principal: HostedPrincipal): WorkspaceMembership? =
        memberships(SELECT_WORKSPACE, tenantId, principal).param("workspaceId", workspaceId)
            .query(WORKSPACE_MEMBERSHIP).optional().orElse(null)

    @Transactional
    fun update(tenantId: String, workspaceId: String, principal: HostedPrincipal, name: String?,
               policy: String?, expectedPolicy: String?): WorkspaceMembership {
        // Keep a revocation or role change from racing the authorization of this write.
        val current = memberships(SELECT_WORKSPACE + " FOR UPDATE OF m, w", tenantId, principal)
            .param("workspaceId", workspaceId).query(WORKSPACE_MEMBERSHIP).optional().orElseThrow(::WorkspaceNotFound)
        if (current.role != "administrator") throw WorkspaceForbidden()

        if (expectedPolicy != null && current.reviewPolicy != expectedPolicy) throw WorkspacePolicyChanged()
        val updated = current.copy(name = name ?: current.name, reviewPolicy = policy ?: current.reviewPolicy)
        jdbc.sql("UPDATE workspaces SET name = :name, review_policy = :policy WHERE tenant_id = :tenantId AND id = :workspaceId")
            .param("tenantId", tenantId).param("workspaceId", workspaceId)
            .param("name", updated.name).param("policy", updated.reviewPolicy).update()
        if (name != null) record(tenantId, workspaceId, principal, "workspace.rename", emptyMap())
        if (updated.reviewPolicy != current.reviewPolicy) record(tenantId, workspaceId, principal, "workspace.review-policy",
            mapOf("previous" to current.reviewPolicy, "current" to updated.reviewPolicy))
        return updated
    }

    private fun record(tenantId: String, workspaceId: String, principal: HostedPrincipal, action: String, details: Map<String, String>) {
        jdbc.sql("""
            INSERT INTO audit_events (tenant_id, workspace_id, actor_issuer, actor_subject, action, outcome, details)
            VALUES (:tenantId, :workspaceId, :issuer, :subject, :action, 'succeeded', CAST(:details AS jsonb))
        """.trimIndent())
            .param("tenantId", tenantId).param("workspaceId", workspaceId)
            .param("issuer", principal.issuer).param("subject", principal.subject)
            .param("action", action).param("details", Json.encode(details)).update()
    }

    private fun memberships(sql: String, tenantId: String, principal: HostedPrincipal): JdbcClient.StatementSpec =
        jdbc.sql(sql).param("tenantId", tenantId).param("issuer", principal.issuer).param("subject", principal.subject)

    private companion object {
        const val SELECT_MEMBERSHIPS = """
            SELECT w.id, w.name, m.role, w.review_policy
              FROM workspaces w
              JOIN workspace_memberships m ON m.tenant_id = w.tenant_id AND m.workspace_id = w.id
             WHERE w.tenant_id = :tenantId AND m.issuer = :issuer AND m.subject = :subject
        """
        const val SELECT_WORKSPACE = SELECT_MEMBERSHIPS + " AND w.id = :workspaceId"

        val WORKSPACE_MEMBERSHIP = RowMapper { row, _ ->
            WorkspaceMembership(row.getString("id"), row.getString("name"), row.getString("role"), row.getString("review_policy"))
        }
    }
}
