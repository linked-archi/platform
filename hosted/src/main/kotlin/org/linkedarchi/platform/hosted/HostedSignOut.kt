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

/**
 * The address of Spring Security's sign-in page. A sign-in that did not succeed ends there, with the `error`
 * parameter ([HostedSignInFailedPage]). Without the parameter, the address starts sign-in ([HostedLoginPage]).
 */
internal const val LOGIN_PAGE_PATH = "/login"

/** The platform's own page for a person who has signed out. */
internal const val SIGNED_OUT_PATH = "/signed-out"

/** The setting for the page a browser lands on after sign-in, with its default. */
internal const val AFTER_SIGN_IN_SETTING = "\${linked-archi.web.after-sign-in:/api/v1/session}"

/** The setting for the page a browser lands on after sign-out, with its default, the platform's signed-out page. */
internal const val AFTER_SIGN_OUT_SETTING = "\${linked-archi.web.after-sign-out:$SIGNED_OUT_PATH}"

/** A landing page is a fixed path on the platform's own origin, so that a setting cannot send a browser elsewhere. */
internal val landingPath = Regex("/(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*/)*(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*)?")

/** The session keeps the page that a signed-out browser asked for, until a sign-in succeeds. */
internal const val ASKED_PAGE_SESSION_ATTRIBUTE = "org.linkedarchi.platform.hosted.askedPage"

/** The longest address, in characters, that the session keeps for sign-in to land on. */
internal const val ASKED_PAGE_LENGTH = 2000

/**
 * The characters of a path segment and of a query, as RFC 3986 lists them, for a character class. A space, a
 * backslash and `#` are not among them.
 */
private const val ADDRESS_CHARACTERS = "A-Za-z0-9._~!\$&'()*+,;=:@%-"

/** A path that starts with `/`, then a query or none. */
private val localAddress = Regex("/[$ADDRESS_CHARACTERS/]*(?:\\?[$ADDRESS_CHARACTERS/?]*)?")

/**
 * Returns the address that sign-in lands on for a page asked for at [path] with [query]: the path, then `?` and
 * the query if there is one. [path] is the page's path on the platform, without the context path.
 *
 * Returns `null` for an address that the session must not keep, and sign-in then lands on the landing page:
 * - The path has an empty segment, as `//elsewhere.example/` has. A browser reads an address that starts with
 *   two slashes as the address of another site.
 * - The address holds a character that an address does not hold. A backslash is one, and a browser reads it as a
 *   slash.
 * - The address is longer than [ASKED_PAGE_LENGTH] characters.
 */
internal fun askedPage(path: String, query: String?): String? =
    (if (query == null) path else "$path?$query")
        .takeIf { it.length <= ASKED_PAGE_LENGTH && "//" !in path && it.matches(localAddress) }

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
        if (user != null) return toLandingPage(request, afterSignIn)
        val provider = if (signOut.endsProviderSession) "" else
            "<p>Your identity provider may still have you signed in. If it does, signing in here again does not ask " +
                "for your password. On a shared computer, sign out of the identity provider too.</p>"
        return HostedPlainPage.render(request, HttpStatus.OK, "You are signed out",
            "$provider<p><a href=\"${HostedPlainPage.e(request.contextPath + SIGN_IN_PATH)}\">Sign in</a></p>")
    }
}

/**
 * Answers `/login` without the `error` parameter. Spring Security names `/login` as its sign-in page, so a person
 * may open it by its address or keep it as a bookmark. A browser that is signed out goes to sign-in, and a browser
 * that is signed in goes to the landing page. A page that the browser asked for before stays in the session, so
 * sign-in still lands on it.
 */
@RestController
internal class HostedLoginPage(@param:Value(AFTER_SIGN_IN_SETTING) private val afterSignIn: String) {
    @GetMapping(LOGIN_PAGE_PATH, params = ["!error"])
    fun login(request: HttpServletRequest, @AuthenticationPrincipal user: OidcUser?): ResponseEntity<String> {
        if (user != null) return toLandingPage(request, afterSignIn)
        // The address is a path, as in the answer to a signed-out page, so the browser stays on the scheme and the
        // host that it used.
        return ResponseEntity.status(HttpStatus.FOUND).headers(HostedPlainPage.headers())
            .location(URI(request.contextPath + SIGN_IN_PATH)).build()
    }
}

/**
 * The page of a sign-in that did not succeed: the person cancelled it, it took longer than the session lasts, or
 * the identity provider's answer was refused. The page is open without a session and has no script, as the
 * signed-out page has none.
 */
@RestController
internal class HostedSignInFailedPage(@param:Value(AFTER_SIGN_IN_SETTING) private val afterSignIn: String) {
    @GetMapping(LOGIN_PAGE_PATH, params = ["error"])
    fun signInFailed(request: HttpServletRequest, @AuthenticationPrincipal user: OidcUser?): ResponseEntity<String> {
        // A browser that is signed in comes here when it sends an answer of the identity provider a second time,
        // as the Back button does. The first answer signed the person in, so the page's statement would not be true.
        if (user != null) return toLandingPage(request, afterSignIn)
        return HostedPlainPage.render(request, HttpStatus.OK, "Sign-in did not succeed",
            "<p>You are not signed in. The sign-in was cancelled, took too long, or was refused.</p>" +
                "<p><a href=\"${HostedPlainPage.e(request.contextPath + SIGN_IN_PATH)}\">Try again</a></p>")
    }
}

/** Sends a browser that is signed in to the landing page, from a page that is for a person who is not. */
private fun toLandingPage(request: HttpServletRequest, afterSignIn: String): ResponseEntity<String> =
    ResponseEntity.status(HttpStatus.SEE_OTHER).headers(HostedPlainPage.headers())
        .location(URI(request.contextPath + afterSignIn)).build()

/**
 * Answers a request that needs a session and has none.
 *
 * A browser that asks for a page is sent to sign-in, and the session keeps the page's address, so that sign-in
 * lands on that page ([HostedSignInHandler]). Every other request is answered with HTTP 401 and no body, and so
 * is every request under `/api/`, so that a page's `fetch` and a program get a status they can act on. A request
 * asks for a page when it is a `GET` whose `Accept` header names `text/html`, as a browser's navigation does and
 * a `fetch` or a command-line client does not.
 *
 * The error page of a request that failed comes here too when nobody is signed in, and it gets the 401. The
 * browser then shows that the request failed. A redirect would hide the failure, and it could repeat without end
 * when the request that failed is a step of sign-in itself.
 */
internal class HostedSignedOutEntryPoint : AuthenticationEntryPoint {
    private val unauthorized = HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)

    override fun commence(request: HttpServletRequest, response: HttpServletResponse, failure: AuthenticationException) {
        if (!asksForPage(request)) return unauthorized.commence(request, response, failure)
        // The session keeps the path and the query only. Spring Security's own record of the request holds a whole
        // address, with the scheme and the host as the service sees them behind a proxy, and it also records a
        // request for a script or an image.
        val page = askedPage(request.requestURI.removePrefix(request.contextPath), request.queryString)
        // A page that cannot be kept still replaces the page that was asked for before it, so the session keeps none.
        if (page == null) request.getSession(false)?.removeAttribute(ASKED_PAGE_SESSION_ATTRIBUTE)
        else request.getSession(true).setAttribute(ASKED_PAGE_SESSION_ATTRIBUTE, page)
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
