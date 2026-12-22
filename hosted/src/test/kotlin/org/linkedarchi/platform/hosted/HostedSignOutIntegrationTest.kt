package org.linkedarchi.platform.hosted

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.linkedarchi.platform.hosted.HostedTestRuntime.browser
import org.linkedarchi.platform.hosted.HostedTestRuntime.origin
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start
import org.linkedarchi.platform.hosted.SyntheticOidcIssuer.Sessions
import org.slf4j.LoggerFactory
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * Signing out of the hosted service, the answer to a browser that is signed out, and the page that sign-in lands
 * on (TEN-02).
 */
class HostedSignOutIntegrationTest {
    @Test
    fun `signing out ends the identity provider's session, and another account signs in with the same browser`() =
        installation(Sessions.ENDED_ON_REQUEST) { app, issuer ->
            browser(app).use { browser ->
                val csrf = browser.login(issuer, "viewer")
                val next = URI(browser.signOut(csrf))
                browser.expect(401, SESSION)

                // The answer names the provider's end-session address. It carries the ID token of the sign-in, which
                // names the provider's session, and the page to come back to.
                assertEquals("${issuer.issuerUri}/end-session", next.toString().substringBefore('?'))
                val sent = parameters(next)
                assertEquals(setOf("id_token_hint", "post_logout_redirect_uri"), sent.keys)
                assertEquals("${origin(app)}/signed-out", sent["post_logout_redirect_uri"])

                val back = browser.open(next.toString())
                assertEquals(302, back.statusCode(), back.body().decodeToString())
                assertEquals(URI("${origin(app)}/signed-out"), browser.target(back))
                val page = signedOutPage(browser)
                assertFalse("identity provider" in page, "The provider's session has ended, so the page has nothing to say about it")

                assertNull(browser.signInAgain(issuer), "The provider no longer knows the browser and asks for an account")
                browser.login(issuer, "editor")
            }
        }

    @Test
    fun `signing out says that the provider's session stays, when the provider has no address that ends it`() =
        installation(Sessions.KEPT) { app, issuer ->
            browser(app).use { browser ->
                val csrf = browser.login(issuer, "viewer")
                assertEquals("/signed-out", browser.signOut(csrf))
                browser.expect(401, SESSION)
                assertTrue(PROVIDER_STAYS in signedOutPage(browser))
                assertEquals("viewer", browser.signInAgain(issuer), "The provider still knows the browser, as the page says")
            }
        }

    @Test
    fun `signing out leaves the provider's session when the installation turns provider sign-out off`() =
        installation(Sessions.ENDED_ON_REQUEST, "--linked-archi.web.provider-sign-out=false",
            "--linked-archi.web.after-sign-out=/portal/") { app, issuer ->
            browser(app).use { browser ->
                val csrf = browser.login(issuer, "viewer")
                assertEquals("/portal/", browser.signOut(csrf), "The browser goes to the installation's own page")
                browser.expect(401, SESSION)
                assertTrue(PROVIDER_STAYS in signedOutPage(browser))
                assertEquals("viewer", browser.signInAgain(issuer))
            }
        }

    @Test
    fun `the provider returns the browser to the installation's page on the origin of the registered callback`() {
        // The callback is registered with a whole address, as it is behind a reverse proxy, so the port is chosen first.
        val port = ServerSocket(0).use { it.localPort }
        installation(Sessions.ENDED_ON_REQUEST, "--server.port=$port", "--linked-archi.web.after-sign-out=/portal/",
            "--spring.security.oauth2.client.registration.platform.redirect-uri=http://127.0.0.1:$port/login/oauth2/code/platform",
            returnPaths = setOf("/portal/")) { app, issuer ->
            browser(app).use { browser ->
                val csrf = browser.login(issuer, "viewer")
                // The request reaches the platform under another host name than the registered one, as a request does
                // that a proxy passes on without the public address. The session is the same one.
                val session = requireNotNull(browser.cookie("JSESSIONID"))
                val next = URI(browser.signOut(csrf, "http://localhost:$port/logout", mapOf("Cookie" to "JSESSIONID=$session")))
                assertEquals("http://127.0.0.1:$port/portal/", parameters(next)["post_logout_redirect_uri"])

                val back = browser.open(next.toString())
                assertEquals(302, back.statusCode(), back.body().decodeToString())
                assertEquals(URI("${origin(app)}/portal/"), browser.target(back))
                assertNull(browser.signInAgain(issuer))
            }
        }
    }

    @Test
    fun `a browser that opens a page signed out is sent to sign-in, and every other request gets 401`() =
        installation(Sessions.NONE) { app, issuer ->
            browser(app).use { browser ->
                for (page in listOf("/workspace/", "/portal/index.html", "/workspace/?model=sample")) {
                    val opened = browser.open(page)
                    assertEquals(302, opened.statusCode(), page)
                    // The address is a path, so the browser stays on the scheme and the host that it used, also
                    // behind a proxy.
                    assertEquals(SIGN_IN_PATH, header(opened, "Location"), page)
                }
                // A page's own request and a program's request get a status they can act on.
                assertEquals(401, browser.status("/workspace/"), "A request that accepts JSON")
                assertEquals(401, browser.status("/workspace/", headers = mapOf("Accept" to "*/*")), "A request that accepts anything")
                assertEquals(401, browser.status("/workspace/", headers = mapOf("Accept" to "not a media type")))
                assertEquals(401, browser.status(SESSION, headers = mapOf("Accept" to BROWSER_ACCEPT)),
                    "A request under /api/, whatever it accepts")
                assertEquals(401, browser.status("/workspace/", "HEAD", mapOf("Accept" to BROWSER_ACCEPT)),
                    "A request that is not a GET")
                // The error page of a request that failed gets the 401 too, here of a sign-in with a client that the
                // installation does not have. A redirect to sign-in would hide the failure, and it would repeat
                // without end when the request that failed is a step of sign-in.
                assertEquals(401, browser.open("/oauth2/authorization/other").statusCode())

                // Sign-in brings the browser back to the page that it asked for last. None of the other requests
                // took that page's place. The signed-out page then sends the browser to the landing page.
                assertEquals(URI("${origin(app)}/workspace/?model=sample"), browser.signIn(issuer, "viewer"))
                val signedIn = browser.open("/signed-out")
                assertEquals(303, signedIn.statusCode(), signedIn.body().decodeToString())
                assertEquals(URI("${origin(app)}$SESSION"), browser.target(signedIn))
            }
        }

    @Test
    fun `sign-in lands once on the page that the browser asked for, and on the landing page after that`() =
        installation(Sessions.NONE) { app, issuer ->
            browser(app).use { browser ->
                // The query comes back as the browser sent it.
                val page = "/workspace/?tenant=example&model=shop%20floor"
                assertEquals(302, browser.open(page).statusCode())
                assertEquals(URI("${origin(app)}$page"), browser.signIn(issuer, "viewer"))
                assertEquals(URI("${origin(app)}$SESSION"), browser.signIn(issuer, "viewer"), "A second sign-in of the same session")
            }
            browser(app).use { browser ->
                // An address that is too long to keep is not kept, and it still takes the place of the page before it.
                assertEquals(302, browser.open("/workspace/?model=sample").statusCode())
                assertEquals(302, browser.open("/workspace/?note=" + "a".repeat(ASKED_PAGE_LENGTH)).statusCode())
                assertEquals(URI("${origin(app)}$SESSION"), browser.signIn(issuer, "viewer"))
            }
        }

    @Test
    fun `the page that sign-in lands on is an address on the platform's own origin`() {
        assertEquals("/", askedPage("/", null))
        assertEquals("/portal/index.html", askedPage("/portal/index.html", null))
        assertEquals("/workspace/?tenant=example&model=shop%20floor", askedPage("/workspace/", "tenant=example&model=shop%20floor"))
        // A query may hold any address. It is this origin's page that reads it.
        assertEquals("/workspace/?next=https://elsewhere.example/a?b", askedPage("/workspace/", "next=https://elsewhere.example/a?b"))
        val longest = "a".repeat(ASKED_PAGE_LENGTH - "/?".length)
        assertEquals("/?$longest", askedPage("/", longest))
        assertNull(askedPage("/", longest + "a"), "An address of more than $ASKED_PAGE_LENGTH characters")

        for ((path, query) in listOf<Pair<String, String?>>("//elsewhere.example/" to null, "/portal//elsewhere.example/" to null,
            "/\\elsewhere.example/" to null, "https://elsewhere.example/" to null, "portal/" to null, "" to null,
            "/por tal/" to null, "/portal/\r\nSet-Cookie:a=b" to null, "/portal/" to "note=a b", "/portal/" to "a\\b",
            "/portal/" to "a#b", "/portal/" to "a\"b"))
            assertNull(askedPage(path, query), "$path with the query $query")
    }

    @Test
    fun `a sign-in that does not succeed ends on a page that offers to try again`() =
        installation(Sessions.NONE) { app, issuer ->
            browser(app).use { browser ->
                assertEquals(302, browser.open("/workspace/?model=sample").statusCode())
                // The platform refuses an ID token of another issuer and sends the browser to the page.
                val refused = browser.rejectLogin(issuer, tokenIssuer = "https://wrong-issuer.example", audience = issuer.clientId)
                assertEquals(302, refused.statusCode(), refused.body().decodeToString())
                assertEquals(URI("${origin(app)}$SIGN_IN_FAILED"), browser.target(refused))
                val text = plainPage(browser, SIGN_IN_FAILED, "Sign-in did not succeed", "Try again")
                assertTrue("You are not signed in." in text, text)
                browser.expect(401, SESSION)

                // Trying again lands on the page that the browser asked for before the sign-in that failed.
                assertEquals(URI("${origin(app)}/workspace/?model=sample"), browser.signIn(issuer, "viewer"))
                // The browser is signed in now, so the page's statement is not true of it. It goes to the landing page.
                val signedIn = browser.open(SIGN_IN_FAILED)
                assertEquals(303, signedIn.statusCode(), signedIn.body().decodeToString())
                assertEquals(URI("${origin(app)}$SESSION"), browser.target(signedIn))
            }
        }

    @Test
    fun `opening the sign-in page by its address starts sign-in, and a browser that is signed in goes to the landing page`() =
        installation(Sessions.NONE) { app, issuer ->
            browser(app).use { browser ->
                val warnings = webWarnings {
                    // `/login` is the address of the sign-in page, not of the API, so it starts sign-in whatever the
                    // request accepts.
                    for (accept in listOf(BROWSER_ACCEPT, "*/*")) {
                        val opened = browser.response("/login", headers = mapOf("Accept" to accept))
                        assertEquals(302, opened.statusCode(), accept)
                        assertEquals(SIGN_IN_PATH, header(opened, "Location"), accept)
                        assertEquals("no-store", header(opened, "Cache-Control"), accept)
                    }

                    // The page that the browser asked for before stays in the session, so sign-in still lands on it.
                    assertEquals(302, browser.open("/workspace/?model=sample").statusCode())
                    assertEquals(SIGN_IN_PATH, header(browser.open("/login"), "Location"))
                    assertEquals(URI("${origin(app)}/workspace/?model=sample"), browser.signIn(issuer, "viewer"))

                    // A browser that is signed in goes to the landing page, as from the signed-out page.
                    val signedIn = browser.open("/login")
                    assertEquals(303, signedIn.statusCode(), signedIn.body().decodeToString())
                    assertEquals(URI("${origin(app)}$SESSION"), browser.target(signedIn))
                }
                assertEquals(emptyList<String>(), warnings)
            }
        }

    @Test
    fun `sign-out is refused without the session's token, and a session that has ended has none`() =
        installation(Sessions.ENDED_ON_REQUEST) { app, issuer ->
            browser(app).use { browser ->
                val csrf = browser.login(issuer, "viewer")
                browser.expect(403, "/logout", "POST")
                browser.expect(403, "/logout", "POST", csrf = csrf.copy(token = "invalid-token"))
                assertEquals("viewer", browser.expect(200, SESSION).required("subject").asString(), "A refused sign-out ends nothing")
                browser.signOut(csrf)
                // The session has ended and its token with it. The browser is signed out, so the answer is the 401
                // that every request gets that needs a session.
                browser.expect(401, "/logout", "POST", csrf = csrf)
            }
        }

    @Test
    fun `a request that is under way when its session is signed out gets 401, and its route does not fail`() =
        installation(Sessions.NONE, sources = arrayOf(HeldRequests::class.java)) { app, issuer ->
            val requests = app.getBean(HeldRequests::class.java)
            browser(app).use { browser ->
                // Each of these routes takes the signed-in account. Signing out clears the account of every request
                // of the session, also of one that the security filters have already let in.
                for ((method, path) in listOf("GET" to SESSION, "GET" to "/invitations/current", "POST" to "/invitations/current")) {
                    val csrf = browser.login(issuer, "viewer")
                    val answer = CompletableFuture.supplyAsync {
                        browser.response(path, method, csrf = csrf, headers = mapOf(HeldRequests.HEADER to "held")).statusCode()
                    }
                    requests.whileHeld { browser.signOut(csrf) }
                    assertEquals(401, answer.get(HeldRequests.WAIT_SECONDS, TimeUnit.SECONDS), "$method $path")
                    assertEquals(emptyList<String>(), requests.failures.map(Exception::toString), "$method $path")
                }
            }
        }

    @Test
    fun `the page after sign-out is a fixed path on the platform's own origin`() {
        for (path in listOf("/signed-out", "/portal/", "/", "/portal/index.html", "/a_b/c-d/"))
            assertTrue(path.matches(landingPath), path)
        for (address in listOf("https://elsewhere.example/", "//elsewhere.example/", "portal/", "/portal/?next=1", "/portal/#top",
            "/portal/../x", "/portal//x", "/por tal/", ""))
            assertFalse(address.matches(landingPath), address)

        // The service refuses to start with such an address, so that a setting cannot send a browser elsewhere.
        val failure = assertThrows(Exception::class.java) {
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer, "--linked-archi.web.after-sign-out=https://elsewhere.example/").close()
            }
        }
        assertTrue(generateSequence(failure as Throwable?) { it.cause }
            .any { it.message?.contains("The sign-out landing page must be a fixed path on the hosted origin.") == true },
            failure.toString())
    }

    /** Opens the signed-out page without a session and returns its text. */
    private fun signedOutPage(browser: HostedTestBrowser): String = plainPage(browser, "/signed-out", "You are signed out", "Sign in")

    /**
     * Opens the platform's own page at [address] without a session and returns its text. The page has [heading], a
     * link named [link] that starts sign-in, and no script.
     */
    private fun plainPage(browser: HostedTestBrowser, address: String, heading: String, link: String): String {
        val page = browser.open(address)
        assertEquals(200, page.statusCode(), page.body().decodeToString())
        assertEquals("text/html;charset=UTF-8", header(page, "Content-Type").replace(" ", ""))
        assertEquals("no-store", header(page, "Cache-Control"))
        assertTrue("default-src 'none'" in header(page, "Content-Security-Policy"))
        val text = page.body().decodeToString()
        assertTrue("<h1>$heading</h1>" in text, text)
        assertTrue("""<a href="$SIGN_IN_PATH">$link</a>""" in text, text)
        assertFalse("<script" in text, text)
        // The page's stylesheet is read without a session too.
        assertEquals(200, browser.status("/invitations/invitation.css", headers = mapOf("Accept" to "text/css")))
        return text
    }

    /**
     * Runs [requests] and returns the warnings that Spring's web layer logged meanwhile. It logs one, for example,
     * for a request that no route of the service accepts.
     */
    private fun webWarnings(requests: () -> Unit): List<String> {
        val logger = LoggerFactory.getLogger("org.springframework.web") as Logger
        val events = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(events)
        try {
            requests()
        } finally {
            logger.detachAppender(events)
        }
        return synchronized(events) { events.list.filter { it.level.isGreaterOrEqual(Level.WARN) }.map { it.formattedMessage } }
    }

    /**
     * Starts the service with an identity provider that treats sessions as [sessions] says, runs [test] and stops
     * both. [returnPaths] are the paths the provider sends a browser back to after sign-out.
     */
    private fun installation(sessions: Sessions, vararg properties: String, returnPaths: Set<String> = setOf("/signed-out"),
                             sources: Array<Class<*>> = emptyArray(),
                             test: (ConfigurableApplicationContext, SyntheticOidcIssuer) -> Unit) {
        SyntheticOidcIssuer(sessions).use { issuer ->
            issuer.signOutReturnPaths = returnPaths
            start(postgres, issuer, *properties, sources = sources).use { app -> test(app, issuer) }
        }
    }

    private fun header(response: HttpResponse<ByteArray>, name: String): String = response.headers().firstValue(name).orElse("")

    private fun parameters(address: URI): Map<String, String> = address.rawQuery.split('&').associate {
        URLDecoder.decode(it.substringBefore('='), UTF_8) to URLDecoder.decode(it.substringAfter('='), UTF_8)
    }

    companion object {
        private const val SESSION = "/api/v1/session"

        /** The address that Spring Security sends a browser to when its sign-in did not succeed. */
        private const val SIGN_IN_FAILED = "/login?error"
        private const val PROVIDER_STAYS = "Your identity provider may still have you signed in."

        /** The database of the class. Every test starts the service on it with an identity provider of its own. */
        private val postgres: PostgreSQLContainer = postgres()

        @JvmStatic
        @BeforeAll
        fun startDatabase() = postgres.start()

        @JvmStatic
        @AfterAll
        fun stopDatabase() = postgres.stop()
    }
}
