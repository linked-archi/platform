package org.linkedarchi.platform.hosted

import java.util.UUID
import org.linkedarchi.platform.Json
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

internal data class PendingPublication(
    val auditId: Long,
    val operationId: UUID,
    val tenantId: String,
    val workspaceId: String,
    val modelId: String,
    val reviewId: String,
    val principal: HostedPrincipal,
)

@Service
internal class HostedPublicationRecovery(private val jdbc: JdbcClient, private val recovery: HostedPublicationReconciliation) {
    private var afterId = 0L

    @Scheduled(fixedDelay = 30_000)
    @Synchronized
    fun runBatch() {
        val pending = jdbc.sql("""
            SELECT s.id, s.operation_id, s.tenant_id, s.workspace_id, s.model_id, s.review_id, s.actor_issuer, s.actor_subject
              FROM audit_publication_pending p
              JOIN audit_events s ON s.tenant_id = p.tenant_id AND s.id = p.audit_id
             WHERE p.audit_id > :afterId
             ORDER BY p.audit_id LIMIT :batchSize
        """.trimIndent()).param("afterId", afterId).param("batchSize", BATCH_SIZE).query { row, _ ->
            PendingPublication(row.getLong("id"), row.getObject("operation_id", UUID::class.java), row.getString("tenant_id"),
                row.getString("workspace_id"), row.getString("model_id"), row.getString("review_id"),
                HostedPrincipal(row.getString("actor_issuer"), row.getString("actor_subject")))
        }.list()
        for (attempt in pending) {
            try {
                recovery.reconcile(attempt)
            } catch (failure: Exception) {
                logger.warn("Hosted publication recovery could not check an attempt ({})", failure.javaClass.simpleName)
            }
        }
        // Revisit unproven attempts after the scan reaches the end, even if a backend was unavailable.
        afterId = if (pending.size == BATCH_SIZE) pending.last().auditId else 0L
    }

    private companion object {
        const val BATCH_SIZE = 32
        val logger = LoggerFactory.getLogger(HostedPublicationRecovery::class.java)
    }
}

@Service
internal class HostedPublicationReconciliation(private val jdbc: JdbcClient, private val backends: HostedModelBackends) {
    @Transactional
    fun reconcile(attempt: PendingPublication) {
        // Share the live publication lock and skip a model currently being written by another request or host.
        // A removed model is reconciled too, because the publication happened before the removal (PD-30).
        val binding = jdbc.sql("""
            SELECT backend, model_iri FROM hosted_model_bindings
             WHERE tenant_id = :tenant AND model_id = :model AND workspace_id = :workspace
               AND EXISTS (SELECT 1 FROM audit_publication_pending WHERE tenant_id = :tenant AND audit_id = :auditId)
             FOR UPDATE SKIP LOCKED
        """.trimIndent()).param("tenant", attempt.tenantId).param("model", attempt.modelId)
            .param("workspace", attempt.workspaceId).param("auditId", attempt.auditId)
            .query { row, _ -> row.getString("backend") to row.getString("model_iri") }
            .optional().orElse(null) ?: return
        val store = backends.store(binding.first) ?: return
        if (store.modelIri(attempt.tenantId, attempt.modelId) != binding.second) return
        val receipt = store.publicationReceipt(attempt.tenantId, attempt.modelId, attempt.reviewId, attempt.operationId,
            attempt.principal.editingActorId()) ?: return

        // As the live outcome does, the recovered one names the metamodel set the publication put the model on, and
        // the bundled set where it is another one than that of the version before.
        jdbc.sql("""
            INSERT INTO audit_events (operation_id, tenant_id, workspace_id, model_id, branch_id, review_id, version_id,
                                      actor_issuer, actor_subject, action, outcome, details)
            SELECT operation_id, tenant_id, workspace_id, model_id, :branch, review_id, :version,
                   actor_issuer, actor_subject, action, 'recovered',
                   CASE WHEN CAST(:assets AS text) IS NULL THEN details
                        ELSE details || CAST(:assets AS jsonb) END
              FROM audit_events WHERE tenant_id = :tenant AND id = :auditId
            ON CONFLICT DO NOTHING
        """.trimIndent()).param("branch", receipt.branchId).param("version", receipt.versionId)
            .param("assets", receipt.assetDetails.takeIf { it.isNotEmpty() }?.let(Json::encode)).param("tenant", attempt.tenantId).param("auditId", attempt.auditId).update()
    }
}
