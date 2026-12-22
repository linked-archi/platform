package org.linkedarchi.platform.hosted

import jakarta.servlet.DispatcherType
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.net.URI
import org.linkedarchi.platform.Json
import org.springframework.beans.factory.annotation.Value
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.Authentication
import org.springframework.security.core.AuthenticationException
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken
import org.springframework.security.oauth2.client.oidc.web.logout.OidcClientInitiatedLogoutSuccessHandler
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.authentication.HttpStatusEntryPoint
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/** The address that starts sign-in with the identity provider. */
internal const val SIGN_IN_PATH = "/oauth2/authorization/platform"

/** The platform's own page for a person who has signed out. */
internal const val SIGNED_OUT_PATH = "/signed-out"

/** The setting for the page a browser lands on after sign-in, with its default. */
internal const val AFTER_SIGN_IN_SETTING = "\${linked-archi.web.after-sign-in:/api/v1/session}"

/** The setting for the page a browser lands on after sign-out, with its default, the platform's signed-out page. */
internal const val AFTER_SIGN_OUT_SETTING = "\${linked-archi.web.after-sign-out:$SIGNED_OUT_PATH}"

/** A landing page is a fixed path on the platform's own origin, so that a setting cannot send a browser elsewhere. */
internal val landingPath = Regex("/(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*/)*(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*)?")

/**
 * Answers `POST /logout` once the security filters have ended the session (TEN-02).
 *
 * The answer is `{"next": "<address>"}`: the address the page sends the browser to. A redirect would not do,
 * because a page signs out with `fetch`, and `fetch` cannot follow a redirect to the identity provider's origin.
 *
 * - If the identity provider's session is to end too, `next` is the provider's end-session address. The provider
 *   ends its session and sends the browser back to the landing page.
 * - Otherwise `next` is the landing page itself.
 *
 * The landing page is `linked-archi.web.after-sign-out`. The provider's session ends too when
 * `linked-archi.web.provider-sign-out` is on and the provider's discovery document names an
 * `end_session_endpoint`.
 */
@Component
internal class HostedSignOut(
    clients: ClientRegistrationRepository,
    /** The page a browser lands on after sign-out: a fixed path on the platform's origin. */
    @param:Value(AFTER_SIGN_OUT_SETTING) val afterSignOut: String,
    @Value("\${linked-archi.web.provider-sign-out:true}") providerSignOut: Boolean,
) : LogoutSuccessHandler {
    init {
        require(afterSignOut.matches(landingPath)) { "The sign-out landing page must be a fixed path on the hosted origin." }
    }

    private val registration = checkNotNull(clients.findByRegistrationId(REGISTRATION)) { "The OIDC client is not configured." }

    /** Whether signing out also ends the identity provider's session. */
    val endsProviderSession: Boolean =
        providerSignOut && registration.providerDetails.configurationMetadata["end_session_endpoint"] != null

    private val provider = ProviderAddress(clients).apply {
        // The provider sends the browser back to the landing page. The address has the same base as the registered
        // callback, because that is the address the installation is known by at the provider.
        val callback = registration.redirectUri.orEmpty()
        val base = if (CALLBACK_PATH in callback) callback.substringBeforeLast(CALLBACK_PATH) else "{baseUrl}"
        setPostLogoutRedirectUri(base + afterSignOut)
        setDefaultTargetUrl(afterSignOut)
    }

    override fun onLogoutSuccess(request: HttpServletRequest, response: HttpServletResponse, authentication: Authentication?) {
        // The provider's session is named by the ID token of the sign-in. A request without that sign-in, which
        // only ended a session nobody had signed in to, goes straight to the landing page.
        val next = (authentication as? OAuth2AuthenticationToken)
            ?.takeIf { endsProviderSession && it.principal is OidcUser }
            ?.let { provider.address(request, response, it) }
            ?: (request.contextPath + afterSignOut)
        response.status = HttpStatus.OK.value()
        response.setHeader("Cache-Control", "no-store")
        response.contentType = MediaType.APPLICATION_JSON_VALUE
        response.outputStream.write(Json.encode(linkedMapOf("next" to next)).toByteArray(Charsets.UTF_8))
    }

    /**
     * Spring Security's handler for sign-out at the provider, used only for the address it builds: the provider's
     * end-session endpoint with the ID token as `id_token_hint` and the return address as
     * `post_logout_redirect_uri`. The handler itself would answer with a redirect.
     */
    private class ProviderAddress(clients: ClientRegistrationRepository) : OidcClientInitiatedLogoutSuccessHandler(clients) {
        fun address(request: HttpServletRequest, response: HttpServletResponse, authentication: Authentication): String =
            determineTargetUrl(request, response, authentication)
    }

    private companion object {
        const val REGISTRATION = "platform"
        const val CALLBACK_PATH = "/login/oauth2/code/"
    }
}

/**
 * The page a browser lands on after sign-out, unless `linked-archi.web.after-sign-out` names another. It is open
 * without a session and has no script, as the invitation pages have none.
 */
@RestController
internal class HostedSignedOutPage(
    private val signOut: HostedSignOut,
    @param:Value(AFTER_SIGN_IN_SETTING) private val afterSignIn: String,
) {
    @GetMapping(SIGNED_OUT_PATH)
    fun signedOut(request: HttpServletRequest, @AuthenticationPrincipal user: OidcUser?): ResponseEntity<String> {
        // A person who is signed in would read a statement that is not true of them, so they go to the landing page.
        if (user != null) return ResponseEntity.status(HttpStatus.SEE_OTHER).headers(HostedPlainPage.headers())
            .location(URI(request.contextPath + afterSignIn)).build()
        val provider = if (signOut.endsProviderSession) "" else
            "<p>Your identity provider may still have you signed in. If it does, signing in here again does not ask " +
                "for your password. On a shared computer, sign out of the identity provider too.</p>"
        return HostedPlainPage.render(request, HttpStatus.OK, "You are signed out",
            "$provider<p><a href=\"${HostedPlainPage.e(request.contextPath + SIGN_IN_PATH)}\">Sign in</a></p>")
    }
}

/**
 * Answers a request that needs a session and has none.
 *
 * A browser that asks for a page is sent to sign-in. Every other request is answered with HTTP 401 and no body,
 * and so is every request under `/api/`, so that a page's `fetch` and a program get a status they can act on.
 * A request asks for a page when it is a `GET` whose `Accept` header names `text/html`, as a browser's navigation
 * does and a `fetch` or a command-line client does not.
 *
 * The error page of a request that failed comes here too when nobody is signed in, and it gets the 401. A failed
 * sign-in ends on `/login?error`, which has no page, so a redirect from its error page would start sign-in again
 * and could repeat without end.
 */
internal class HostedSignedOutEntryPoint : AuthenticationEntryPoint {
    private val unauthorized = HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)

    override fun commence(request: HttpServletRequest, response: HttpServletResponse, failure: AuthenticationException) {
        if (!asksForPage(request)) return unauthorized.commence(request, response, failure)
        // The address is a path, which the browser resolves against the page's own address. Behind a proxy that
        // ends TLS the service does not know the public scheme, so a whole address could name `http`.
        response.status = HttpStatus.FOUND.value()
        response.setHeader(HttpHeaders.LOCATION, request.contextPath + SIGN_IN_PATH)
    }

    private fun asksForPage(request: HttpServletRequest): Boolean {
        if (request.dispatcherType != DispatcherType.REQUEST) return false
        if (request.method != "GET" || request.servletPath.startsWith("/api/")) return false
        val accepted = try {
            MediaType.parseMediaTypes(request.getHeaders("Accept").toList())
        } catch (_: InvalidMediaTypeException) {
            return false
        }
        return accepted.any { it.type == "text" && it.subtype == "html" }
    }
}
