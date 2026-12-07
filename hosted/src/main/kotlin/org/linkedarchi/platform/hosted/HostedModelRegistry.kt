package org.linkedarchi.platform.hosted

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service

data class HostedModelBinding(
    val id: String,
    val workspaceId: String,
    val modelIri: String,
    val backend: String,
    val role: String,
)

@Service
class HostedModelRegistry(private val jdbc: JdbcClient) {
    fun list(tenantId: String, workspaceId: String, principal: HostedPrincipal): List<HostedModelBinding> =
        scopedBindings(SELECT_BINDINGS + " AND b.workspace_id = :workspaceId ORDER BY b.model_id", tenantId, principal)
            .param("workspaceId", workspaceId).query(MODEL_BINDING).list()

    fun find(tenantId: String, modelId: String, principal: HostedPrincipal): HostedModelBinding? =
        scopedBindings(SELECT_BINDINGS + " AND b.model_id = :modelId", tenantId, principal)
            .param("modelId", modelId).query(MODEL_BINDING).optional().orElse(null)

    private fun scopedBindings(sql: String, tenantId: String, principal: HostedPrincipal): JdbcClient.StatementSpec =
        jdbc.sql(sql).param("tenantId", tenantId).param("issuer", principal.issuer).param("subject", principal.subject)

    private companion object {
        const val SELECT_BINDINGS = """
            SELECT b.model_id, b.workspace_id, b.model_iri, b.backend, m.role
              FROM hosted_model_bindings b
              JOIN workspace_memberships m ON m.tenant_id = b.tenant_id AND m.workspace_id = b.workspace_id
             WHERE b.tenant_id = :tenantId AND m.issuer = :issuer AND m.subject = :subject
        """

        val MODEL_BINDING = RowMapper { row, _ ->
            HostedModelBinding(
                row.getString("model_id"), row.getString("workspace_id"), row.getString("model_iri"),
                row.getString("backend"), row.getString("role"),
            )
        }
    }
}
