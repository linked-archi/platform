package org.linkedarchi.platform.hosted

import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.util.HexFormat
import java.util.UUID
import org.linkedarchi.platform.Json
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

internal class ReportDefinitionFailure(val status: Int, val code: String, message: String) : RuntimeException(message)

/** What an account may do with the report definitions shared for a model, beyond reading them. */
data class ReportDefinitionAccess(val add: Boolean, val manage: Boolean)

/**
 * The one rule for the report definitions shared for a model: an account that reads the whole model reads
 * them, an analyst or an account that may draft changes shares its own, and one that may review removes any of them
 * (PD-32). No access at all for an account that reads only some of the model's graphs.
 */
internal fun HostedModelBinding.reportDefinitionAccess(): ReportDefinitionAccess? =
    if (readRoles != hostedGraphRoles) null else ReportDefinitionAccess(add = canShare, manage = canReview)

/**
 * [definition] is the JSON object as the database keeps it; the platform does not read into it. [authorName] is the name
 * that members see for the author, if the author has one (PD-31).
 */
data class ReportDefinition(val id: String, val name: String, val assets: String, val definition: String,
                            val author: HostedPrincipal, val createdAt: Instant, val authorName: String? = null)

data class ReportDefinitionList(val definitions: List<ReportDefinition>) {
    /** Changes with any definition added or removed, and not with an author's name. */
    val revision: String by lazy {
        val listed = definitions.map {
            listOf(it.id, it.name, it.assets, it.definition, it.author.issuer, it.author.subject, it.createdAt.toString())
        }
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Json.encode(listed).toByteArray(Charsets.UTF_8)))
    }
}

/** Report definitions the members of a workspace share for one model. A definition is added and removed, not changed. */
@Service
class ReportDefinitions(private val jdbc: JdbcClient, private val models: HostedModelRegistry) {
    fun list(tenantId: String, modelId: String, principal: HostedPrincipal): ReportDefinitionList {
        access(models.find(tenantId, modelId, principal) ?: missing())
        return read(tenantId, modelId)
    }

    /** Adds the account's definition and returns the list with the new definition's id. */
    @Transactional
    fun add(tenantId: String, modelId: String, principal: HostedPrincipal, revision: String,
            name: String, assets: String, definition: String): Pair<ReportDefinitionList, String> {
        val (binding, access, current) = open(tenantId, modelId, principal, revision)
        if (!access.add)
            throw ReportDefinitionFailure(403, "forbidden", "Sharing a report definition requires an analyst, an editor, a curator or an administrator.")
        if (current.definitions.size >= MAX_DEFINITIONS)
            throw ReportDefinitionFailure(409, "report_definition_limit", "This model keeps at most $MAX_DEFINITIONS shared report definitions. Remove one first.")
        val taken = jdbc.sql("""
            SELECT EXISTS (SELECT 1 FROM hosted_report_definitions
             WHERE tenant_id = :tenantId AND model_id = :modelId AND lower(name) = lower(:name))
        """.trimIndent()).param("tenantId", tenantId).param("modelId", modelId).param("name", name)
            .query(Boolean::class.javaObjectType).single()
        if (taken) throw ReportDefinitionFailure(409, "report_definition_exists", "A shared report definition already has this name.")

        val id = UUID.randomUUID()
        jdbc.sql("""
            INSERT INTO hosted_report_definitions (tenant_id, model_id, id, name, assets, definition, author_issuer, author_subject)
            VALUES (:tenantId, :modelId, :id, :name, :assets, CAST(:definition AS jsonb), :issuer, :subject)
        """.trimIndent()).param("tenantId", tenantId).param("modelId", modelId).param("id", id).param("name", name)
            .param("assets", assets).param("definition", definition)
            .param("issuer", principal.issuer).param("subject", principal.subject).update()
        record(tenantId, binding, principal, "model.report-definition.add", linkedMapOf("definition" to id.toString(), "name" to name))
        return read(tenantId, modelId) to id.toString()
    }

    @Transactional
    fun remove(tenantId: String, modelId: String, principal: HostedPrincipal, revision: String, definitionId: String): ReportDefinitionList {
        val (binding, access, current) = open(tenantId, modelId, principal, revision)
        val definition = current.definitions.firstOrNull { it.id == definitionId } ?: missing()
        if (!access.manage && !(access.add && definition.author == principal))
            throw ReportDefinitionFailure(403, "forbidden", "Removing another account's report definition requires a curator or an administrator.")
        jdbc.sql("DELETE FROM hosted_report_definitions WHERE tenant_id = :tenantId AND model_id = :modelId AND id = CAST(:id AS uuid)")
            .param("tenantId", tenantId).param("modelId", modelId).param("id", definition.id).update()
        record(tenantId, binding, principal, "model.report-definition.remove", linkedMapOf(
            "definition" to definition.id, "name" to definition.name, "author" to definition.author.editingActorId()))
        return read(tenantId, modelId)
    }

    /**
     * Locks the model's binding and the account's membership as a model write does, in the same order: a change
     * is made by the role the account has, against the list it saw, and one at a time for a model.
     */
    private fun open(tenantId: String, modelId: String, principal: HostedPrincipal, revision: String):
        Triple<HostedModelBinding, ReportDefinitionAccess, ReportDefinitionList> {
        val binding = models.lock(tenantId, modelId, principal) ?: missing()
        val access = access(binding)
        val current = read(tenantId, modelId)
        if (current.revision != revision)
            throw ReportDefinitionFailure(412, "report_definitions_changed", "The shared report definitions changed. Reload the list and retry.")
        return Triple(binding, access, current)
    }

    private fun access(binding: HostedModelBinding): ReportDefinitionAccess = binding.reportDefinitionAccess()
        ?: throw ReportDefinitionFailure(403, "forbidden", "Report definitions require read access to all model graphs.")

    private fun read(tenantId: String, modelId: String) = ReportDefinitionList(jdbc.sql("""
        SELECT CAST(d.id AS text), d.name, d.assets, CAST(d.definition AS text), d.author_issuer, d.author_subject, d.created_at,
               COALESCE(p.chosen_name, p.provider_name, s.name)
          FROM hosted_report_definitions d
          LEFT JOIN principals p ON p.issuer = d.author_issuer AND p.subject = d.author_subject
          LEFT JOIN service_principals s
            ON s.tenant_id = d.tenant_id AND s.issuer = d.author_issuer AND s.subject = d.author_subject
         WHERE d.tenant_id = :tenantId AND d.model_id = :modelId ORDER BY lower(d.name), d.id
    """.trimIndent()).param("tenantId", tenantId).param("modelId", modelId)
        .query { row, _ ->
            ReportDefinition(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                HostedPrincipal(row.getString(5), row.getString(6)), instant(row.getObject(7, OffsetDateTime::class.java)),
                row.getString(8))
        }.list())

    private fun record(tenantId: String, binding: HostedModelBinding, actor: HostedPrincipal, action: String, details: Map<String, Any?>) {
        jdbc.sql("""
            INSERT INTO audit_events (tenant_id, workspace_id, model_id, actor_issuer, actor_subject, action, outcome, details)
            VALUES (:tenantId, :workspaceId, :modelId, :issuer, :subject, :action, 'succeeded', CAST(:details AS jsonb))
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", binding.workspaceId).param("modelId", binding.id)
            .param("issuer", actor.issuer).param("subject", actor.subject)
            .param("action", action).param("details", Json.encode(auditDetails(details))).update()
    }

    private companion object {
        const val MAX_DEFINITIONS = 200

        fun missing(): Nothing = throw ReportDefinitionFailure(404, "not_found", "The requested resource was not found.")
    }
}
