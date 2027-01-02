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
internal class HostedWorkspaceApi(private val workspaces: WorkspaceRegistry, private val accounts: Accounts) {
    @GetMapping("/health")
    fun health() = mapOf("status" to "ok")

    @GetMapping("/api/v1/session")
    fun session(@AuthenticationPrincipal user: OidcUser?, csrf: CsrfToken): Map<String, String> {
        val account = user.signedIn()
        val principal = account.hostedPrincipal()
        return buildMap {
            put("issuer", principal.issuer)
            put("subject", principal.subject)
            // The author id that the account's own reviews and report definitions carry, so that a page can tell them
            // from others'. The address lets a page say who is signed in. It is left out when the identity provider
            // did not verify one (TEN-02).
            put("actorId", principal.editingActorId())
            account.verifiedEmail()?.let { put("email", it) }
            // The name that other members see beside the account's changes. The platform keeps no name for an account
            // without a workspace, so such an account reads the one that the identity provider gave (PD-31).
            (accounts.name(principal) ?: account.providerName())?.let { put("name", it) }
            put("csrfToken", csrf.token)
            put("csrfHeader", csrf.headerName)
        }
    }

    @GetMapping("/api/v1/tenants/{tenantId}/workspaces")
    fun list(@PathVariable tenantId: String, principal: HostedPrincipal) =
        mapOf("workspaces" to workspaces.list(tenantId, principal))

    @GetMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}")
    fun find(@PathVariable tenantId: String, @PathVariable workspaceId: String, principal: HostedPrincipal) =
        workspaces.find(tenantId, workspaceId, principal) ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)

    @PatchMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}")
    fun update(
        @PathVariable tenantId: String, @PathVariable workspaceId: String,
        principal: HostedPrincipal, @RequestBody request: WorkspacePatch,
    ): WorkspaceMembership {
        val name = request.name?.let {
            it.trim().takeIf { value -> value.isNotEmpty() && value.length <= 120 && value.none(Char::isISOControl) }
                ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Use a workspace name of 1–120 characters.")
        }
        if (name == null && request.reviewPolicy == null ||
            (request.reviewPolicy == null) != (request.expectedReviewPolicy == null) ||
            listOfNotNull(request.reviewPolicy, request.expectedReviewPolicy).any { it !in reviewPolicies })
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Supply the new and expected review policies when changing policy.")
        return try {
            workspaces.update(tenantId, workspaceId, principal, name, request.reviewPolicy, request.expectedReviewPolicy)
        } catch (_: WorkspaceNotFound) {
            throw ResponseStatusException(HttpStatus.NOT_FOUND)
        } catch (_: WorkspacePolicyChanged) {
            throw ResponseStatusException(HttpStatus.CONFLICT, "The workspace review policy changed. Reload its settings.")
        } catch (_: WorkspaceForbidden) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN)
        }
    }
}

/**
 * Returns the account of a request to a route that needs one. Throws 401 if the request has none.
 *
 * The security filters let no request without an account reach such a route. A request can still lose its account
 * on the way, because signing out clears the account of every request of the session, also of one that is under
 * way (TEN-02).
 */
internal fun OidcUser?.signedIn(): OidcUser = this ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)

internal fun OidcUser.hostedPrincipal(): HostedPrincipal {
    val issuer = idToken.issuer?.toString()
    val subject = this.subject
    if (issuer.isNullOrBlank() || subject.isNullOrBlank()) throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
    return HostedPrincipal(issuer, subject)
}

private val reviewPolicies = setOf("four-eyes", "self-publish", "optional")
internal data class WorkspacePatch(val name: String? = null, val reviewPolicy: String? = null, val expectedReviewPolicy: String? = null)
