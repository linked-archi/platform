package org.linkedarchi.platform.hosted

import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service

internal val hostedGraphRoles = setOf("model", "semantic", "views", "provenance")

data class HostedModelBinding(
    val id: String,
    val workspaceId: String,
    val modelIri: String,
    val backend: String,
    val role: String,
    val reviewPolicy: String,
    val editingEnabled: Boolean,
    val readRoles: Set<String>,
    val writeRoles: Set<String>,
    val sourceBranchId: String? = null,
) {
    internal val canReview get() = role == "curator" || role == "administrator"
    internal val canDraft get() = canReview || role == "editor"

    /** An analyst shares report definitions and searches with the other members, which a viewer cannot (PD-32). */
    internal val canShare get() = canDraft || role == "analyst"
}

@Service
class HostedModelRegistry(private val jdbc: JdbcClient) {
    fun list(tenantId: String, workspaceId: String, principal: HostedPrincipal): List<HostedModelBinding> =
        scopedBindings(SELECT_READABLE + " AND b.workspace_id = :workspaceId ORDER BY b.model_id", tenantId, principal)
            .param("workspaceId", workspaceId).query(MODEL_BINDING).list()

    /** Returns the first model that the account can read in the tenant, by workspace and identifier. */
    fun first(tenantId: String, principal: HostedPrincipal): HostedModelBinding? =
        scopedBindings(SELECT_READABLE + " ORDER BY b.workspace_id, b.model_id LIMIT 1", tenantId, principal)
            .query(MODEL_BINDING).optional().orElse(null)

    fun find(tenantId: String, modelId: String, principal: HostedPrincipal): HostedModelBinding? =
        scopedBindings(SELECT_READABLE + " AND b.model_id = :modelId", tenantId, principal)
            .param("modelId", modelId).query(MODEL_BINDING).optional().orElse(null)

    /** Called with an open transaction before an operation can change the model backend. */
    internal fun lock(tenantId: String, modelId: String, principal: HostedPrincipal): HostedModelBinding? {
        val locked = scopedBindings("""
            SELECT b.model_id $JOIN_MEMBERSHIP
             WHERE $SCOPED_PRINCIPAL AND b.model_id = :modelId
             FOR UPDATE OF b FOR SHARE OF m, w
        """.trimIndent(), tenantId, principal).param("modelId", modelId).query(String::class.java).optional()
        if (locked.isEmpty) return null
        scopedBindings("""
            SELECT g.model_id FROM hosted_model_graph_grants g
             WHERE g.tenant_id = :tenantId AND g.model_id = :modelId AND g.issuer = :issuer AND g.subject = :subject
             FOR SHARE OF g
        """.trimIndent(), tenantId, principal).param("modelId", modelId).query(String::class.java).optional()
        return find(tenantId, modelId, principal)
    }

    /**
     * Called with an open transaction before a change to a record that the platform keeps beside a model, such as a
     * search (PD-32). Returns the model as [find] does, and locks its workspace for reading until the transaction ends.
     * Every change to a role or to the access to a model locks the workspace for writing first, so the account keeps its
     * role and its access while the record changes.
     *
     * [adding] says that the change adds a record. A new record refers to the model's row, so the database locks that
     * row against removal when the record is written. That lock is taken here instead, before the workspace is locked,
     * because every other request locks a model before its workspace. Two requests that took the two locks in
     * different orders could wait for each other, and the database would then end one of them with an error.
     *
     * A change to the model holds the model's row while it validates and stores a version, which can take seconds. So a
     * record is added after a running change to its model. The other changes to a record do not lock the model's row,
     * and do not wait for a change to the model.
     */
    internal fun lockAccess(tenantId: String, modelId: String, principal: HostedPrincipal, adding: Boolean): HostedModelBinding? {
        val locked = scopedBindings("""
            SELECT b.model_id $JOIN_MEMBERSHIP
             WHERE $SCOPED_PRINCIPAL AND b.model_id = :modelId
             ${if (adding) "FOR KEY SHARE OF b " else ""}FOR SHARE OF w
        """.trimIndent(), tenantId, principal).param("modelId", modelId).query(String::class.java).optional()
        return if (locked.isEmpty) null else find(tenantId, modelId, principal)
    }

    /**
     * Whether [account] is a person who is a member of the workspace. Only such an account keeps records of its own
     * beside a model, so a record that is no longer shared can go back to such an author only (PD-33). Call it after
     * [lock] or [lockAccess], which keep the members of the workspace as they are until the transaction ends.
     */
    internal fun hasMember(tenantId: String, workspaceId: String, account: HostedPrincipal): Boolean =
        !account.isService && jdbc.sql("""
            SELECT EXISTS (SELECT 1 FROM workspace_memberships
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND issuer = :issuer AND subject = :subject)
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .param("issuer", account.issuer).param("subject", account.subject).query(Boolean::class.javaObjectType).single()

    private fun scopedBindings(sql: String, tenantId: String, principal: HostedPrincipal): JdbcClient.StatementSpec =
        jdbc.sql(sql).param("tenantId", tenantId).param("issuer", principal.issuer).param("subject", principal.subject)

    private companion object {
        const val JOIN_MEMBERSHIP = """
              FROM hosted_model_bindings b
              JOIN workspaces w ON w.tenant_id = b.tenant_id AND w.id = b.workspace_id
              JOIN workspace_memberships m ON m.tenant_id = b.tenant_id AND m.workspace_id = b.workspace_id
        """
        // Every read and every change of a model asks here, so a removed model is missing for all of them (PD-30).
        const val SCOPED_PRINCIPAL = "b.tenant_id = :tenantId AND b.removed_at IS NULL AND m.issuer = :issuer AND m.subject = :subject"
        const val SELECT_READABLE = """
            SELECT b.model_id, b.workspace_id, b.model_iri, b.backend, b.editing_enabled, b.source_branch_id,
                   m.role, w.review_policy, g.read_roles, g.write_roles
              $JOIN_MEMBERSHIP
              LEFT JOIN hosted_model_graph_grants g ON g.tenant_id = b.tenant_id AND g.model_id = b.model_id
               AND g.issuer = m.issuer AND g.subject = m.subject
             WHERE $SCOPED_PRINCIPAL
               AND (cardinality(g.read_roles) > 0 OR (g.read_roles IS NULL AND NOT b.require_graph_grants
                    -- A service principal reads only what it is granted: a model bound later is not open to a key (PD-23).
                    AND m.issuer <> '$SERVICE_PRINCIPAL_ISSUER'))
        """

        val MODEL_BINDING = RowMapper { row, _ ->
            HostedModelBinding(
                row.getString("model_id"), row.getString("workspace_id"), row.getString("model_iri"),
                row.getString("backend"), row.getString("role"), row.getString("review_policy"),
                row.getBoolean("editing_enabled"),
                roles(row.getArray("read_roles")) ?: hostedGraphRoles, roles(row.getArray("write_roles")).orEmpty(),
                row.getString("source_branch_id"),
            )
        }

        fun roles(value: java.sql.Array?): Set<String>? = value?.let {
            try { (it.array as Array<*>).map { name -> name as String }.toSet() }
            finally { it.free() }
        }
    }
}
