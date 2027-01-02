package org.linkedarchi.platform.hosted

import com.nimbusds.jose.JOSEObjectType
import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.Date
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import tools.jackson.databind.json.JsonMapper

/**
 * Loopback OIDC server for exercising the hosted application's actual browser login.
 *
 * [sessions] says whether the issuer remembers a browser that has signed in, and whether it offers an address
 * that ends that session, because identity providers differ in both.
 */
internal class SyntheticOidcIssuer(private val sessions: Sessions = Sessions.NONE) : AutoCloseable {
    enum class Sessions {
        /** The issuer remembers no browser. Every authorization takes the account selected for it. */
        NONE,

        /** The issuer keeps a session for a browser and has no address that ends it. */
        KEPT,

        /** The issuer keeps a session for a browser and ends it at its `end_session_endpoint`. */
        ENDED_ON_REQUEST,
    }

    val clientId = "linked-archi-test"
    val clientSecret = "synthetic-client-secret"

    private val key = RSAKeyGenerator(2048).keyID(UUID.randomUUID().toString()).generate()
    private val json = JsonMapper.builder().build()
    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8)
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    val issuerUri = "http://127.0.0.1:${server.address.port}"

    private data class Login(val subject: String, val issuer: String, val audience: String)

    private data class Authorization(
        val login: Login, val redirect: String, val nonce: String, val scope: String,
        val challenge: String?, val expires: Instant, val session: String?,
    )

    private val allowedRedirect = AtomicReference<String>()
    private val allowedOrigin = AtomicReference<String>()

    /**
     * The paths on the application's origin that the issuer sends a browser back to after sign-out. They stand for
     * the return addresses that a client registers with a provider.
     */
    @Volatile
    var signOutReturnPaths: Set<String> = setOf("/signed-out")

    /**
     * The name that the issuer gives for an account's subject when the client asks for the `profile` scope, or `null` for
     * an account without a name.
     */
    @Volatile
    var nameOf: (String) -> String? = { subject -> "Example " + subject.split('-').joinToString(" ") { it.replaceFirstChar(Char::uppercase) } }

    /** The browsers that are signed in at the issuer: the session's identifier, which the cookie carries, to its account. */
    private val browserSessions = ConcurrentHashMap<String, Login>()
    private val nextLogin = AtomicReference<Login>()
    private val browserControlSecret = AtomicReference<String>()
    private val codes = ConcurrentHashMap<String, Authorization>()

    init {
        server.executor = executor
        server.createContext("/", ::handle)
        server.start()
    }

    fun allowRedirect(port: Int) {
        require(port in 1..65535)
        allowedRedirect.set("http://127.0.0.1:$port/login/oauth2/code/platform")
        allowedOrigin.set("http://127.0.0.1:$port")
    }

    fun selectUser(subject: String, issuer: String = issuerUri, audience: String = clientId) {
        require(subject in testSubjects)
        nextLogin.set(Login(subject, issuer, audience))
    }

    fun enableBrowserControl(): BrowserControl {
        val secret = HexFormat.of().formatHex(ByteArray(32).also { SecureRandom().nextBytes(it) })
        check(browserControlSecret.compareAndSet(null, secret))
        return BrowserControl("$issuerUri/test-select-user", secret)
    }

    data class BrowserControl(val url: String, val secret: String)

    private fun handle(exchange: HttpExchange) = exchange.use {
        try {
            when (exchange.requestMethod to exchange.requestURI.rawPath) {
                "GET" to "/.well-known/openid-configuration" -> discovery(exchange)
                "GET" to "/jwks" -> send(exchange, 200, JWKSet(key.toPublicJWK()).toJSONObject())
                "GET" to "/authorize" -> authorize(exchange)
                "POST" to "/token" -> token(exchange)
                "GET" to "/end-session" -> if (sessions == Sessions.ENDED_ON_REQUEST) endSession(exchange) else
                    send(exchange, 404, mapOf("error" to "not_found"))
                "POST" to "/test-select-user" -> selectBrowserUser(exchange)
                else -> send(exchange, 404, mapOf("error" to "not_found"))
            }
        } catch (_: IllegalArgumentException) {
            send(exchange, 400, mapOf("error" to "invalid_request"))
        }
    }

    private fun selectBrowserUser(exchange: HttpExchange) {
        val secret = browserControlSecret.get()
        val authorization = exchange.requestHeaders.getFirst("Authorization").orEmpty()
        if (secret == null || !MessageDigest.isEqual("Bearer $secret".toByteArray(UTF_8), authorization.toByteArray(UTF_8))) {
            send(exchange, 404, mapOf("error" to "not_found"))
            return
        }
        val subject = exchange.requestBody.readNBytes(32).toString(UTF_8)
        require(subject in testSubjects)
        if (!nextLogin.compareAndSet(null, Login(subject, issuerUri, clientId))) {
            send(exchange, 409, mapOf("error" to "login_pending"))
            return
        }
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.sendResponseHeaders(204, -1)
    }

    private fun discovery(exchange: HttpExchange) = send(exchange, 200, mapOf(
        "issuer" to issuerUri,
        "authorization_endpoint" to "$issuerUri/authorize",
        "token_endpoint" to "$issuerUri/token",
        "jwks_uri" to "$issuerUri/jwks",
        "response_types_supported" to listOf("code"),
        "subject_types_supported" to listOf("public"),
        "id_token_signing_alg_values_supported" to listOf("RS256"),
        "token_endpoint_auth_methods_supported" to listOf("client_secret_basic", "client_secret_post"),
        "code_challenge_methods_supported" to listOf("S256"),
        "scopes_supported" to listOf("openid", "profile", "email"),
    ) + if (sessions == Sessions.ENDED_ON_REQUEST) mapOf("end_session_endpoint" to "$issuerUri/end-session") else emptyMap())

    private fun authorize(exchange: HttpExchange) {
        val query = parameters(exchange.requestURI.rawQuery.orEmpty())
        val redirect = requireNotNull(allowedRedirect.get())
        require(query["redirect_uri"] == redirect && query["client_id"] == clientId && query["response_type"] == "code")
        val scope = required(query, "scope")
        require("openid" in scope.split(' '))
        val nonce = required(query, "nonce")
        val state = required(query, "state")
        val challenge = query["code_challenge"]
        if (challenge != null) require(query["code_challenge_method"] == "S256" && pkceChallenge.matches(challenge))
        else require(query["code_challenge_method"] == null)
        // A browser that is signed in at the issuer passes straight through as that account, as it does at a provider.
        val signedIn = if (sessions == Sessions.NONE) null else cookie(exchange)?.takeIf(browserSessions::containsKey)
        val login = signedIn?.let(browserSessions::get) ?: nextLogin.getAndSet(null)
        if (login == null) {
            // A provider shows its sign-in form here. The issuer has none, so it says that somebody has to sign in.
            send(exchange, 401, mapOf("error" to "login_required"))
            return
        }
        val session = signedIn ?: if (sessions == Sessions.NONE) null else UUID.randomUUID().toString().also {
            browserSessions[it] = login
            exchange.responseHeaders.add("Set-Cookie", "$SESSION_COOKIE=$it; Path=/; HttpOnly")
        }
        val now = Instant.now()
        codes.entries.removeIf { it.value.expires.isBefore(now) }
        val code = UUID.randomUUID().toString()
        codes[code] = Authorization(login, redirect, nonce, scope, challenge, now.plusSeconds(60), session)
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.responseHeaders.set("Location", "$redirect?code=$code&state=${URLEncoder.encode(state, UTF_8)}")
        exchange.sendResponseHeaders(302, -1)
    }

    /**
     * Ends the session that the ID token in `id_token_hint` names and sends the browser to
     * `post_logout_redirect_uri` (OpenID Connect RP-Initiated Logout 1.0). The hint has to be an ID token of this
     * issuer for this client, and the return address has to be one of [signOutReturnPaths]. An expired ID token is
     * accepted, as providers accept it: a session often outlives the token that started it.
     */
    private fun endSession(exchange: HttpExchange) {
        val query = parameters(exchange.requestURI.rawQuery.orEmpty())
        val hint = try {
            SignedJWT.parse(required(query, "id_token_hint"))
        } catch (_: java.text.ParseException) {
            throw IllegalArgumentException("The hint is not a signed token.")
        }
        require(hint.verify(RSASSAVerifier(key.toRSAPublicKey())))
        val claims = hint.jwtClaimsSet
        require(claims.issuer == issuerUri && clientId in claims.audience)
        val origin = requireNotNull(allowedOrigin.get())
        val back = required(query, "post_logout_redirect_uri")
        require(back in signOutReturnPaths.map { origin + it })
        browserSessions.remove(requireNotNull(claims.getStringClaim("sid")))
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.responseHeaders.add("Set-Cookie", "$SESSION_COOKIE=; Path=/; Max-Age=0; HttpOnly")
        exchange.responseHeaders.set("Location", back)
        exchange.sendResponseHeaders(302, -1)
    }

    /** The value of the issuer's session cookie in a request, or `null` if the request has none. */
    private fun cookie(exchange: HttpExchange): String? = exchange.requestHeaders["Cookie"].orEmpty()
        .flatMap { it.split(';') }.map(String::trim)
        .firstOrNull { it.startsWith("$SESSION_COOKIE=") }?.substringAfter('=')

    private fun token(exchange: HttpExchange) {
        require(exchange.requestHeaders.getFirst("Content-Type")?.substringBefore(';') == "application/x-www-form-urlencoded")
        val body = exchange.requestBody.readNBytes(16_385)
        require(body.size <= 16_384)
        val form = parameters(body.toString(UTF_8))
        val authentication = exchange.requestHeaders.getFirst("Authorization")
        val authenticated = if (authentication == null) {
            form["client_id"] == clientId && form["client_secret"] == clientSecret
        } else {
            val encoded = Base64.getEncoder().encodeToString("$clientId:$clientSecret".toByteArray(UTF_8))
            authentication == "Basic $encoded"
        }
        if (!authenticated) {
            send(exchange, 401, mapOf("error" to "invalid_client"))
            return
        }
        require(form["grant_type"] == "authorization_code")
        val authorization = codes.remove(required(form, "code"))
        if (authorization == null || !Instant.now().isBefore(authorization.expires) ||
            form["redirect_uri"] != authorization.redirect || !validProof(form["code_verifier"], authorization.challenge)) {
            send(exchange, 400, mapOf("error" to "invalid_grant"))
            return
        }
        send(exchange, 200, mapOf(
            "access_token" to UUID.randomUUID().toString(),
            "token_type" to "Bearer",
            "expires_in" to 300,
            "scope" to authorization.scope,
            "id_token" to idToken(authorization),
        ))
    }

    private fun idToken(authorization: Authorization): String {
        val login = authorization.login
        val now = Instant.now()
        val jwt = SignedJWT(
            JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).keyID(key.keyID).build(),
            JWTClaimsSet.Builder().issuer(login.issuer).subject(login.subject).audience(login.audience)
                .issueTime(Date.from(now)).expirationTime(Date.from(now.plusSeconds(300)))
                .claim("nonce", authorization.nonce)
                .apply {
                    // The session that the sign-in started or continued, which the end-session address ends.
                    if (authorization.session != null) claim("sid", authorization.session)
                    // As a provider does with the email scope: each account's address, verified except one's.
                    if ("email" in authorization.scope.split(' '))
                        claim("email", "${login.subject}@example.test").claim("email_verified", login.subject != "unverified")
                    if ("profile" in authorization.scope.split(' ')) claim("name", nameOf(login.subject))
                }
                .build(),
        )
        jwt.sign(RSASSASigner(key))
        return jwt.serialize()
    }

    private fun send(exchange: HttpExchange, status: Int, response: Map<String, Any>) {
        val content = json.writeValueAsBytes(response)
        exchange.responseHeaders.set("Cache-Control", "no-store")
        exchange.responseHeaders.set("Content-Type", "application/json")
        exchange.sendResponseHeaders(status, content.size.toLong())
        exchange.responseBody.use { it.write(content) }
    }

    override fun close() {
        server.stop(0)
        executor.close()
    }

    private companion object {
        const val SESSION_COOKIE = "synthetic-issuer-session"
        val testSubjects = setOf("viewer", "analyst", "editor", "git-editor", "scoped-editor", "curator", "scoped-curator", "admin",
            "deputy", "colleague", "outsider", "invitee", "unverified")
        val pkceChallenge = Regex("[A-Za-z0-9_-]{43}")
        val pkceVerifier = Regex("[A-Za-z0-9._~-]{43,128}")

        fun validProof(verifier: String?, challenge: String?): Boolean {
            if (challenge == null) return true
            if (verifier == null || !pkceVerifier.matches(verifier)) return false
            val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(UTF_8))
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest) == challenge
        }

        fun required(parameters: Map<String, String>, key: String): String =
            requireNotNull(parameters[key]?.takeIf(String::isNotEmpty))

        fun parameters(raw: String): Map<String, String> = buildMap {
            if (raw.isEmpty()) return@buildMap
            for (entry in raw.split('&')) {
                val (key, value) = entry.split('=', limit = 2).also { require(it.size == 2) }
                require(put(URLDecoder.decode(key, UTF_8), URLDecoder.decode(value, UTF_8)) == null)
            }
        }
    }
}
