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

/**
 * What an account may do with the report definitions of a model, beyond reading the shared ones: [add] a shared
 * definition and share one of its own, [manage] the definitions that other accounts shared, and [keep] definitions of
 * its own.
 */
data class ReportDefinitionAccess(val add: Boolean, val manage: Boolean, val keep: Boolean)

/**
 * The one rule for the report definitions of a model. An account that reads the whole model reads the shared ones. A
 * person also keeps definitions of their own, whatever the role (PD-33). An analyst or an account that may draft changes
 * shares its own, and one that may review removes any shared one or stops its sharing (PD-32). A service principal
 * keeps none of its own. An account that reads only some of the model's graphs has no report definitions at all.
 */
internal fun HostedModelBinding.reportDefinitionAccess(principal: HostedPrincipal): ReportDefinitionAccess? =
    if (readRoles != hostedGraphRoles) null
    else ReportDefinitionAccess(add = canShare, manage = canReview, keep = !principal.isService)

/**
 * [definition] is the JSON object as the database keeps it; the platform does not read into it. [authorName] is the name
 * that members see for the author, if the author has one (PD-31). [shared] says that everybody who reads the model reads
 * the definition. Otherwise only its author does.
 */
data class ReportDefinition(val id: String, val name: String, val assets: String, val definition: String,
                            val author: HostedPrincipal, val createdAt: Instant, val authorName: String? = null,
                            val shared: Boolean = true)

/** The report definitions of a model as one account sees them: the shared [definitions], and the account's [own]. */
data class ReportDefinitionList(val definitions: List<ReportDefinition>, val own: List<ReportDefinition> = emptyList()) {
    /**
     * Changes with any definition that is added, removed, shared or no longer shared, and not with an author's name. A
     * definition of the account's own is marked, because a definition keeps every other field when its sharing stops.
     */
    val revision: String by lazy {
        fun kept(listed: ReportDefinition): List<String> = listOf(listed.id, listed.name, listed.assets, listed.definition,
            listed.author.issuer, listed.author.subject, listed.createdAt.toString())
        val listed = definitions.map(::kept) + own.map { kept(it) + "own" }
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Json.encode(listed).toByteArray(Charsets.UTF_8)))
    }

    /** The definition with the identifier [id], if the account sees it. */
    fun find(id: String): ReportDefinition? = (definitions + own).firstOrNull { it.id == id }
}

/**
 * Deletes the report definitions that a member who leaves a workspace kept as their own for its models. The definitions
 * that the member shared stay, with the member's name beside them (PD-33). The caller has locked the models of the
 * workspace for reading, which every change to a report definition waits for.
 */
internal fun JdbcClient.forgetReportDefinitionsOf(tenantId: String, workspaceId: String, member: HostedPrincipal) {
    sql("""
        DELETE FROM hosted_own_report_definitions d USING hosted_model_bindings b
         WHERE b.tenant_id = d.tenant_id AND b.model_id = d.model_id AND b.workspace_id = :workspaceId
           AND d.tenant_id = :tenantId AND d.author_issuer = :issuer AND d.author_subject = :subject
    """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
        .param("issuer", member.issuer).param("subject", member.subject).update()
}

/**
 * The report definitions of a model (PD-33). An account keeps definitions of its own, and shares them with everybody
 * who reads the model. A definition is added, shared and removed, and never changed.
 */
@Service
class ReportDefinitions(private val jdbc: JdbcClient, private val models: HostedModelRegistry) {
    /** Returns the shared definitions of the model and the account's own. */
    fun list(tenantId: String, modelId: String, principal: HostedPrincipal): ReportDefinitionList {
        access(models.find(tenantId, modelId, principal) ?: missing(), principal)
        return read(tenantId, modelId, principal)
    }

    /**
     * Adds the account's definition and returns the list with the new definition's id. The definition is [shared] with
     * everybody who reads the model, or it is the account's own.
     */
    @Transactional
    fun add(tenantId: String, modelId: String, principal: HostedPrincipal, revision: String,
            name: String, assets: String, definition: String, shared: Boolean = true): Pair<ReportDefinitionList, String> {
        val (binding, access) = open(tenantId, modelId, principal, revision)
        if (shared && !access.add) sharingRefused()
        if (!shared && !access.keep)
            throw ReportDefinitionFailure(403, "forbidden", "A service principal keeps no report definitions of its own.")
        reserve(tenantId, modelId, principal, principal, shared, name)

        val id = UUID.randomUUID().toString()
        jdbc.sql("""
            INSERT INTO ${table(shared)} (tenant_id, model_id, id, name, assets, definition, author_issuer, author_subject)
            VALUES (:tenantId, :modelId, CAST(:id AS uuid), :name, :assets, CAST(:definition AS jsonb), :issuer, :subject)
        """.trimIndent()).definition(tenantId, modelId, id).account(principal).param("name", name)
            .param("assets", assets).param("definition", definition).update()
        // The audit log has what changes for the other members, and nothing of an account's own definitions.
        if (shared) record(tenantId, binding, principal, "model.report-definition.add", linkedMapOf("definition" to id, "name" to name))
        return read(tenantId, modelId, principal) to id
    }

    @Transactional
    fun remove(tenantId: String, modelId: String, principal: HostedPrincipal, revision: String, definitionId: String): ReportDefinitionList {
        val (binding, access, current) = open(tenantId, modelId, principal, revision)
        val definition = current.find(definitionId) ?: missing()
        if (definition.shared) requireChange(definition, principal, access, "Removing")
        jdbc.sql("DELETE FROM ${table(definition.shared)} WHERE tenant_id = :tenantId AND model_id = :modelId AND id = CAST(:id AS uuid)")
            .definition(tenantId, modelId, definition.id).update()
        if (definition.shared) record(tenantId, binding, principal, "model.report-definition.remove", linkedMapOf(
            "definition" to definition.id, "name" to definition.name, "author" to definition.author.editingActorId()))
        return read(tenantId, modelId, principal)
    }

    /**
     * Shares the account's own definition with everybody who reads the model. The definition keeps its identifier. A
     * definition that is shared already stays as it is.
     */
    @Transactional
    fun share(tenantId: String, modelId: String, principal: HostedPrincipal, revision: String, definitionId: String): ReportDefinitionList {
        val (binding, access, current) = open(tenantId, modelId, principal, revision)
        val definition = current.find(definitionId) ?: missing()
        if (definition.shared) return current
        if (!access.add) sharingRefused()
        reserve(tenantId, modelId, principal, principal, shared = true, definition.name)
        move(tenantId, modelId, definition.id, shared = true)
        record(tenantId, binding, principal, "model.report-definition.share", linkedMapOf(
            "definition" to definition.id, "name" to definition.name, "author" to definition.author.editingActorId()))
        return read(tenantId, modelId, principal)
    }

    /**
     * Stops the sharing of a definition, which is its author's own again afterwards. The author stops it, or an account
     * that manages the shared definitions. A definition that is not shared stays as it is.
     */
    @Transactional
    fun unshare(tenantId: String, modelId: String, principal: HostedPrincipal, revision: String, definitionId: String): ReportDefinitionList {
        val (binding, access, current) = open(tenantId, modelId, principal, revision)
        val definition = current.find(definitionId) ?: missing()
        if (!definition.shared) return current
        requireChange(definition, principal, access, "Stopping the sharing of")
        // The definition goes back to its author. If the author keeps none, nobody would read the definition afterwards,
        // and it would stay in the database unseen (PD-33).
        if (!models.hasMember(tenantId, binding.workspaceId, definition.author)) throw ReportDefinitionFailure(409, "author_not_member",
            if (definition.author.isService) "A service principal shared this report definition and keeps none of its own. Remove the definition instead."
            else "The author of this report definition is no longer a member of the workspace, so the definition cannot go back to its author. Remove it instead.")
        reserve(tenantId, modelId, principal, definition.author, shared = false, definition.name)
        move(tenantId, modelId, definition.id, shared = false)
        record(tenantId, binding, principal, "model.report-definition.unshare", linkedMapOf(
            "definition" to definition.id, "name" to definition.name, "author" to definition.author.editingActorId()))
        return read(tenantId, modelId, principal)
    }

    /**
     * Locks the model's binding and the account's membership as a model write does, in the same order: a change
     * is made by the role the account has, against the list it saw, and one at a time for a model.
     */
    private fun open(tenantId: String, modelId: String, principal: HostedPrincipal, revision: String):
        Triple<HostedModelBinding, ReportDefinitionAccess, ReportDefinitionList> {
        val binding = models.lock(tenantId, modelId, principal) ?: missing()
        val access = access(binding, principal)
        val current = read(tenantId, modelId, principal)
        if (current.revision != revision)
            throw ReportDefinitionFailure(412, "report_definitions_changed", "The report definitions changed. Reload the list and retry.")
        return Triple(binding, access, current)
    }

    private fun access(binding: HostedModelBinding, principal: HostedPrincipal): ReportDefinitionAccess =
        binding.reportDefinitionAccess(principal)
            ?: throw ReportDefinitionFailure(403, "forbidden", "Report definitions require read access to all model graphs.")

    /** The author changes a shared definition while the author may still share. An account that manages them changes any. */
    private fun requireChange(definition: ReportDefinition, principal: HostedPrincipal, access: ReportDefinitionAccess, doing: String) {
        val own = definition.author == principal
        if (access.manage || (own && access.add)) return
        throw ReportDefinitionFailure(403, "forbidden",
            if (own) "$doing a report definition that you shared requires an analyst, an editor, a curator or an administrator."
            else "$doing another account's report definition requires a curator or an administrator.")
    }

    /**
     * Checks that there is room for one more definition among the shared ones of the model, or among [author]'s own, and
     * that [name] is free among them. The caller has locked the model, so no other request changes its definitions
     * before this one ends.
     */
    private fun reserve(tenantId: String, modelId: String, principal: HostedPrincipal, author: HostedPrincipal, shared: Boolean, name: String) {
        val own = author == principal
        val among = "${table(shared)} WHERE tenant_id = :tenantId AND model_id = :modelId" +
            if (shared) "" else " AND author_issuer = :issuer AND author_subject = :subject"
        fun among(sql: String) = jdbc.sql(sql).param("tenantId", tenantId).param("modelId", modelId)
            .let { if (shared) it else it.account(author) }
        val kept = among("SELECT count(*) FROM $among").query(Int::class.javaObjectType).single()
        if (kept >= MAX_DEFINITIONS) throw ReportDefinitionFailure(409, "report_definition_limit", when {
            shared -> "This model keeps at most $MAX_DEFINITIONS shared report definitions. Remove one first."
            own -> "You keep at most $MAX_DEFINITIONS report definitions of your own for a model. Remove one first."
            else -> "The author already keeps $MAX_DEFINITIONS report definitions of their own for this model."
        })
        val taken = among("SELECT EXISTS (SELECT 1 FROM $among AND lower(name) = lower(:name))").param("name", name)
            .query(Boolean::class.javaObjectType).single()
        if (taken) throw ReportDefinitionFailure(409, "report_definition_exists", when {
            shared -> "A shared report definition already has this name."
            own -> "You already have a report definition of your own with this name."
            else -> "The author already has a report definition of their own with this name."
        })
    }

    /** Moves the definition to the shared ones, or back to its author's own. It keeps its identifier and every field. */
    private fun move(tenantId: String, modelId: String, definitionId: String, shared: Boolean) {
        jdbc.sql("""
            WITH moved AS (
                DELETE FROM ${table(!shared)} WHERE tenant_id = :tenantId AND model_id = :modelId AND id = CAST(:id AS uuid)
                RETURNING $COLUMNS)
            INSERT INTO ${table(shared)} ($COLUMNS)
            SELECT $COLUMNS FROM moved
        """.trimIndent()).definition(tenantId, modelId, definitionId).update()
    }

    /**
     * Reads the shared definitions of the model and the ones that [principal] keeps as its own, each by name. One
     * statement reads both tables. So a definition that another request moves at that moment is in exactly one of the
     * two lists, and not in both or in neither.
     */
    private fun read(tenantId: String, modelId: String, principal: HostedPrincipal): ReportDefinitionList {
        val (shared, own) = jdbc.sql("""
            SELECT CAST(d.id AS text), d.name, d.assets, CAST(d.definition AS text), d.author_issuer, d.author_subject, d.created_at,
                   COALESCE(p.chosen_name, p.provider_name, s.name), d.shared
              FROM (SELECT $COLUMNS, true AS shared FROM hosted_report_definitions
                     WHERE tenant_id = :tenantId AND model_id = :modelId
                     UNION ALL
                    SELECT $COLUMNS, false FROM hosted_own_report_definitions
                     WHERE tenant_id = :tenantId AND model_id = :modelId AND author_issuer = :issuer AND author_subject = :subject) d
              LEFT JOIN principals p ON p.issuer = d.author_issuer AND p.subject = d.author_subject
              LEFT JOIN service_principals s
                ON s.tenant_id = d.tenant_id AND s.issuer = d.author_issuer AND s.subject = d.author_subject
             ORDER BY lower(d.name), d.id
        """.trimIndent()).param("tenantId", tenantId).param("modelId", modelId).account(principal)
            .query { row, _ ->
                ReportDefinition(row.getString(1), row.getString(2), row.getString(3), row.getString(4),
                    HostedPrincipal(row.getString(5), row.getString(6)), instant(row.getObject(7, OffsetDateTime::class.java)),
                    row.getString(8), shared = row.getBoolean(9))
            }.list().partition { it.shared }
        return ReportDefinitionList(shared, own)
    }

    private fun record(tenantId: String, binding: HostedModelBinding, actor: HostedPrincipal, action: String, details: Map<String, Any?>) {
        jdbc.sql("""
            INSERT INTO audit_events (tenant_id, workspace_id, model_id, actor_issuer, actor_subject, action, outcome, details)
            VALUES (:tenantId, :workspaceId, :modelId, :issuer, :subject, :action, 'succeeded', CAST(:details AS jsonb))
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", binding.workspaceId).param("modelId", binding.id)
            .account(actor).param("action", action).param("details", Json.encode(auditDetails(details))).update()
    }

    private fun JdbcClient.StatementSpec.definition(tenantId: String, modelId: String, definitionId: String) =
        param("tenantId", tenantId).param("modelId", modelId).param("id", definitionId)

    private fun JdbcClient.StatementSpec.account(principal: HostedPrincipal) =
        param("issuer", principal.issuer).param("subject", principal.subject)

    private companion object {
        /** For the shared definitions of one model, and for an account's own definitions of one model. */
        const val MAX_DEFINITIONS = 200

        /** The shared definitions and the own ones are in two tables with the same columns. */
        fun table(shared: Boolean) = if (shared) "hosted_report_definitions" else "hosted_own_report_definitions"

        /** The columns of both tables. */
        const val COLUMNS = "tenant_id, model_id, id, name, assets, definition, author_issuer, author_subject, created_at"

        fun missing(): Nothing = throw ReportDefinitionFailure(404, "not_found", "The requested resource was not found.")

        fun sharingRefused(): Nothing = throw ReportDefinitionFailure(403, "forbidden",
            "Sharing a report definition requires an analyst, an editor, a curator or an administrator.")
    }
}
