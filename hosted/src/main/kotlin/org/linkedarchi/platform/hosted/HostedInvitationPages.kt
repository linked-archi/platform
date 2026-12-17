package org.linkedarchi.platform.hosted

import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.time.Duration
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.security.web.authentication.SimpleUrlAuthenticationSuccessHandler
import org.springframework.security.web.csrf.CsrfToken
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.util.HtmlUtils

/** The session keeps the SHA-256 of the invitation link's token while its invitee signs in. */
internal const val INVITATION_SESSION_ATTRIBUTE = "org.linkedarchi.platform.hosted.invitation"

/** The address the identity provider verified for the account, if it reported one. */
internal fun OidcUser.verifiedEmail(): String? = if (emailVerified == true) emailAddress(email) else null

/**
 * The pages an invitation link leads to (TEN-04). The server renders them without script, so that the invitee
 * needs a browser and the identity provider's sign-in, nothing else.
 */
@RestController
internal class HostedInvitationPages(
    private val members: WorkspaceMembers,
    @param:Value("\${linked-archi.workspace-delivery.archive:}") deliveryArchive: String,
) {
    private val workspacePage = deliveryArchive.isNotBlank()
    private val stylesheet = checkNotNull(javaClass.getResourceAsStream("/invitations/invitation.css")).use { it.readAllBytes() }

    /** The link the administrator sends. A signed-out invitee goes to sign in first and comes back to the invitation. */
    @GetMapping("/invitations/{token}")
    fun open(@PathVariable token: String, request: HttpServletRequest, @AuthenticationPrincipal user: OidcUser?): ResponseEntity<String> {
        val hash = token.takeIf(tokenPattern::matches)?.let(::invitationTokenHash)
        if (hash == null || !members.invitationPending(hash)) return invalid(request)
        request.getSession(true).setAttribute(INVITATION_SESSION_ATTRIBUTE, hash)
        val next = if (user == null) "/oauth2/authorization/platform" else CURRENT
        return ResponseEntity.status(HttpStatus.SEE_OTHER).headers(pageHeaders()).location(URI(request.contextPath + next)).build()
    }

    @GetMapping(CURRENT)
    fun current(request: HttpServletRequest, @AuthenticationPrincipal user: OidcUser, csrf: CsrfToken): ResponseEntity<String> {
        val hash = request.getSession(false)?.getAttribute(INVITATION_SESSION_ATTRIBUTE) as? String ?: return invalid(request)
        val state = members.viewInvitation(hash, user.hostedPrincipal(), user.verifiedEmail())
        if (state !is InvitationState.Open) request.getSession(false)?.removeAttribute(INVITATION_SESSION_ATTRIBUTE)
        return render(state, request, csrf)
    }

    @PostMapping(CURRENT)
    fun accept(request: HttpServletRequest, @AuthenticationPrincipal user: OidcUser): ResponseEntity<String> {
        val session = request.getSession(false)
        val hash = session?.getAttribute(INVITATION_SESSION_ATTRIBUTE) as? String ?: return invalid(request)
        val state = members.acceptInvitation(hash, user.hostedPrincipal(), user.verifiedEmail())
        session.removeAttribute(INVITATION_SESSION_ATTRIBUTE)
        if (state is InvitationState.Accepted && state.modelId != null && workspacePage)
            return ResponseEntity.status(HttpStatus.SEE_OTHER).headers(pageHeaders())
                .location(URI(workspaceLink(request, state.tenantId, state.modelId))).build()
        return render(state, request, null)
    }

    @GetMapping("/invitations/invitation.css")
    fun stylesheet(): ResponseEntity<ByteArray> = ResponseEntity.ok().cacheControl(CacheControl.maxAge(Duration.ofHours(1)))
        .contentType(MediaType.valueOf("text/css")).body(stylesheet)

    private fun render(state: InvitationState, request: HttpServletRequest, csrf: CsrfToken?): ResponseEntity<String> = when (state) {
        InvitationState.Invalid -> invalid(request)
        // The session keeps the account and the claims of this sign-in, and the platform has no sign-out page, so
        // the way forward is a new sign-in in a window without the session.
        InvitationState.Unverified -> page(request, HttpStatus.FORBIDDEN, "Verify your e-mail address",
            "<p>Your identity provider has not verified an e-mail address for this account. Verify the address there, " +
                "then open the invitation link in a new private window and sign in again. This window keeps the " +
                "sign-in it has.</p>")
        InvitationState.OtherAddress -> page(request, HttpStatus.FORBIDDEN, "This invitation is for another address",
            "<p>The account you signed in with has a different e-mail address from the one invited. Open the " +
                "invitation link in a new private window and sign in there with the invited address. This window " +
                "stays signed in with the current account.</p>")
        is InvitationState.AlreadyMember -> page(request, HttpStatus.OK, "You are already a member",
            "<p>You are already a member of the workspace <strong>${e(state.workspaceName)}</strong>. " +
                "The invitation stays unused.</p>" + opening(request, state.tenantId, state.modelId))
        is InvitationState.Open -> page(request, HttpStatus.OK, "Join ${state.workspaceName}", buildString {
            append("<p>You are invited to the workspace <strong>${e(state.workspaceName)}</strong> with the ")
            append("<strong>${e(state.role)}</strong> role.</p>")
            append("<p>You are signed in as ${e(state.email)}.</p>")
            append("<form method=\"post\" action=\"${e(request.contextPath + CURRENT)}\">")
            val token = checkNotNull(csrf)
            append("<input type=\"hidden\" name=\"${e(token.parameterName)}\" value=\"${e(token.token)}\">")
            append("<button type=\"submit\">Accept the invitation</button></form>")
        })
        is InvitationState.Accepted -> page(request, HttpStatus.OK, "You joined ${state.workspaceName}",
            "<p>You are now a member of the workspace <strong>${e(state.workspaceName)}</strong> with the " +
                "<strong>${e(state.role)}</strong> role.</p>" + opening(request, state.tenantId, state.modelId))
    }

    private fun opening(request: HttpServletRequest, tenantId: String, modelId: String?): String = when {
        modelId == null -> "<p>No model of this workspace is open to you yet. Ask its administrator for access.</p>"
        workspacePage -> "<p><a href=\"${e(workspaceLink(request, tenantId, modelId))}\">Open Workspace</a></p>"
        else -> ""
    }

    private fun invalid(request: HttpServletRequest) = page(request, HttpStatus.NOT_FOUND, "This invitation cannot be used",
        "<p>The invitation link has expired, was revoked or was used already. Ask the workspace administrator for a new one.</p>")

    private fun page(request: HttpServletRequest, status: HttpStatus, title: String, body: String): ResponseEntity<String> =
        ResponseEntity.status(status).headers(pageHeaders()).contentType(html).body(buildString {
            append("<!doctype html>\n<html lang=\"en\">\n<head>\n<meta charset=\"utf-8\">\n")
            append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n<link rel=\"icon\" href=\"data:,\">\n")
            append("<link rel=\"stylesheet\" href=\"${e(request.contextPath)}/invitations/invitation.css\">\n")
            append("<title>${e(title)} · Linked.Archi</title>\n</head>\n<body>\n<main>\n<h1>${e(title)}</h1>\n")
            append(body)
            append("\n</main>\n</body>\n</html>\n")
        })

    private companion object {
        const val CURRENT = "/invitations/current"
        val tokenPattern = Regex("[A-Za-z0-9_-]{43}")
        val html: MediaType = MediaType.parseMediaType("text/html; charset=UTF-8")

        val pageCsp = listOf(
            "default-src 'none'", "style-src 'self'", "img-src data:", "form-action 'self'", "base-uri 'none'",
            "frame-ancestors 'none'",
        ).joinToString("; ")

        /** The token stays out of caches and out of the Referer of the requests that follow the link. */
        fun pageHeaders() = HttpHeaders().apply {
            setCacheControl(CacheControl.noStore())
            set("Referrer-Policy", "no-referrer")
            set("Content-Security-Policy", pageCsp)
        }

        fun e(text: String): String = HtmlUtils.htmlEscape(text, "UTF-8")

        fun workspaceLink(request: HttpServletRequest, tenantId: String, modelId: String) =
            "${request.contextPath}/workspace/?tenant=${URLEncoder.encode(tenantId, UTF_8)}&model=${URLEncoder.encode(modelId, UTF_8)}"
    }
}

/**
 * Keeps a member's verified address and sign-in time, then lands on the invitation the session holds, or on the
 * configured page.
 */
internal class HostedSignInHandler(afterSignIn: String, private val members: WorkspaceMembers) :
    SimpleUrlAuthenticationSuccessHandler(afterSignIn) {
    init {
        setAlwaysUseDefaultTargetUrl(true)
    }

    override fun onAuthenticationSuccess(request: HttpServletRequest, response: HttpServletResponse, authentication: Authentication) {
        (authentication.principal as? OidcUser)?.let { members.signedIn(it.hostedPrincipal(), it.verifiedEmail()) }
        super.onAuthenticationSuccess(request, response, authentication)
    }

    override fun determineTargetUrl(request: HttpServletRequest, response: HttpServletResponse, authentication: Authentication?): String =
        if (request.getSession(false)?.getAttribute(INVITATION_SESSION_ATTRIBUTE) != null) "/invitations/current"
        else super.determineTargetUrl(request, response, authentication)
}
