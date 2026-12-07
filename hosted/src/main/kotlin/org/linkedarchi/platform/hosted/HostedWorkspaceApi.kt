package org.linkedarchi.platform.hosted

import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
internal class HostedWorkspaceApi(private val workspaces: WorkspaceRegistry) {
    @GetMapping("/health")
    fun health() = mapOf("status" to "ok")

    @GetMapping("/api/v1/session")
    fun session(@AuthenticationPrincipal user: OidcUser, csrf: CsrfToken): Map<String, String> {
        val principal = user.hostedPrincipal()
        return mapOf(
            "issuer" to principal.issuer, "subject" to principal.subject,
            "csrfToken" to csrf.token, "csrfHeader" to csrf.headerName,
        )
    }

    @GetMapping("/api/v1/tenants/{tenantId}/workspaces")
    fun list(@PathVariable tenantId: String, @AuthenticationPrincipal user: OidcUser) =
        mapOf("workspaces" to workspaces.list(tenantId, user.hostedPrincipal()))

    @GetMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}")
    fun find(@PathVariable tenantId: String, @PathVariable workspaceId: String, @AuthenticationPrincipal user: OidcUser) =
        workspaces.find(tenantId, workspaceId, user.hostedPrincipal()) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

    @PatchMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}")
    fun rename(
        @PathVariable tenantId: String, @PathVariable workspaceId: String,
        @AuthenticationPrincipal user: OidcUser, @RequestBody request: RenameWorkspace,
    ): WorkspaceMembership {
        val name = request.name?.trim()?.takeIf { it.isNotEmpty() && it.length <= 120 && it.none(Char::isISOControl) }
            ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Use a workspace name of 1–120 characters.")
        return try {
            workspaces.rename(tenantId, workspaceId, user.hostedPrincipal(), name)
        } catch (_: WorkspaceNotFound) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND)
        } catch (_: WorkspaceForbidden) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN)
        }
    }
}

internal fun OidcUser.hostedPrincipal(): HostedPrincipal {
    val issuer = idToken.issuer?.toString()
    val subject = this.subject
    if (issuer.isNullOrBlank() || subject.isNullOrBlank()) throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
    return HostedPrincipal(issuer, subject)
}

internal data class RenameWorkspace(val name: String?)
