package org.linkedarchi.platform.hosted

import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** Workspace members, their roles, their access to each model's graphs and invitations by address (TEN-04). */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}/members")
internal class HostedMembersApi(private val members: WorkspaceMembers) {
    @GetMapping
    fun list(@PathVariable tenantId: String, @PathVariable workspaceId: String, @AuthenticationPrincipal user: OidcUser) =
        user.hostedPrincipal().let { respond(members.directory(tenantId, workspaceId, it), it) }

    @PostMapping
    fun add(@PathVariable tenantId: String, @PathVariable workspaceId: String, @AuthenticationPrincipal user: OidcUser,
            @RequestHeader("If-Match", required = false) match: String?, @RequestBody request: MemberRequest) =
        user.hostedPrincipal().let {
            val subject = request.subject?.takeIf { value ->
                value.isNotEmpty() && value == value.trim() && value.length <= 255 && value.none(Char::isISOControl)
            } ?: invalid("Supply the account's subject as the identity provider issues it.")
            respond(members.add(tenantId, workspaceId, it, revision(match), subject, settings(request)), it)
        }

    @PutMapping("/{memberId}")
    fun update(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable memberId: String,
               @AuthenticationPrincipal user: OidcUser, @RequestHeader("If-Match", required = false) match: String?,
               @RequestBody request: MemberRequest) = user.hostedPrincipal().let {
        if (request.subject != null) invalid("A member's account cannot be changed. Remove the member and add the other account.")
        respond(members.update(tenantId, workspaceId, it, revision(match), memberId, settings(request)), it)
    }

    @DeleteMapping("/{memberId}")
    fun remove(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable memberId: String,
               @AuthenticationPrincipal user: OidcUser, @RequestHeader("If-Match", required = false) match: String?) =
        user.hostedPrincipal().let { respond(members.remove(tenantId, workspaceId, it, revision(match), memberId), it) }

    /** The response carries the invitation's token this once; the administrator sends the link to the invitee. */
    @PostMapping("/invitations")
    fun invite(@PathVariable tenantId: String, @PathVariable workspaceId: String, @AuthenticationPrincipal user: OidcUser,
               @RequestHeader("If-Match", required = false) match: String?, @RequestBody request: InvitationRequest) =
        user.hostedPrincipal().let {
            val email = emailAddress(request.email)?.takeIf { value -> value == request.email }
                ?: invalid("Supply one e-mail address, as the invitee's identity provider verifies it.")
            val (directory, created) = members.invite(tenantId, workspaceId, it, revision(match), email,
                settings(MemberRequest(role = request.role, grants = request.grants)))
            ResponseEntity.status(201).eTag("\"${directory.revision}\"").cacheControl(CacheControl.noStore()).body(
                directory.json(it) + ("created" to linkedMapOf("id" to created.id, "token" to created.token,
                    "expiresAt" to created.expiresAt.toString())))
        }

    @DeleteMapping("/invitations/{invitationId}")
    fun revoke(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable invitationId: String,
               @AuthenticationPrincipal user: OidcUser, @RequestHeader("If-Match", required = false) match: String?) =
        user.hostedPrincipal().let { respond(members.revokeInvitation(tenantId, workspaceId, it, revision(match), invitationId), it) }

    @ExceptionHandler(MemberFailure::class)
    fun failure(failure: MemberFailure): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("code" to failure.code, "message" to (failure.message ?: failure.code)))

    private fun respond(directory: MemberDirectory, viewer: HostedPrincipal) =
        ResponseEntity.ok().eTag("\"${directory.revision}\"").body(directory.json(viewer))

    private companion object {
        val entityTag = Regex("\"([a-f0-9]{64})\"")

        fun invalid(message: String): Nothing = throw MemberFailure(400, "invalid_request", message)

        fun revision(match: String?): String {
            if (match == null) throw MemberFailure(428, "revision_required", "Send the member list revision in If-Match.")
            return entityTag.matchEntire(match)?.groupValues?.get(1) ?: invalid("If-Match is not a member list revision.")
        }

        fun settings(request: MemberRequest): MemberSettings {
            val role = request.role?.takeIf { it in workspaceRoles } ?: invalid("Supply one of the workspace roles.")
            val grants = (request.grants ?: invalid("Supply the member's model grants, or an empty list.")).map { grant ->
                val read = graphRoles(grant.readRoles)
                val write = graphRoles(grant.writeRoles)
                if (grant.modelId == null || !read.containsAll(write))
                    invalid("Each grant names a model, the graphs read and, among those, the graphs written.")
                MemberGrant(grant.modelId, read, write)
            }
            if (grants.map { it.modelId }.toSet().size != grants.size) invalid("Supply at most one grant per model.")
            return MemberSettings(role, grants)
        }

        fun graphRoles(roles: List<String?>?): Set<String> {
            val named = roles?.filterNotNull()?.toSet()
            if (roles == null || named == null || named.size != roles.size || !hostedGraphRoles.containsAll(named))
                invalid("Graph roles are model, semantic, views and provenance, each at most once.")
            return named
        }
    }
}

internal data class MemberRequest(val subject: String? = null, val role: String? = null, val grants: List<GrantRequest>? = null)

internal data class InvitationRequest(val email: String? = null, val role: String? = null, val grants: List<GrantRequest>? = null)

internal data class GrantRequest(val modelId: String? = null, val readRoles: List<String?>? = null, val writeRoles: List<String?>? = null)
