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

/** [current] is the search as it is now, for a change that was made against an earlier revision of it. */
internal class SearchFailure(val status: Int, val code: String, message: String, val current: Search? = null) : RuntimeException(message)

/**
 * What an account may do with the searches of a model, beyond reading the shared ones: [add] a search of its own and
 * mark searches, [share] one of its own and change it afterwards, and [manage] the shared ones of other accounts.
 */
data class SearchAccess(val add: Boolean, val share: Boolean, val manage: Boolean)

/**
 * The one rule for the searches of a model (PD-32). An account that reads the whole model reads the shared ones. A
 * person also keeps searches of their own, whatever the role. An analyst, an editor, a curator and an administrator
 * share their own, and a curator and an administrator change or remove any shared one. A service principal reads the
 * shared ones and does nothing else. An account that reads only some of the model's graphs has no searches at all.
 */
internal fun HostedModelBinding.searchAccess(principal: HostedPrincipal): SearchAccess? {
    if (readRoles != hostedGraphRoles) return null
    val person = !principal.isService
    return SearchAccess(add = person, share = person && canShare, manage = person && canReview)
}

/**
 * A search as one account sees it. [definition] is the JSON object as the database keeps it, and the platform does not
 * read into it. [authorName] is the name that members see for the author, if the author has one (PD-31). [own] says
 * that the account that asks is the author, and [favourite] and [opensFirst] are that account's marks.
 */
data class Search(val id: String, val name: String, val description: String?, val definition: String, val shared: Boolean,
                  val author: HostedPrincipal, val createdAt: Instant, val changedAt: Instant, val authorName: String? = null,
                  val own: Boolean = false, val favourite: Boolean = false, val opensFirst: Boolean = false) {
    /** Changes with the name, the description, the definition and the sharing. An account's marks leave it as it is. */
    val revision: String by lazy {
        val kept = listOf(name, description, definition, shared)
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Json.encode(kept).toByteArray(Charsets.UTF_8)))
    }
}

/** The fields of a search that a request changes. A field that is `null` stays as it is. */
internal data class SearchChange(val name: String? = null, val description: SearchDescription? = null,
                                 val definition: String? = null, val shared: Boolean? = null)

/** A new description, or none where [text] is `null`. */
internal data class SearchDescription(val text: String?)

internal enum class SearchMark { FAVOURITE, OPENS_FIRST }

/**
 * Deletes what a member who leaves a workspace kept for its models: the member's own searches, and the member's marks
 * on the shared ones. A search that the member shared stays, with the member's name beside it (PD-32). The caller has
 * locked the workspace for writing, which every change to a search waits for.
 */
internal fun JdbcClient.forgetSearchesOf(tenantId: String, workspaceId: String, member: HostedPrincipal) {
    fun delete(table: String, kept: String) = sql("""
        DELETE FROM $table k USING hosted_model_bindings b
         WHERE b.tenant_id = k.tenant_id AND b.model_id = k.model_id AND b.workspace_id = :workspaceId
           AND k.tenant_id = :tenantId AND $kept
    """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
        .param("issuer", member.issuer).param("subject", member.subject).update()
    // The marks on the member's own searches are deleted with these searches.
    delete("hosted_searches", "NOT k.shared AND k.author_issuer = :issuer AND k.author_subject = :subject")
    for (marks in SEARCH_MARK_TABLES) delete(marks, "k.issuer = :issuer AND k.subject = :subject")
}

private val SEARCH_MARK_TABLES = listOf("hosted_search_favourites", "hosted_first_searches")

/**
 * The searches that accounts keep for a model (PD-32). A search is changed in place, unlike a shared report definition,
 * because its identifier is part of an address that people send each other.
 */
@Service
class Searches(private val jdbc: JdbcClient, private val models: HostedModelRegistry) {
    /** Returns the shared searches of the model and the account's own, by name. */
    fun list(tenantId: String, modelId: String, principal: HostedPrincipal): List<Search> {
        access(models.find(tenantId, modelId, principal) ?: missing(), principal)
        return read(tenantId, modelId, principal, null)
    }

    @Transactional
    internal fun add(tenantId: String, modelId: String, principal: HostedPrincipal, name: String, description: String?,
                     definition: String, shared: Boolean): Search {
        val (binding, access) = open(tenantId, modelId, principal, adding = true)
        if (shared && !access.share) sharingRefused()
        reserve(tenantId, modelId, principal, principal, shared, name, null, counted = true)
        val id = UUID.randomUUID().toString()
        jdbc.sql("""
            INSERT INTO hosted_searches (tenant_id, model_id, id, name, description, definition, shared, author_issuer, author_subject)
            VALUES (:tenantId, :modelId, CAST(:id AS uuid), :name, CAST(:description AS text), CAST(:definition AS jsonb), :shared, :issuer, :subject)
        """.trimIndent()).search(tenantId, modelId, id).account(principal).param("name", name).param("description", description)
            .param("definition", definition).param("shared", shared).update()
        if (shared) record(tenantId, binding, principal, "model.search.share",
            linkedMapOf("search" to id, "name" to name, "author" to principal.editingActorId()))
        return read(tenantId, modelId, principal, id).single()
    }

    /**
     * Changes the search in place, against the [revision] that the account saw. Returns the search as it is afterwards,
     * or `null` if the account no longer sees it: a curator or an administrator stopped sharing another account's search.
     */
    @Transactional
    internal fun update(tenantId: String, modelId: String, principal: HostedPrincipal, searchId: String, revision: String,
                        change: SearchChange): Search? {
        val (binding, access) = open(tenantId, modelId, principal)
        val current = lock(tenantId, modelId, principal, searchId, revision)
        requireChange(current, access)
        val shared = change.shared ?: current.shared
        if (shared && !current.shared && !access.share) sharingRefused()
        // The search goes back to its author. If the author has left the workspace, nobody would read the search
        // afterwards, and it would stay in the database unseen (PD-33).
        if (current.shared && !shared && !models.hasMember(tenantId, binding.workspaceId, current.author))
            throw SearchFailure(409, "author_not_member",
                "The author of this search is no longer a member of the workspace, so the search cannot go back to its author. Remove it instead.")
        val name = change.name ?: current.name
        // A name has to be free among the searches that the search belongs to afterwards, and these have a limit.
        if (shared != current.shared || name != current.name)
            reserve(tenantId, modelId, principal, current.author, shared, name, searchId, counted = shared != current.shared)
        val description = if (change.description == null) current.description else change.description.text
        val changed = jdbc.sql("""
            UPDATE hosted_searches
               SET name = :name, description = CAST(:description AS text), definition = CAST(:definition AS jsonb),
                   shared = :shared, changed_at = CURRENT_TIMESTAMP
             WHERE tenant_id = :tenantId AND model_id = :modelId AND id = CAST(:id AS uuid)
               AND (name <> :name OR description IS DISTINCT FROM CAST(:description AS text)
                    OR definition <> CAST(:definition AS jsonb) OR shared <> :shared)
        """.trimIndent()).search(tenantId, modelId, searchId).param("name", name).param("description", description)
            .param("definition", change.definition ?: current.definition).param("shared", shared).update()
        if (changed == 0) return current
        // The other accounts no longer see the search, so their marks go. The author's own stay.
        if (current.shared && !shared) for (marks in SEARCH_MARK_TABLES) jdbc.sql("""
            DELETE FROM $marks
             WHERE tenant_id = :tenantId AND model_id = :modelId AND search_id = CAST(:id AS uuid)
               AND NOT (issuer = :issuer AND subject = :subject)
        """.trimIndent()).search(tenantId, modelId, searchId).account(current.author).update()
        // The audit log has what changes for the other members, and nothing of an account's own searches.
        val details = linkedMapOf<String, Any?>("search" to searchId, "name" to name, "author" to current.author.editingActorId())
        when {
            current.shared && shared -> {
                if (name != current.name) details["previousName"] = current.name
                record(tenantId, binding, principal, "model.search.update", details)
            }
            shared -> record(tenantId, binding, principal, "model.search.share", details)
            current.shared -> record(tenantId, binding, principal, "model.search.unshare", details + ("name" to current.name))
        }
        return read(tenantId, modelId, principal, searchId).singleOrNull()
    }

    @Transactional
    internal fun remove(tenantId: String, modelId: String, principal: HostedPrincipal, searchId: String, revision: String) {
        val (binding, access) = open(tenantId, modelId, principal)
        val current = lock(tenantId, modelId, principal, searchId, revision)
        requireChange(current, access)
        jdbc.sql("DELETE FROM hosted_searches WHERE tenant_id = :tenantId AND model_id = :modelId AND id = CAST(:id AS uuid)")
            .search(tenantId, modelId, searchId).update()
        if (current.shared) record(tenantId, binding, principal, "model.search.remove", linkedMapOf(
            "search" to searchId, "name" to current.name, "author" to current.author.editingActorId()))
    }

    /** Sets or clears one of the account's marks on a search that it sees. A mark that is as asked already stays so. */
    @Transactional
    internal fun mark(tenantId: String, modelId: String, principal: HostedPrincipal, searchId: String, mark: SearchMark, set: Boolean) {
        open(tenantId, modelId, principal)
        // Whoever changes or removes the search locks its row first. So a mark is never set on a search that its author
        // has just stopped sharing.
        jdbc.sql("$SELECT_VISIBLE FOR SHARE").search(tenantId, modelId, searchId).account(principal)
            .query(String::class.java).optional().orElse(null) ?: missing()
        val statement = when (mark) {
            SearchMark.FAVOURITE -> if (set) """
                INSERT INTO hosted_search_favourites (tenant_id, model_id, search_id, issuer, subject)
                VALUES (:tenantId, :modelId, CAST(:id AS uuid), :issuer, :subject) ON CONFLICT DO NOTHING
            """ else """
                DELETE FROM hosted_search_favourites
                 WHERE tenant_id = :tenantId AND model_id = :modelId AND search_id = CAST(:id AS uuid)
                   AND issuer = :issuer AND subject = :subject
            """
            // An account has one search that opens first for a model, so choosing another one replaces it.
            SearchMark.OPENS_FIRST -> if (set) """
                INSERT INTO hosted_first_searches (tenant_id, model_id, issuer, subject, search_id)
                VALUES (:tenantId, :modelId, :issuer, :subject, CAST(:id AS uuid))
                ON CONFLICT (tenant_id, model_id, issuer, subject)
                DO UPDATE SET search_id = EXCLUDED.search_id, chosen_at = CURRENT_TIMESTAMP
            """ else """
                DELETE FROM hosted_first_searches
                 WHERE tenant_id = :tenantId AND model_id = :modelId AND search_id = CAST(:id AS uuid)
                   AND issuer = :issuer AND subject = :subject
            """
        }
        jdbc.sql(statement.trimIndent()).search(tenantId, modelId, searchId).account(principal).update()
    }

    /**
     * Called before every change. Locks the workspace of the model for reading, as [HostedModelRegistry.lockAccess]
     * says, and returns what the account may do. So a change is made with the role that the account has, also while an
     * administrator changes it.
     */
    private fun open(tenantId: String, modelId: String, principal: HostedPrincipal, adding: Boolean = false):
        Pair<HostedModelBinding, SearchAccess> {
        val binding = models.lockAccess(tenantId, modelId, principal, adding) ?: missing()
        val access = access(binding, principal)
        if (!access.add)
            throw SearchFailure(403, "forbidden", "A service principal reads the shared searches. It keeps, changes and marks none.")
        return binding to access
    }

    private fun access(binding: HostedModelBinding, principal: HostedPrincipal): SearchAccess = binding.searchAccess(principal)
        ?: throw SearchFailure(403, "forbidden", "Searches require read access to all model graphs.")

    /**
     * Locks the search, so that one request at a time changes it, and returns it as it is. A search that the account
     * does not see is answered as one that does not exist, so that nobody learns of another account's own searches.
     */
    private fun lock(tenantId: String, modelId: String, principal: HostedPrincipal, searchId: String, revision: String): Search {
        jdbc.sql("$SELECT_VISIBLE FOR UPDATE").search(tenantId, modelId, searchId).account(principal)
            .query(String::class.java).optional().orElse(null) ?: missing()
        val current = read(tenantId, modelId, principal, searchId).single()
        // The answer carries the search as it is now, so that the page can show what the other change was.
        if (current.revision != revision)
            throw SearchFailure(412, "search_changed", "This search was changed in the meantime. Look at it as it is now, and try again.", current)
        return current
    }

    /** An account changes and removes its own searches. A shared one needs the right to share, or to manage the others'. */
    private fun requireChange(search: Search, access: SearchAccess) {
        if (!search.shared && search.own) return
        if (access.manage || (search.own && access.share)) return
        throw SearchFailure(403, "forbidden",
            if (search.own) "Changing or removing a search that you shared requires an analyst, an editor, a curator or an administrator."
            else "Changing or removing another account's shared search requires a curator or an administrator.")
    }

    /**
     * Keeps [name] for a search that is shared, or that is [author]'s own, until the transaction ends. The searches
     * among which a name is used once are locked as a whole, so two requests cannot take the same name or the last
     * free place together. [counted] says that the search is new among them, and then their limit applies. [searchId]
     * is the search that is being changed, which may keep its own name.
     */
    private fun reserve(tenantId: String, modelId: String, principal: HostedPrincipal, author: HostedPrincipal, shared: Boolean,
                        name: String, searchId: String?, counted: Boolean) {
        val own = author == principal
        val among = if (shared) "shared" else "NOT shared AND author_issuer = :issuer AND author_subject = :subject"
        fun among(sql: String) = jdbc.sql(sql.trimIndent()).param("tenantId", tenantId).param("modelId", modelId)
            .let { if (shared) it else it.account(author) }
        // The lock is on a number that stands for these searches. Two sets with the same number wait for each other,
        // which delays a request and refuses none.
        val scope = Json.encode(listOf("searches", tenantId, modelId) + if (shared) emptyList() else listOf(author.issuer, author.subject))
        jdbc.sql("SELECT pg_advisory_xact_lock(hashtextextended(:scope, 0))").param("scope", scope).query { _, _ -> true }.single()
        if (counted) {
            val kept = among("SELECT count(*) FROM hosted_searches WHERE tenant_id = :tenantId AND model_id = :modelId AND $among")
                .query(Int::class.javaObjectType).single()
            if (kept >= MAX_SEARCHES) throw SearchFailure(409, "search_limit", when {
                shared -> "This model keeps at most $MAX_SEARCHES shared searches. Remove one first."
                own -> "You keep at most $MAX_SEARCHES searches of your own for a model. Remove one first."
                else -> "The author already keeps $MAX_SEARCHES searches of their own for this model."
            })
        }
        val taken = among("""
            SELECT EXISTS (SELECT 1 FROM hosted_searches
             WHERE tenant_id = :tenantId AND model_id = :modelId AND $among AND lower(name) = lower(:name)
               AND id IS DISTINCT FROM CAST(:id AS uuid))
        """).param("name", name).param("id", searchId).query(Boolean::class.javaObjectType).single()
        if (taken) throw SearchFailure(409, "search_exists", when {
            shared -> "A shared search already has this name."
            own -> "You already have a search of your own with this name."
            else -> "The author already has a search of their own with this name."
        })
    }

    private fun read(tenantId: String, modelId: String, principal: HostedPrincipal, searchId: String?): List<Search> = jdbc.sql("""
        SELECT CAST(s.id AS text), s.name, s.description, CAST(s.definition AS text), s.shared, s.author_issuer, s.author_subject,
               s.created_at, s.changed_at, COALESCE(p.chosen_name, p.provider_name), f.search_id IS NOT NULL, o.search_id IS NOT NULL
          FROM hosted_searches s
          LEFT JOIN principals p ON p.issuer = s.author_issuer AND p.subject = s.author_subject
          LEFT JOIN hosted_search_favourites f ON f.tenant_id = s.tenant_id AND f.model_id = s.model_id AND f.search_id = s.id
           AND f.issuer = :issuer AND f.subject = :subject
          LEFT JOIN hosted_first_searches o ON o.tenant_id = s.tenant_id AND o.model_id = s.model_id AND o.search_id = s.id
           AND o.issuer = :issuer AND o.subject = :subject
         WHERE s.tenant_id = :tenantId AND s.model_id = :modelId AND (CAST(:id AS uuid) IS NULL OR s.id = CAST(:id AS uuid))
           AND (s.shared OR (s.author_issuer = :issuer AND s.author_subject = :subject))
         ORDER BY lower(s.name), s.shared, s.id
    """.trimIndent()).search(tenantId, modelId, searchId).account(principal)
        .query { row, _ ->
            val author = HostedPrincipal(row.getString(6), row.getString(7))
            Search(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getBoolean(5), author,
                instant(row.getObject(8, OffsetDateTime::class.java)), instant(row.getObject(9, OffsetDateTime::class.java)),
                row.getString(10), author == principal, row.getBoolean(11), row.getBoolean(12))
        }.list()

    private fun record(tenantId: String, binding: HostedModelBinding, actor: HostedPrincipal, action: String, details: Map<String, Any?>) {
        jdbc.sql("""
            INSERT INTO audit_events (tenant_id, workspace_id, model_id, actor_issuer, actor_subject, action, outcome, details)
            VALUES (:tenantId, :workspaceId, :modelId, :issuer, :subject, :action, 'succeeded', CAST(:details AS jsonb))
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", binding.workspaceId).param("modelId", binding.id)
            .account(actor).param("action", action).param("details", Json.encode(details)).update()
    }

    private fun JdbcClient.StatementSpec.search(tenantId: String, modelId: String, searchId: String?) =
        param("tenantId", tenantId).param("modelId", modelId).param("id", searchId)

    private fun JdbcClient.StatementSpec.account(principal: HostedPrincipal) =
        param("issuer", principal.issuer).param("subject", principal.subject)

    private companion object {
        /** For an account's own searches of one model, and for the shared searches of one model. */
        const val MAX_SEARCHES = 200

        /** The search with an identifier, if the account sees it: a shared one, or one of its own. */
        const val SELECT_VISIBLE = """
            SELECT CAST(id AS text) FROM hosted_searches
             WHERE tenant_id = :tenantId AND model_id = :modelId AND id = CAST(:id AS uuid)
               AND (shared OR (author_issuer = :issuer AND author_subject = :subject))"""

        fun missing(): Nothing = throw SearchFailure(404, "not_found", "The requested resource was not found.")

        fun sharingRefused(): Nothing =
            throw SearchFailure(403, "forbidden", "Sharing a search requires an analyst, an editor, a curator or an administrator.")
    }
}
