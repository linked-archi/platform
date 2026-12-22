package org.linkedarchi.platform.hosted

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.web.filter.OncePerRequestFilter
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

internal object HostedTestRuntime {
    fun postgres(): PostgreSQLContainer {
        val image = DockerImageName.parse(
            "postgres:18.7-bookworm@sha256:e742a2668255221388004f3a42b6150a2103f5054ab3a4a93ae9e4f01e551c35",
        ).asCompatibleSubstituteFor("postgres")
        return PostgreSQLContainer(image)
    }

    /**
     * Starts the service on [postgres] with [issuer] as its identity provider. Each of [sources] becomes a bean of
     * the service as well, for a test that needs a part of its own in it, such as [HeldRequests].
     */
    fun start(postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer, vararg properties: String,
              sources: Array<Class<*>> = emptyArray()): ConfigurableApplicationContext {
        val defaults = listOf(
            "--server.port=0",
            "--server.servlet.session.cookie.secure=false",
            "--spring.datasource.url=${postgres.jdbcUrl}",
            "--spring.datasource.username=${postgres.username}",
            "--spring.datasource.password=${postgres.password}",
            "--spring.security.oauth2.client.provider.platform.issuer-uri=${issuer.issuerUri}",
            "--spring.security.oauth2.client.registration.platform.client-id=${issuer.clientId}",
            "--spring.security.oauth2.client.registration.platform.client-secret=${issuer.clientSecret}",
            "--spring.security.oauth2.client.registration.platform.redirect-uri={baseUrl}/login/oauth2/code/{registrationId}",
        )
        // A property that a test gives replaces the default of the same name. Spring would otherwise join the two values.
        val given = properties.map { it.substringBefore('=') }.toSet()
        return SpringApplicationBuilder(HostedPlatformApp::class.java, *sources)
            .run(*(defaults.filterNot { it.substringBefore('=') in given } + properties).toTypedArray())
            .also { issuer.allowRedirect(port(it)) }
    }

    private fun port(app: ConfigurableApplicationContext): Int = app.environment.getRequiredProperty("local.server.port").toInt()

    fun origin(app: ConfigurableApplicationContext): URI = URI("http://127.0.0.1:${port(app)}")

    fun browser(app: ConfigurableApplicationContext): HostedTestBrowser = HostedTestBrowser(origin(app))

    fun db(postgres: PostgreSQLContainer): Connection =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password)

    fun mutate(db: Connection, sql: String, vararg values: String) {
        db.prepareStatement(sql).use { statement ->
            values.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            assertEquals(1, statement.executeUpdate())
        }
    }
}

/**
 * Holds every request that carries the header [HEADER] until a test lets it go. The security filters have let the
 * request in by then, and its route has not run yet, because a servlet filter that is a bean without an order runs
 * after the security filters. A test uses this to change something while a request is under way, for example to
 * end the request's session.
 */
internal class HeldRequests : OncePerRequestFilter() {
    private val held = LinkedBlockingQueue<CountDownLatch>()

    /**
     * The exceptions that the routes of held requests threw instead of answering. The status alone does not show
     * such a failure, because the service's error page answers a request without a session with 401.
     */
    val failures = ConcurrentLinkedQueue<Exception>()

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        if (request.getHeader(HEADER) == null) return chain.doFilter(request, response)
        val released = CountDownLatch(1)
        held.put(released)
        check(released.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "The test did not let the held request go." }
        try {
            chain.doFilter(request, response)
        } catch (failure: Exception) {
            failures += failure
            throw failure
        }
    }

    /** Waits until a request is held, runs [change], and then lets the request go on to its route. */
    fun whileHeld(change: () -> Unit) {
        val released = checkNotNull(held.poll(WAIT_SECONDS, TimeUnit.SECONDS)) { "No request with the header $HEADER arrived." }
        try {
            change()
        } finally {
            released.countDown()
        }
    }

    companion object {
        const val HEADER = "X-Held-By-Test"
        const val WAIT_SECONDS = 15L
    }
}

internal class HostedTestBrowser(private val base: URI) : AutoCloseable {
    private val cookies = CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER)
    private val client = HttpClient.newBuilder().cookieHandler(cookies)
        .followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(10)).build()

    fun login(issuer: SyntheticOidcIssuer, subject: String): HostedCsrf {
        assertEquals(SESSION_PATH, signIn(issuer, subject).path)
        val session = expect(200, SESSION_PATH)
        assertEquals(issuer.issuerUri, session.required("issuer").asString())
        assertEquals(subject, session.required("subject").asString())
        assertEquals(HostedPrincipal(issuer.issuerUri, subject).editingActorId(), session.required("actorId").asString())
        assertTrue(cookies.cookieStore.cookies.any { it.name == "JSESSIONID" && it.isHttpOnly }, "Session is carried by an HTTP-only cookie")
        val csrf = HostedCsrf(session.required("csrfHeader").asString(), session.required("csrfToken").asString())
        assertTrue(csrf.header.isNotBlank() && csrf.token.isNotBlank())
        return csrf
    }

    /**
     * Starts sign-in at the platform as [subject], and returns the address that the platform sends the browser to
     * once it is signed in.
     */
    fun signIn(issuer: SyntheticOidcIssuer, subject: String): URI {
        issuer.selectUser(subject)
        val callback = completeLogin(issuer)
        assertEquals(302, callback.statusCode(), callback.body().decodeToString())
        return redirect(callback)
    }

    /**
     * Signs in with an ID token that names [tokenIssuer] and [audience], which the platform refuses. Returns the
     * platform's answer to the identity provider's.
     */
    fun rejectLogin(issuer: SyntheticOidcIssuer, tokenIssuer: String, audience: String): HttpResponse<ByteArray> {
        issuer.selectUser("viewer", issuer = tokenIssuer, audience = audience)
        val callback = completeLogin(issuer)
        assertTrue(callback.statusCode() == 401 ||
            (callback.statusCode() == 302 && redirect(callback).query?.contains("error") == true),
            "Invalid ID token was not refused at login (${callback.statusCode()})")
        expect(401, SESSION_PATH)
        return callback
    }

    /**
     * Starts sign-in without selecting an account at the issuer, as a browser does that comes back to the platform.
     * Returns the subject that is signed in afterwards, or `null` if the issuer asked for an account because it
     * has no session for this browser.
     */
    fun signInAgain(issuer: SyntheticOidcIssuer): String? {
        val authorized = askIssuer(issuer)
        if (authorized.statusCode() == 401) {
            assertEquals("login_required", json.readTree(authorized.body()).required("error").asString())
            return null
        }
        assertEquals(302, authorized.statusCode(), authorized.body().decodeToString())
        val callback = send(redirect(authorized), "GET")
        assertEquals(302, callback.statusCode(), callback.body().decodeToString())
        return expect(200, SESSION_PATH).required("subject").asString()
    }

    /**
     * Signs out as a page does, with `POST /logout` and the session's CSRF token. Returns the address in the
     * platform's answer, which is where the page sends the browser next. [address] is `/logout` on the platform's
     * origin, or a whole address when a test reaches the platform through another host name.
     */
    fun signOut(csrf: HostedCsrf, address: String = "/logout", headers: Map<String, String> = emptyMap()): String {
        val answer = expectResponse(200, address, "POST", csrf = csrf, headers = headers)
        assertEquals("no-store", answer.headers().firstValue("Cache-Control").orElse(""))
        assertEquals("application/json", answer.headers().firstValue("Content-Type").orElse("").substringBefore(';'))
        return json.readTree(answer.body()).required("next").asString()
    }

    /** Opens [address], a path or a whole address, as a browser's navigation does, and does not follow a redirect. */
    fun open(address: String): HttpResponse<ByteArray> = send(base.resolve(address), "GET", headers = mapOf("Accept" to BROWSER_ACCEPT))

    /** The address that a redirect answer sends the browser to. */
    fun target(response: HttpResponse<ByteArray>): URI = redirect(response)

    /** The value of the cookie [name] that the platform's host set, or `null` if there is none. */
    fun cookie(name: String): String? = cookies.cookieStore.get(base).firstOrNull { it.name == name }?.value

    /** Opens [path] signed out, follows the platform to sign in as [subject] and returns where sign-in lands. */
    fun signInThrough(issuer: SyntheticOidcIssuer, subject: String, path: String): URI {
        val opened = send(base.resolve(path), "GET", headers = mapOf("Accept" to "text/html"))
        assertEquals(303, opened.statusCode(), opened.body().decodeToString())
        assertEquals("/oauth2/authorization/platform", redirect(opened).path)
        return signIn(issuer, subject)
    }

    /** Starts sign-in at the platform and returns the issuer's answer to the authorization request. */
    private fun askIssuer(issuer: SyntheticOidcIssuer): HttpResponse<ByteArray> {
        val start = send(base.resolve("/oauth2/authorization/platform"), "GET")
        assertEquals(302, start.statusCode(), start.body().decodeToString())
        val authorization = redirect(start)
        val issuerUrl = URI(issuer.issuerUri)
        assertEquals(issuerUrl.scheme, authorization.scheme)
        assertEquals(issuerUrl.authority, authorization.authority)
        return send(authorization, "GET")
    }

    private fun completeLogin(issuer: SyntheticOidcIssuer): HttpResponse<ByteArray> {
        val authorized = askIssuer(issuer)
        assertEquals(302, authorized.statusCode(), authorized.body().decodeToString())
        val callback = redirect(authorized)
        assertEquals(base.authority, callback.authority)
        assertEquals("/login/oauth2/code/platform", callback.path)
        return send(callback, "GET")
    }

    fun expect(status: Int, path: String, method: String = "GET", body: String? = null, csrf: HostedCsrf? = null): JsonNode {
        val response = expectResponse(status, path, method, body, csrf)
        return if (response.body().isEmpty()) json.nullNode() else json.readTree(response.body())
    }

    fun expectResponse(
        status: Int, path: String, method: String = "GET", body: String? = null, csrf: HostedCsrf? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse<ByteArray> {
        val response = send(base.resolve(path), method, body, csrf, headers)
        assertEquals(status, response.statusCode(), "$method $path: ${response.body().decodeToString().take(400)}")
        return response
    }

    /** The status [path] answers with, where a test accepts more than one. */
    fun status(path: String, method: String = "GET", headers: Map<String, String> = emptyMap()): Int =
        send(base.resolve(path), method, headers = headers).statusCode()

    /** The whole answer to a request, whatever its status: for a test that compares it with another answer. */
    fun response(
        path: String, method: String = "GET", body: String? = null, csrf: HostedCsrf? = null,
        headers: Map<String, String> = emptyMap(),
    ): HttpResponse<ByteArray> = send(base.resolve(path), method, body, csrf, headers)

    private fun send(
        uri: URI, method: String, body: String? = null, csrf: HostedCsrf? = null, headers: Map<String, String> = emptyMap(),
    ): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(15))
            .header("Accept", headers["Accept"] ?: "application/json")
        for ((key, value) in headers) if (key != "Accept") request.header(key, value)
        if (csrf != null) request.header(csrf.header, csrf.token)
        val publisher = if (body == null) HttpRequest.BodyPublishers.noBody() else {
            if ("Content-Type" !in headers) request.header("Content-Type", "application/json")
            HttpRequest.BodyPublishers.ofString(body)
        }
        return client.send(request.method(method, publisher).build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun redirect(response: HttpResponse<ByteArray>): URI =
        response.uri().resolve(response.headers().firstValue("Location").orElseThrow())

    override fun close() = client.close()

    private companion object {
        val json: JsonMapper = JsonMapper.builder().build()
        const val SESSION_PATH = "/api/v1/session"
    }
}

/** The `Accept` header that a browser sends when it opens a page. */
internal const val BROWSER_ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"

internal data class HostedCsrf(val header: String, val token: String)

internal class HostedRdf4jTestEndpoint(val server: String, val repository: String) {
    init {
        require(URI(server).host == "127.0.0.1" && repository.matches(Regex("[A-Za-z0-9_-]+"))) {
            "Pass the disposable RDF4J instance started by qualify-hosted-models.py"
        }
    }

    fun ask(client: HttpClient, query: String): Boolean {
        val endpoint = URI("${server.trimEnd('/')}/repositories/$repository?query=${URLEncoder.encode(query, UTF_8)}")
        val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(15))
            .header("Accept", "application/sparql-results+json").GET().build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, response.statusCode(), response.body())
        return json.readTree(response.body()).required("boolean").asBoolean()
    }

    private companion object {
        val json: JsonMapper = JsonMapper.builder().build()
    }
}
