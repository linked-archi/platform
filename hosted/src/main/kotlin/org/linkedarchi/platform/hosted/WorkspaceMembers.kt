package org.linkedarchi.platform.hosted

import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import org.linkedarchi.platform.Json
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

internal val workspaceRoles = listOf("viewer", "analyst", "editor", "curator", "administrator")

/** The one rule for who manages a workspace's members and their model access (TEN-03, TEN-04). */
internal fun managesMembers(role: String) = role == "administrator"

internal class MemberFailure(val status: Int, val code: String, message: String) : RuntimeException(message)

data class MemberGrant(val modelId: String, val readRoles: Set<String>, val writeRoles: Set<String>)

data class MemberSettings(val role: String, val grants: List<MemberGrant>)

data class MemberModel(val id: String, val editingEnabled: Boolean, val requireGraphGrants: Boolean)

/**
 * [email] is the address the identity provider verified at the member's last sign-in, if it reported one. [name] is the
 * name that the other members see, if the member has one (PD-31).
 */
data class WorkspaceMember(val principal: HostedPrincipal, val role: String, val grants: List<MemberGrant>,
                           val email: String? = null, val lastSignInAt: Instant? = null, val name: String? = null) {
    val id get() = principal.editingActorId()
}

/** A pending invitation: neither accepted nor revoked, and not expired. */
data class MemberInvitation(val id: String, val email: String, val role: String, val grants: List<MemberGrant>,
                            val createdAt: Instant, val expiresAt: Instant)

/** The one moment an invitation's token exists outside the invitee's link: the response that created it. */
data class CreatedInvitation(val id: String, val token: String, val expiresAt: Instant)

data class MemberDirectory(val models: List<MemberModel>, val members: List<WorkspaceMember>,
                           val invitations: List<MemberInvitation> = emptyList()) {
    /**
     * Changes with any role, grant, invitation or model binding setting shown in the directory. A member's
     * sign-in changes the name, the address and the time shown, not the revision, so it never refuses an
     * administrator's change.
     */
    val revision: String by lazy {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(Json.encode(json(null, profiles = false) - "revision").toByteArray(Charsets.UTF_8))
        HexFormat.of().formatHex(digest)
    }

    fun json(viewer: HostedPrincipal?, profiles: Boolean = true): Map<String, Any?> = linkedMapOf(
        "revision" to if (viewer == null) "" else revision,
        "models" to models.map {
            linkedMapOf("id" to it.id, "editingEnabled" to it.editingEnabled, "requireGraphGrants" to it.requireGraphGrants)
        },
        "members" to members.map { member ->
            linkedMapOf<String, Any?>(
                "id" to member.id, "issuer" to member.principal.issuer, "subject" to member.principal.subject,
                "self" to (member.principal == viewer), "role" to member.role, "grants" to grants(member.grants),
            ).apply {
                if (profiles && member.name != null) put("name", member.name)
                if (profiles && member.email != null) put("email", member.email)
                if (profiles && member.lastSignInAt != null) put("lastSignInAt", member.lastSignInAt.toString())
            }
        },
        "invitations" to invitations.map {
            linkedMapOf("id" to it.id, "email" to it.email, "role" to it.role, "grants" to grants(it.grants),
                "createdAt" to it.createdAt.toString(), "expiresAt" to it.expiresAt.toString())
        },
    )

    private fun grants(grants: List<MemberGrant>) = grants.map {
        linkedMapOf("modelId" to it.modelId, "readRoles" to ordered(it.readRoles), "writeRoles" to ordered(it.writeRoles))
    }

    private fun ordered(roles: Set<String>) = graphRoleOrder.filter(roles::contains)

    private companion object {
        val graphRoleOrder = listOf("model", "semantic", "views", "provenance")
    }
}

/** What an invitation link leads to for the signed-in account. */
sealed interface InvitationState {
    /** Unknown, expired, revoked or already used. */
    data object Invalid : InvitationState
    /** The identity provider reported no verified address for the account. */
    data object Unverified : InvitationState
    data object OtherAddress : InvitationState
    data class AlreadyMember(val tenantId: String, val workspaceName: String, val modelId: String?) : InvitationState
    /** [email] is the signed-in account's verified address, which matched the invited one. */
    data class Open(val workspaceName: String, val role: String, val email: String) : InvitationState
    data class Accepted(val tenantId: String, val workspaceName: String, val role: String, val modelId: String?) : InvitationState
}

@Service
class WorkspaceMembers(private val jdbc: JdbcClient, private val models: HostedModelRegistry) {
    private val random = SecureRandom()

    fun directory(tenantId: String, workspaceId: String, principal: HostedPrincipal): MemberDirectory {
        authorize(tenantId, workspaceId, principal, lock = false)
        return read(tenantId, workspaceId)
    }

    /**
     * Invites an address with a role and model grants. The token goes out once, in the response; the platform keeps
     * its SHA-256 only. The invitee becomes a member on accepting it with an account whose identity provider has
     * verified that address (TEN-04).
     */
    @Transactional
    fun invite(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String,
               email: String, settings: MemberSettings): Pair<MemberDirectory, CreatedInvitation> {
        val current = open(tenantId, workspaceId, principal, revision, settings)
        if (current.members.any { it.email.equals(email, ignoreCase = true) })
            throw MemberFailure(409, "member_exists", "A member already signs in with this address.")
        if (current.invitations.any { it.email.equals(email, ignoreCase = true) })
            throw MemberFailure(409, "invitation_exists", "This address has a pending invitation. Revoke it to send a new one.")
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))
        val id = UUID.randomUUID()
        // The lifetime is counted in hours. PostgreSQL would add a day in the time zone of the connection, and a day on
        // which summer time starts or ends there does not have 24 hours.
        val expiresAt = jdbc.sql("""
            INSERT INTO workspace_invitations (tenant_id, workspace_id, id, token_sha256, email, role,
                                               invited_by_issuer, invited_by_subject, expires_at)
            VALUES (:tenantId, :workspaceId, :id, :token, :email, :role, :issuer, :subject,
                    CURRENT_TIMESTAMP + 7 * interval '24 hours')
            RETURNING expires_at
        """.trimIndent()).scope(tenantId, workspaceId, principal).param("id", id).param("token", invitationTokenHash(token))
            .param("email", email).param("role", settings.role)
            .query { row, _ -> instant(row.getObject(1, OffsetDateTime::class.java)) }.single()
        for (grant in settings.grants) jdbc.sql("""
            INSERT INTO workspace_invitation_grants (tenant_id, workspace_id, invitation_id, model_id, read_roles, write_roles)
            VALUES (:tenantId, :workspaceId, :id, :modelId, string_to_array(:readRoles, ','), string_to_array(:writeRoles, ','))
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId).param("id", id)
            .param("modelId", grant.modelId).param("readRoles", grant.readRoles.joinToString(","))
            .param("writeRoles", grant.writeRoles.joinToString(",")).update()
        record(tenantId, workspaceId, principal, "workspace.invitation.create", invitationDetails(id.toString(), settings))
        return read(tenantId, workspaceId) to CreatedInvitation(id.toString(), token, expiresAt)
    }

    @Transactional
    fun revokeInvitation(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String,
                         invitationId: String): MemberDirectory {
        val current = open(tenantId, workspaceId, principal, revision, null)
        val invitation = current.invitations.firstOrNull { it.id == invitationId } ?: missingMember()
        jdbc.sql("""
            UPDATE workspace_invitations SET revoked_at = CURRENT_TIMESTAMP
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND id = CAST(:id AS uuid)
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId).param("id", invitation.id).update()
        record(tenantId, workspaceId, principal, "workspace.invitation.revoke", linkedMapOf("invitation" to invitation.id))
        return read(tenantId, workspaceId)
    }

    /**
     * Keeps a member's verified address, the name that the identity provider gave and the sign-in time, so that the
     * member list shows names and addresses rather than subjects. An account that belongs to no workspace is not
     * recorded.
     */
    fun signedIn(principal: HostedPrincipal, email: String?, name: String?) {
        jdbc.sql("""
            UPDATE principals p
               SET email = :email, provider_name = :name, actor_id = :actorId, last_sign_in_at = CURRENT_TIMESTAMP
             WHERE p.issuer = :issuer AND p.subject = :subject
               AND EXISTS (SELECT 1 FROM workspace_memberships m WHERE m.issuer = p.issuer AND m.subject = p.subject)
        """.trimIndent()).param("issuer", principal.issuer).param("subject", principal.subject).param("email", email)
            .param("name", name).param("actorId", principal.editingActorId()).update()
    }

    /** Whether a link's token names a pending invitation, before anyone signs in. */
    fun invitationPending(tokenHash: String): Boolean = pendingInvitation(tokenHash, lock = false) != null

    /** What the invitation offers the signed-in account, without changing anything. */
    @Transactional(readOnly = true)
    fun viewInvitation(tokenHash: String, principal: HostedPrincipal, email: String?): InvitationState {
        val invitation = pendingInvitation(tokenHash, lock = false) ?: return InvitationState.Invalid
        return refusal(invitation, principal, email)
            ?: InvitationState.Open(invitation.workspaceName, invitation.role, checkNotNull(email))
    }

    /**
     * Makes the signed-in account a member with the invitation's role and grants, when its identity provider has
     * verified the invited address, and spends the invitation.
     */
    @Transactional
    fun acceptInvitation(tokenHash: String, principal: HostedPrincipal, email: String?, name: String?): InvitationState {
        val (tenantId, workspaceId) = jdbc.sql("SELECT tenant_id, workspace_id FROM workspace_invitations WHERE token_sha256 = :hash")
            .param("hash", tokenHash).query { row, _ -> row.getString(1) to row.getString(2) }.optional().orElse(null)
            ?: return InvitationState.Invalid
        // The order of the other membership changes: the workspace's model bindings, the workspace, then the invitation.
        jdbc.sql("""
            SELECT model_id FROM hosted_model_bindings
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId ORDER BY model_id FOR SHARE
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId).query(String::class.java).list()
        jdbc.sql("SELECT id FROM workspaces WHERE tenant_id = :tenantId AND id = :workspaceId FOR UPDATE")
            .param("tenantId", tenantId).param("workspaceId", workspaceId).query(String::class.java).single()
        val invitation = pendingInvitation(tokenHash, lock = true) ?: return InvitationState.Invalid
        refusal(invitation, principal, email)?.let { return it }

        jdbc.sql("""
            INSERT INTO principals (issuer, subject, email, provider_name, actor_id, last_sign_in_at)
            VALUES (:issuer, :subject, :email, :name, :actorId, CURRENT_TIMESTAMP)
            ON CONFLICT (issuer, subject) DO UPDATE
               SET email = EXCLUDED.email, provider_name = EXCLUDED.provider_name, actor_id = EXCLUDED.actor_id,
                   last_sign_in_at = COALESCE(principals.last_sign_in_at, EXCLUDED.last_sign_in_at)
        """.trimIndent()).param("issuer", principal.issuer).param("subject", principal.subject).param("email", email)
            .param("name", name).param("actorId", principal.editingActorId()).update()
        jdbc.sql("""
            INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role)
            VALUES (:tenantId, :workspaceId, :issuer, :subject, :role)
        """.trimIndent()).scope(tenantId, workspaceId, principal).param("role", invitation.role).update()
        val grants = read(tenantId, workspaceId).let { directory ->
            directory.invitations.single { it.id == invitation.id }.grants
        }
        replaceGrants(tenantId, workspaceId, principal, grants)
        jdbc.sql("""
            UPDATE workspace_invitations
               SET accepted_at = CURRENT_TIMESTAMP, accepted_by_issuer = :issuer, accepted_by_subject = :subject
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND id = CAST(:id AS uuid)
        """.trimIndent()).scope(tenantId, workspaceId, principal).param("id", invitation.id).update()
        record(tenantId, workspaceId, principal, "workspace.invitation.accept",
            invitationDetails(invitation.id, MemberSettings(invitation.role, grants)) + ("member" to principal.editingActorId()))
        return InvitationState.Accepted(tenantId, invitation.workspaceName, invitation.role, firstModel(tenantId, workspaceId, principal))
    }

    private data class PendingInvitation(val tenantId: String, val workspaceId: String, val id: String, val email: String,
                                         val role: String, val workspaceName: String)

    private fun pendingInvitation(tokenHash: String, lock: Boolean): PendingInvitation? = jdbc.sql("""
        SELECT i.tenant_id, i.workspace_id, CAST(i.id AS text), i.email, i.role, w.name
          FROM workspace_invitations i JOIN workspaces w ON w.tenant_id = i.tenant_id AND w.id = i.workspace_id
         WHERE i.token_sha256 = :hash AND i.accepted_at IS NULL AND i.revoked_at IS NULL AND i.expires_at > CURRENT_TIMESTAMP
    """.trimIndent() + if (lock) " FOR UPDATE OF i" else "").param("hash", tokenHash)
        .query { row, _ ->
            PendingInvitation(row.getString(1), row.getString(2), row.getString(3), row.getString(4), row.getString(5), row.getString(6))
        }.optional().orElse(null)

    /** Why the account cannot accept: the details of the workspace go only to an account with the invited address. */
    private fun refusal(invitation: PendingInvitation, principal: HostedPrincipal, email: String?): InvitationState? {
        if (email == null) return InvitationState.Unverified
        if (!email.equals(invitation.email, ignoreCase = true)) return InvitationState.OtherAddress
        val member = jdbc.sql("""
            SELECT EXISTS (SELECT 1 FROM workspace_memberships
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND issuer = :issuer AND subject = :subject)
        """.trimIndent()).scope(invitation.tenantId, invitation.workspaceId, principal)
            .query(Boolean::class.javaObjectType).single()
        return if (!member) null else InvitationState.AlreadyMember(invitation.tenantId, invitation.workspaceName,
            firstModel(invitation.tenantId, invitation.workspaceId, principal))
    }

    private fun firstModel(tenantId: String, workspaceId: String, principal: HostedPrincipal): String? =
        models.list(tenantId, workspaceId, principal).firstOrNull()?.id

    @Transactional
    fun add(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String,
            subject: String, settings: MemberSettings): MemberDirectory {
        val current = open(tenantId, workspaceId, principal, revision, settings)
        val added = HostedPrincipal(principal.issuer, subject)
        if (current.members.any { it.principal == added })
            throw MemberFailure(409, "member_exists", "This account is already a member of the workspace.")
        jdbc.sql("INSERT INTO principals (issuer, subject) VALUES (:issuer, :subject) ON CONFLICT DO NOTHING")
            .param("issuer", added.issuer).param("subject", added.subject).update()
        jdbc.sql("""
            INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role)
            VALUES (:tenantId, :workspaceId, :issuer, :subject, :role)
        """.trimIndent()).scope(tenantId, workspaceId, added).param("role", settings.role).update()
        replaceGrants(tenantId, workspaceId, added, settings.grants)
        record(tenantId, workspaceId, principal, "workspace.member.add", added, null, settings)
        return read(tenantId, workspaceId)
    }

    @Transactional
    fun update(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String,
               memberId: String, settings: MemberSettings): MemberDirectory {
        val current = open(tenantId, workspaceId, principal, revision, settings)
        val member = current.members.firstOrNull { it.id == memberId } ?: missingMember()
        requireAdministrator(current, member, settings.role)
        jdbc.sql("""
            UPDATE workspace_memberships SET role = :role
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND issuer = :issuer AND subject = :subject
        """.trimIndent()).scope(tenantId, workspaceId, member.principal).param("role", settings.role).update()
        replaceGrants(tenantId, workspaceId, member.principal, settings.grants)
        record(tenantId, workspaceId, principal, "workspace.member.update", member.principal, member.role, settings)
        return read(tenantId, workspaceId)
    }

    @Transactional
    fun remove(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String, memberId: String): MemberDirectory {
        val current = open(tenantId, workspaceId, principal, revision, null)
        val member = current.members.firstOrNull { it.id == memberId } ?: missingMember()
        requireAdministrator(current, member, null)
        replaceGrants(tenantId, workspaceId, member.principal, emptyList(), leaving = true)
        jdbc.forgetSearchesOf(tenantId, workspaceId, member.principal)
        jdbc.forgetReportDefinitionsOf(tenantId, workspaceId, member.principal)
        jdbc.sql("""
            DELETE FROM workspace_memberships
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND issuer = :issuer AND subject = :subject
        """.trimIndent()).scope(tenantId, workspaceId, member.principal).update()
        // The platform keeps an address, a sign-in time and settings for members only: none once no workspace has the
        // account. The name stays, because the reviews and versions that the account wrote still show it (PD-31).
        jdbc.sql("""
            UPDATE principals p SET email = NULL, last_sign_in_at = NULL
             WHERE p.issuer = :issuer AND p.subject = :subject
               AND NOT EXISTS (SELECT 1 FROM workspace_memberships m WHERE m.issuer = p.issuer AND m.subject = p.subject)
        """.trimIndent()).param("issuer", member.principal.issuer).param("subject", member.principal.subject).update()
        jdbc.sql("""
            DELETE FROM account_settings s
             WHERE s.tenant_id = :tenantId AND s.issuer = :issuer AND s.subject = :subject
               AND NOT EXISTS (SELECT 1 FROM workspace_memberships m
                                WHERE m.tenant_id = s.tenant_id AND m.issuer = s.issuer AND m.subject = s.subject)
        """.trimIndent()).param("tenantId", tenantId).param("issuer", member.principal.issuer)
            .param("subject", member.principal.subject).update()
        record(tenantId, workspaceId, principal, "workspace.member.remove", member.principal, member.role, null)
        return read(tenantId, workspaceId)
    }

    /** Lock, authorize and check the revision the caller saw, so each change is made against the current directory. */
    private fun open(tenantId: String, workspaceId: String, principal: HostedPrincipal, revision: String,
                     settings: MemberSettings?): MemberDirectory {
        authorize(tenantId, workspaceId, principal, lock = true)
        val current = read(tenantId, workspaceId)
        if (current.revision != revision)
            throw MemberFailure(412, "members_changed", "The workspace members changed. Reload the list and retry.")
        if (settings != null) {
            val models = current.models.map { it.id }.toSet()
            if (settings.grants.any { it.modelId !in models })
                throw MemberFailure(400, "invalid_request", "A grant names a model that does not belong to this workspace.")
        }
        return current
    }

    private fun authorize(tenantId: String, workspaceId: String, principal: HostedPrincipal, lock: Boolean) {
        // Model writes lock their binding before the workspace and membership. Take the same order here, so that
        // a role or grant change waits for an authorized write in progress instead of racing or deadlocking it.
        if (lock) jdbc.sql("""
            SELECT model_id FROM hosted_model_bindings
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId ORDER BY model_id FOR SHARE
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId).query(String::class.java).list()
        val role = jdbc.sql("""
            SELECT m.role FROM workspaces w
              JOIN workspace_memberships m ON m.tenant_id = w.tenant_id AND m.workspace_id = w.id
             WHERE w.tenant_id = :tenantId AND w.id = :workspaceId AND m.issuer = :issuer AND m.subject = :subject
        """.trimIndent() + if (lock) " FOR UPDATE OF w, m" else "")
            .scope(tenantId, workspaceId, principal).query(String::class.java).optional()
            .orElseThrow { MemberFailure(404, "not_found", "The requested resource was not found.") }
        // A key never manages members, whatever its role (PD-23).
        if (!managesMembers(role) || principal.isService)
            throw MemberFailure(403, "forbidden", "Managing members requires a workspace administrator.")
    }

    private fun read(tenantId: String, workspaceId: String): MemberDirectory {
        val models = jdbc.sql("""
            SELECT model_id, editing_enabled, require_graph_grants FROM hosted_model_bindings
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId AND removed_at IS NULL ORDER BY model_id
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .query { row, _ -> MemberModel(row.getString(1), row.getBoolean(2), row.getBoolean(3)) }.list()
        val grants = jdbc.sql("""
            SELECT g.issuer, g.subject, g.model_id, g.read_roles, g.write_roles
              FROM hosted_model_graph_grants g
              JOIN hosted_model_bindings b ON b.tenant_id = g.tenant_id AND b.model_id = g.model_id
             WHERE b.tenant_id = :tenantId AND b.workspace_id = :workspaceId AND b.removed_at IS NULL ORDER BY g.model_id
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .query { row, _ ->
                HostedPrincipal(row.getString(1), row.getString(2)) to
                    MemberGrant(row.getString(3), roles(row.getArray(4)), roles(row.getArray(5)))
            }.list().groupBy({ it.first }, { it.second })
        // Service principals have a list of their own: the member routes never reach one (PD-23).
        val members = jdbc.sql("""
            SELECT m.issuer, m.subject, m.role, p.email, p.last_sign_in_at, COALESCE(p.chosen_name, p.provider_name)
              FROM workspace_memberships m JOIN principals p ON p.issuer = m.issuer AND p.subject = m.subject
             WHERE m.tenant_id = :tenantId AND m.workspace_id = :workspaceId AND m.issuer <> '$SERVICE_PRINCIPAL_ISSUER'
             ORDER BY m.issuer, m.subject
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .query { row, _ ->
                val principal = HostedPrincipal(row.getString(1), row.getString(2))
                WorkspaceMember(principal, row.getString(3), grants[principal].orEmpty(),
                    row.getString(4), row.getObject(5, OffsetDateTime::class.java)?.let(::instant), row.getString(6))
            }.list()
        // A grant on a model that is removed or no longer bound to the workspace is not shown and is not given on acceptance.
        val invitationGrants = jdbc.sql("""
            SELECT CAST(ig.invitation_id AS text), ig.model_id, ig.read_roles, ig.write_roles
              FROM workspace_invitation_grants ig
              JOIN hosted_model_bindings b ON b.tenant_id = ig.tenant_id AND b.model_id = ig.model_id
               AND b.workspace_id = ig.workspace_id AND b.removed_at IS NULL
             WHERE ig.tenant_id = :tenantId AND ig.workspace_id = :workspaceId ORDER BY ig.model_id
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .query { row, _ -> row.getString(1) to MemberGrant(row.getString(2), roles(row.getArray(3)), roles(row.getArray(4))) }
            .list().groupBy({ it.first }, { it.second })
        val invitations = jdbc.sql("""
            SELECT CAST(id AS text), email, role, created_at, expires_at FROM workspace_invitations
             WHERE tenant_id = :tenantId AND workspace_id = :workspaceId
               AND accepted_at IS NULL AND revoked_at IS NULL AND expires_at > CURRENT_TIMESTAMP
             ORDER BY created_at, id
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .query { row, _ ->
                val id = row.getString(1)
                MemberInvitation(id, row.getString(2), row.getString(3), invitationGrants[id].orEmpty(),
                    instant(row.getObject(4, OffsetDateTime::class.java)), instant(row.getObject(5, OffsetDateTime::class.java)))
            }.list()
        return MemberDirectory(models, members, invitations)
    }

    /** A workspace keeps an administrator, or nobody could manage it again without an operator. */
    private fun requireAdministrator(current: MemberDirectory, member: WorkspaceMember, newRole: String?) {
        if (!managesMembers(member.role) || (newRole != null && managesMembers(newRole))) return
        if (current.members.none { it.id != member.id && managesMembers(it.role) })
            throw MemberFailure(409, "last_administrator", "A workspace keeps at least one administrator.")
    }

    /**
     * Replaces the member's access to the workspace's models. Access to a removed model is not shown to an administrator,
     * so it stays as it is and is there again when an operator brings the model back (PD-30). For a member who is
     * [leaving] the workspace, that access goes too.
     */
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

    /**
     * Gives access to a model that is being added or that can be edited from now on, in the caller's transaction. Without
     * [only], every member and every open invitation gets it: each reads the whole model, and those whose role changes
     * models also change it. With [only], that member alone gets it. Whoever has a grant for the model already keeps
     * that grant. A service principal gets no access, because an administrator gives a program each of its models
     * (PD-23, PD-29, PD-30).
     */
    internal fun grantModel(tenantId: String, workspaceId: String, modelId: String, only: HostedPrincipal?) {
        fun JdbcClient.StatementSpec.model() = param("tenantId", tenantId).param("workspaceId", workspaceId)
            .param("modelId", modelId).param("roles", hostedGraphRoles.joinToString(","))
        val members = jdbc.sql("""
            INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            SELECT m.tenant_id, :modelId, m.issuer, m.subject, string_to_array(:roles, ','), $GRAPHS_CHANGED_BY_ROLE
              FROM workspace_memberships m
             WHERE m.tenant_id = :tenantId AND m.workspace_id = :workspaceId AND m.issuer <> '$SERVICE_PRINCIPAL_ISSUER'
        """.trimIndent() + (if (only == null) "" else " AND m.issuer = :issuer AND m.subject = :subject") + " ON CONFLICT DO NOTHING").model()
        if (only == null) members.update()
        else members.param("issuer", only.issuer).param("subject", only.subject).update()
        if (only == null) jdbc.sql("""
            INSERT INTO workspace_invitation_grants (tenant_id, workspace_id, invitation_id, model_id, read_roles, write_roles)
            SELECT m.tenant_id, m.workspace_id, m.id, :modelId, string_to_array(:roles, ','), $GRAPHS_CHANGED_BY_ROLE
              FROM workspace_invitations m
             WHERE m.tenant_id = :tenantId AND m.workspace_id = :workspaceId
               AND m.accepted_at IS NULL AND m.revoked_at IS NULL AND m.expires_at > CURRENT_TIMESTAMP
            ON CONFLICT DO NOTHING
        """.trimIndent()).model().update()
    }

    private fun record(tenantId: String, workspaceId: String, actor: HostedPrincipal, action: String,
                       member: HostedPrincipal, previousRole: String?, settings: MemberSettings?) {
        val details = linkedMapOf<String, Any?>("member" to member.editingActorId())
        if (previousRole != null) details["previousRole"] = previousRole
        if (settings != null) {
            details["role"] = settings.role
            details["grants"] = auditGrants(settings.grants)
        }
        record(tenantId, workspaceId, actor, action, details)
    }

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
        /** The graphs of a model that the member or the invitation in the row `m` changes, by its role. */
        const val GRAPHS_CHANGED_BY_ROLE =
            "CASE WHEN m.role IN ('editor', 'curator', 'administrator') THEN string_to_array(:roles, ',') ELSE ARRAY[]::text[] END"

        fun missingMember(): Nothing = throw MemberFailure(404, "not_found", "The requested resource was not found.")

        fun roles(value: java.sql.Array): Set<String> =
            try { (value.array as Array<*>).map { it as String }.toSet() } finally { value.free() }
    }
}

/** The audit trail names the invitation, never its address: the invitation keeps that. */
internal fun invitationDetails(invitationId: String, settings: MemberSettings): Map<String, Any?> =
    linkedMapOf("invitation" to invitationId, "role" to settings.role, "grants" to auditGrants(settings.grants))

internal fun auditGrants(grants: List<MemberGrant>) = grants.map {
    mapOf("modelId" to it.modelId, "readRoles" to it.readRoles.sorted(), "writeRoles" to it.writeRoles.sorted())
}

internal fun invitationTokenHash(token: String): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.US_ASCII)))

/** Seconds are enough for the times shown, and every client parses them. */
internal fun instant(value: OffsetDateTime): Instant = value.toInstant().truncatedTo(ChronoUnit.SECONDS)

/** A plausible single address, as an identity provider reports it or an administrator types it. */
internal fun emailAddress(value: String?): String? = value?.trim()?.takeIf {
    it.length in 3..254 && it.count { c -> c == '@' } == 1 && !it.startsWith('@') && !it.endsWith('@') &&
        it.none { c -> c.isWhitespace() || c.isISOControl() || c in "<>()[],;:\\\"" }
}
