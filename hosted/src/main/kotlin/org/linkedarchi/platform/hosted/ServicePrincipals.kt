package org.linkedarchi.platform.hosted

import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64
import java.util.UUID
import org.linkedarchi.platform.Json
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** The roles a service principal holds: a program reads and proposes, and people review, publish and administer (PD-23). */
internal val servicePrincipalRoles = listOf("viewer", "analyst", "editor")

/** The lifetimes of a key, in days, chosen when it is issued. Every key expires. */
internal val serviceKeyLifetimes = listOf(30, 90, 365)
internal const val DEFAULT_SERVICE_KEY_LIFETIME = 90

/** A service principal's keys in force at once: the one in use and its replacement, so that a key rotates without a gap. */
private const val KEYS_IN_FORCE = 2

data class ServicePrincipalSettings(val name: String, val role: String, val grants: List<MemberGrant>)

/** A key as the list shows it: its id and last four characters, never the key or its hash. */
data class ServicePrincipalKey(val id: String, val hint: String, val createdAt: Instant, val createdBy: HostedPrincipal,
                               val expiresAt: Instant, val lastUsedAt: Instant?)

data class ServicePrincipal(val id: String, val name: String, val role: String, val grants: List<MemberGrant>,
                            val createdAt: Instant, val createdBy: HostedPrincipal, val keys: List<ServicePrincipalKey>) {
    val principal get() = HostedPrincipal(SERVICE_PRINCIPAL_ISSUER, id)
}

/** The one moment a key exists outside the program that uses it: the response that issued it. */
data class IssuedServiceKey(val servicePrincipalId: String, val id: String, val key: String, val expiresAt: Instant)

data class ServicePrincipalDirectory(val models: List<MemberModel>, val servicePrincipals: List<ServicePrincipal>) {
    /**
     * Changes with any name, role, grant, issued or revoked key, or model binding setting shown in the list. A key's
     * use changes the time shown, not the revision, so that it never refuses an administrator's change.
     */
    val revision: String by lazy { sha256(Json.encode(json(revision = false, lastUse = false)).toByteArray(Charsets.UTF_8)) }

    fun json(revision: Boolean = true, lastUse: Boolean = true): Map<String, Any?> = linkedMapOf<String, Any?>().apply {
        if (revision) put("revision", this@ServicePrincipalDirectory.revision)
        put("models", models.map {
            linkedMapOf("id" to it.id, "editingEnabled" to it.editingEnabled, "requireGraphGrants" to it.requireGraphGrants)
        })
        put("servicePrincipals", servicePrincipals.map { principal ->
            linkedMapOf(
                "id" to principal.id, "name" to principal.name, "role" to principal.role,
                // The author id its changes carry in reviews and versions.
                "actorId" to principal.principal.editingActorId(),
                "grants" to principal.grants.map {
                    linkedMapOf("modelId" to it.modelId, "readRoles" to ordered(it.readRoles), "writeRoles" to ordered(it.writeRoles))
                },
                "createdAt" to principal.createdAt.toString(), "createdBy" to principal.createdBy.editingActorId(),
                "keys" to principal.keys.map { key ->
                    linkedMapOf<String, Any?>(
                        "id" to key.id, "hint" to "lask_…${key.hint}", "createdAt" to key.createdAt.toString(),
                        "createdBy" to key.createdBy.editingActorId(), "expiresAt" to key.expiresAt.toString(),
                    ).apply { if (lastUse && key.lastUsedAt != null) put("lastUsedAt", key.lastUsedAt.toString()) }
                },
            )
        })
    }

    private fun ordered(roles: Set<String>) = listOf("model", "semantic", "views", "provenance").filter(roles::contains)
}

/**
 * The service principals of a workspace (TEN-03, TEN-04, PD-23): programs with a role and model grants, as members
 * have, and keys that the workspace's administrators issue, rotate and revoke. A service principal is a principal of
 * its own issuer, so its membership and grants pass the checks a member's pass; it reads only the models it is
 * granted, and its changes are proposals. Its record stays after it is removed, so that the audit trail names it.
 */
@Service
class ServicePrincipals(private val jdbc: JdbcClient) {
    private val random = SecureRandom()

    fun directory(tenantId: String, workspaceId: String, principal: HostedPrincipal): ServicePrincipalDirectory {
        authorize(tenantId, workspaceId, principal, lock = false)
        return read(tenantId, workspaceId)
    }

    /**
     * Returns the names of the workspace's service principals, keyed by the author id that their changes carry
     * (PD-23). Removed service principals are included, so that a review still names the program that wrote it.
     */
    fun names(tenantId: String, workspaceId: String): Map<String, String> = jdbc.sql("""
        SELECT issuer, subject, name FROM service_principals WHERE tenant_id = :tenantId AND workspace_id = :workspaceId
    """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
        .query { row, _ -> HostedPrincipal(row.getString(1), row.getString(2)).editingActorId() to row.getString(3) }
        .list().toMap()

    /** Creates a service principal with its role, its grants and its first key, which the response gives this once. */
    @Transactional
    fun create(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String,
               settings: ServicePrincipalSettings, lifetimeDays: Int): Pair<ServicePrincipalDirectory, IssuedServiceKey> {
        open(tenantId, workspaceId, principal, revision, settings)
        requireName(tenantId, workspaceId, settings.name, null)
        val id = UUID.randomUUID().toString()
        val created = HostedPrincipal(SERVICE_PRINCIPAL_ISSUER, id)
        jdbc.sql("INSERT INTO principals (issuer, subject) VALUES (:issuer, :subject)")
            .param("issuer", created.issuer).param("subject", created.subject).update()
        jdbc.sql("""
            INSERT INTO service_principals (tenant_id, id, workspace_id, name, issuer, subject, created_by_issuer, created_by_subject)
            VALUES (:tenantId, CAST(:id AS uuid), :workspaceId, :name, :issuer, :subject, :byIssuer, :bySubject)
        """.trimIndent()).scope(tenantId, workspaceId, created).param("id", id).param("name", settings.name)
            .param("byIssuer", principal.issuer).param("bySubject", principal.subject).update()
        jdbc.sql("""
            INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role)
            VALUES (:tenantId, :workspaceId, :issuer, :subject, :role)
        """.trimIndent()).scope(tenantId, workspaceId, created).param("role", settings.role).update()
        replaceGrants(tenantId, workspaceId, created, settings.grants)
        record(tenantId, workspaceId, principal, "workspace.service-principal.create",
            linkedMapOf("servicePrincipal" to id, "role" to settings.role, "grants" to auditGrants(settings.grants)))
        val key = issue(tenantId, workspaceId, principal, id, lifetimeDays)
        return read(tenantId, workspaceId) to key
    }

    /** Replaces the name, role and grants. A request in progress with one of its keys completes with the earlier ones. */
    @Transactional
    fun update(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String,
               servicePrincipalId: String, settings: ServicePrincipalSettings): ServicePrincipalDirectory {
        val target = find(open(tenantId, workspaceId, principal, revision, settings), servicePrincipalId)
        requireName(tenantId, workspaceId, settings.name, target.id)
        jdbc.sql("UPDATE service_principals SET name = :name WHERE tenant_id = :tenantId AND id = CAST(:id AS uuid)")
            .param("tenantId", tenantId).param("id", target.id).param("name", settings.name).update()
        jdbc.sql("""
            UPDATE workspace_memberships SET role = :role
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND issuer = :issuer AND subject = :subject
        """.trimIndent()).scope(tenantId, workspaceId, target.principal).param("role", settings.role).update()
        replaceGrants(tenantId, workspaceId, target.principal, settings.grants)
        record(tenantId, workspaceId, principal, "workspace.service-principal.update", linkedMapOf(
            "servicePrincipal" to target.id, "previousRole" to target.role, "role" to settings.role, "grants" to auditGrants(settings.grants)))
        return read(tenantId, workspaceId)
    }

    /** Revokes its keys and removes its membership and grants. Its record stays, marked removed. */
    @Transactional
    fun remove(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String,
               servicePrincipalId: String): ServicePrincipalDirectory {
        val target = find(open(tenantId, workspaceId, principal, revision, null), servicePrincipalId)
        val revoked = jdbc.sql("""
            UPDATE service_keys SET revoked_at = CURRENT_TIMESTAMP, revoked_by_issuer = :issuer, revoked_by_subject = :subject
             WHERE tenant_id = :tenantId AND principal_id = CAST(:id AS uuid) AND revoked_at IS NULL
            RETURNING CAST(id AS text)
        """.trimIndent()).param("tenantId", tenantId).param("id", target.id)
            .param("issuer", principal.issuer).param("subject", principal.subject).query(String::class.java).list().filterNotNull().sorted()
        replaceGrants(tenantId, workspaceId, target.principal, emptyList(), leaving = true)
        jdbc.sql("""
            DELETE FROM workspace_memberships
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND issuer = :issuer AND subject = :subject
        """.trimIndent()).scope(tenantId, workspaceId, target.principal).update()
        jdbc.sql("""
            UPDATE service_principals SET removed_at = CURRENT_TIMESTAMP, removed_by_issuer = :issuer, removed_by_subject = :subject
             WHERE tenant_id = :tenantId AND id = CAST(:id AS uuid)
        """.trimIndent()).param("tenantId", tenantId).param("id", target.id)
            .param("issuer", principal.issuer).param("subject", principal.subject).update()
        record(tenantId, workspaceId, principal, "workspace.service-principal.remove",
            linkedMapOf("servicePrincipal" to target.id, "previousRole" to target.role, "revokedKeys" to revoked))
        return read(tenantId, workspaceId)
    }

    /** Issues another key, which the response gives this once, while the service principal has fewer than two in force. */
    @Transactional
    fun issueKey(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String,
                 servicePrincipalId: String, lifetimeDays: Int): Pair<ServicePrincipalDirectory, IssuedServiceKey> {
        val target = find(open(tenantId, workspaceId, principal, revision, null), servicePrincipalId)
        val inForce = jdbc.sql("""
            SELECT count(*) FROM service_keys
             WHERE tenant_id = :tenantId AND principal_id = CAST(:id AS uuid) AND revoked_at IS NULL AND expires_at > CURRENT_TIMESTAMP
        """.trimIndent()).param("tenantId", tenantId).param("id", target.id).query(Int::class.java).single()
        if (inForce >= KEYS_IN_FORCE)
            throw MemberFailure(409, "key_limit", "A service principal has at most two keys in force. Revoke one first.")
        val key = issue(tenantId, workspaceId, principal, target.id, lifetimeDays)
        return read(tenantId, workspaceId) to key
    }

    /** Revokes a key: the next request with it is refused. An expired key is revoked to take it off the list. */
    @Transactional
    fun revokeKey(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String,
                  servicePrincipalId: String, keyId: String): ServicePrincipalDirectory {
        val target = find(open(tenantId, workspaceId, principal, revision, null), servicePrincipalId)
        val key = target.keys.firstOrNull { it.id == keyId } ?: missing()
        jdbc.sql("""
            UPDATE service_keys SET revoked_at = CURRENT_TIMESTAMP, revoked_by_issuer = :issuer, revoked_by_subject = :subject
             WHERE tenant_id = :tenantId AND id = CAST(:id AS uuid)
        """.trimIndent()).param("tenantId", tenantId).param("id", key.id)
            .param("issuer", principal.issuer).param("subject", principal.subject).update()
        record(tenantId, workspaceId, principal, "workspace.service-key.revoke", linkedMapOf("servicePrincipal" to target.id, "key" to key.id))
        return read(tenantId, workspaceId)
    }

    /** A key is `lask_` and 32 random bytes in base64url. The platform keeps its SHA-256 and its last four characters. */
    private fun issue(tenantId: String, workspaceId: String, principal: HostedPrincipal, servicePrincipalId: String,
                      lifetimeDays: Int): IssuedServiceKey {
        require(lifetimeDays in serviceKeyLifetimes)
        val key = "lask_" + Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        val id = UUID.randomUUID().toString()
        // The lifetime is counted in hours. PostgreSQL would add a day in the time zone of the connection, and a day on
        // which summer time starts or ends there does not have 24 hours.
        val expiresAt = jdbc.sql("""
            INSERT INTO service_keys (tenant_id, principal_id, id, token_sha256, hint, created_by_issuer, created_by_subject, expires_at)
            VALUES (:tenantId, CAST(:principalId AS uuid), CAST(:id AS uuid), :hash, :hint, :issuer, :subject,
                    CURRENT_TIMESTAMP + CAST(:days AS integer) * interval '24 hours')
            RETURNING expires_at
        """.trimIndent()).param("tenantId", tenantId).param("principalId", servicePrincipalId).param("id", id)
            .param("hash", serviceKeyHash(key)).param("hint", key.takeLast(4)).param("days", lifetimeDays)
            .param("issuer", principal.issuer).param("subject", principal.subject)
            .query { row, _ -> instant(row.getObject(1, OffsetDateTime::class.java)) }.single()
        record(tenantId, workspaceId, principal, "workspace.service-key.issue",
            linkedMapOf("servicePrincipal" to servicePrincipalId, "key" to id, "expiresAt" to expiresAt.toString()))
        return IssuedServiceKey(servicePrincipalId, id, key, expiresAt)
    }

    /** Lock, authorize and check the revision the caller saw, so each change is made against the current list. */
    private fun open(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String,
                     settings: ServicePrincipalSettings?): ServicePrincipalDirectory {
        authorize(tenantId, workspaceId, principal, lock = true)
        val current = read(tenantId, workspaceId)
        if (current.revision != revision)
            throw MemberFailure(412, "service_principals_changed", "The service principals changed. Reload the list and retry.")
        if (settings != null) {
            val models = current.models.map { it.id }.toSet()
            if (settings.grants.any { it.modelId !in models })
                throw MemberFailure(400, "invalid_request", "A grant names a model that does not belong to this workspace.")
        }
        return current
    }

    private fun authorize(tenantId: String, workspaceId: String, principal: HostedPrincipal, lock: Boolean) {
        // The members' locks, in their order: a change waits for an authorized model write in progress, and a revoked
        // key or a changed role applies from the next request.
        if (lock) jdbc.sql("""
            SELECT model_id FROM hosted_model_bindings
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId ORDER BY model_id FOR SHARE
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId).query(String::class.java).list()
        val role = jdbc.sql("""
            SELECT m.role FROM workspaces w
              JOIN workspace_memberships m ON m.tenant_id = w.tenant_id AND m.workspace_id = w.id
             WHERE w.tenant_id = :tenantId AND w.id = :workspaceId AND m.issuer = :issuer AND m.subject = :subject
        """.trimIndent() + if (lock) " FOR UPDATE OF w, m" else "")
            .scope(tenantId, workspaceId, principal).query(String::class.java).optional().orElse(null) ?: missing()
        // A key never manages keys, whatever its role: it cannot make another, or keep itself after a revocation.
        if (!managesMembers(role) || principal.isService)
            throw MemberFailure(403, "forbidden", "Managing service principals requires a workspace administrator.")
    }

    private fun requireName(tenantId: String, workspaceId: String, name: String, except: String?) {
        val taken = jdbc.sql("""
            SELECT EXISTS (SELECT 1 FROM service_principals
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND removed_at IS NULL AND lower(name) = lower(:name)
               AND CAST(id AS text) <> :except)
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId).param("name", name)
            .param("except", except ?: "").query(Boolean::class.javaObjectType).single()
        if (taken) throw MemberFailure(409, "service_principal_exists", "Another service principal of the workspace has this name.")
    }

    private fun read(tenantId: String, workspaceId: String): ServicePrincipalDirectory {
        val models = jdbc.sql("""
            SELECT model_id, editing_enabled, require_graph_grants FROM hosted_model_bindings
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND removed_at IS NULL ORDER BY model_id
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .query { row, _ -> MemberModel(row.getString(1), row.getBoolean(2), row.getBoolean(3)) }.list()
        val grants = jdbc.sql("""
            SELECT g.subject, g.model_id, g.read_roles, g.write_roles
              FROM hosted_model_graph_grants g
              JOIN hosted_model_bindings b ON b.tenant_id = g.tenant_id AND b.model_id = g.model_id
             WHERE b.tenant_id = :tenantId AND b.workspace_id = :workspaceId AND b.removed_at IS NULL AND g.issuer = '$SERVICE_PRINCIPAL_ISSUER'
             ORDER BY g.model_id
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .query { row, _ -> row.getString(1) to MemberGrant(row.getString(2), roles(row.getArray(3)), roles(row.getArray(4))) }
            .list().groupBy({ it.first }, { it.second })
        // Revoked keys leave the list. An expired one stays, with its expiry, until it is revoked.
        val keys = jdbc.sql("""
            SELECT CAST(k.principal_id AS text), CAST(k.id AS text), k.hint, k.created_at, k.created_by_issuer, k.created_by_subject,
                   k.expires_at, k.last_used_at
              FROM service_keys k JOIN service_principals s ON s.tenant_id = k.tenant_id AND s.id = k.principal_id
             WHERE s.tenant_id = :tenantId AND s.workspace_id = :workspaceId AND s.removed_at IS NULL AND k.revoked_at IS NULL
             ORDER BY k.created_at, k.id
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .query { row, _ ->
                row.getString(1) to ServicePrincipalKey(row.getString(2), row.getString(3),
                    instant(row.getObject(4, OffsetDateTime::class.java)), HostedPrincipal(row.getString(5), row.getString(6)),
                    instant(row.getObject(7, OffsetDateTime::class.java)), row.getObject(8, OffsetDateTime::class.java)?.let(::instant))
            }.list().groupBy({ it.first }, { it.second })
        val principals = jdbc.sql("""
            SELECT CAST(s.id AS text), s.name, m.role, s.created_at, s.created_by_issuer, s.created_by_subject
              FROM service_principals s
              JOIN workspace_memberships m ON m.tenant_id = s.tenant_id AND m.workspace_id = s.workspace_id
               AND m.issuer = s.issuer AND m.subject = s.subject
             WHERE s.tenant_id = :tenantId AND s.workspace_id = :workspaceId AND s.removed_at IS NULL
             ORDER BY lower(s.name), s.id
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .query { row, _ ->
                val id = row.getString(1)
                ServicePrincipal(id, row.getString(2), row.getString(3), grants[id].orEmpty(),
                    instant(row.getObject(4, OffsetDateTime::class.java)), HostedPrincipal(row.getString(5), row.getString(6)),
                    keys[id].orEmpty())
            }.list()
        return ServicePrincipalDirectory(models, principals)
    }

    /** Replaces the grants as those of a member, whose access to removed models stays until they leave (PD-30). */
    private fun replaceGrants(tenantId: String, workspaceId: String, member: HostedPrincipal, grants: List<MemberGrant>,
                              leaving: Boolean = false) {
        jdbc.sql("""
            DELETE FROM hosted_model_graph_grants g USING hosted_model_bindings b
             WHERE b.tenant_id = g.tenant_id AND b.model_id = g.model_id
               AND g.tenant_id = :tenantId AND b.workspace_id = :workspaceId AND g.issuer = :issuer AND g.subject = :subject
        """.trimIndent() + if (leaving) "" else " AND b.removed_at IS NULL").scope(tenantId, workspaceId, member).update()
        for (grant in grants) jdbc.sql("""
            INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (:tenantId, :modelId, :issuer, :subject, string_to_array(:readRoles, ','), string_to_array(:writeRoles, ','))
        """.trimIndent()).param("tenantId", tenantId).param("modelId", grant.modelId)
            .param("issuer", member.issuer).param("subject", member.subject)
            .param("readRoles", grant.readRoles.joinToString(",")).param("writeRoles", grant.writeRoles.joinToString(",")).update()
    }

    /** The trail names the service principal and its keys by id; it never has a key or a key's hash. */
    private fun record(tenantId: String, workspaceId: String, actor: HostedPrincipal, action: String, details: Map<String, Any?>) {
        jdbc.sql("""
            INSERT INTO audit_events (tenant_id, workspace_id, actor_issuer, actor_subject, action, outcome, details)
            VALUES (:tenantId, :workspaceId, :issuer, :subject, :action, 'succeeded', CAST(:details AS jsonb))
        """.trimIndent()).scope(tenantId, workspaceId, actor)
            .param("action", action).param("details", Json.encode(details)).update()
    }

    private fun JdbcClient.StatementSpec.scope(tenantId: String, workspaceId: String, principal: HostedPrincipal) =
        param("tenantId", tenantId).param("workspaceId", workspaceId).param("issuer", principal.issuer).param("subject", principal.subject)

    private companion object {
        fun missing(): Nothing = throw MemberFailure(404, "not_found", "The requested resource was not found.")

        fun find(current: ServicePrincipalDirectory, id: String): ServicePrincipal =
            current.servicePrincipals.firstOrNull { it.id == id } ?: missing()

        fun roles(value: java.sql.Array): Set<String> =
            try { (value.array as Array<*>).map { it as String }.toSet() } finally { value.free() }
    }
}
