package org.linkedarchi.platform.hosted

import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import org.testcontainers.postgresql.PostgreSQLContainer

/** Runs the same loopback qualification against the package an operator will start. */
internal class PackagedHostedTestServer private constructor(
    val origin: URI,
    private val process: Process,
) : AutoCloseable {
    override fun close() = stop(process)

    companion object {
        private val tomcatPort = Regex("""Tomcat started on port (\d+) \(http\)""")

        fun start(jar: Path, postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer, directory: Path,
                  vararg properties: String): PackagedHostedTestServer {
            val log = Files.createTempFile(directory, "hosted-jar-", ".log")
            val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val process = ProcessBuilder(java, "-jar", jar.toString(), "--server.address=127.0.0.1",
                "--server.port=0", "--server.servlet.session.cookie.secure=false", *properties)
                .directory(directory.toFile())
                .redirectErrorStream(true)
                .redirectOutput(log.toFile())
                .apply {
                    environment().clear()
                    environment().putAll(mapOf(
                        "PATH" to checkNotNull(System.getenv("PATH")) { "A PATH with Git and Node is required for qualification" },
                        "HOSTED_DATABASE_URL" to postgres.jdbcUrl,
                        "HOSTED_DATABASE_USER" to postgres.username,
                        "HOSTED_DATABASE_PASSWORD" to postgres.password,
                        "OIDC_ISSUER_URI" to issuer.issuerUri,
                        "OIDC_CLIENT_ID" to issuer.clientId,
                        "OIDC_CLIENT_SECRET" to issuer.clientSecret,
                        "OIDC_REDIRECT_URI" to "{baseUrl}/login/oauth2/code/{registrationId}",
                    ))
                }
                .start()
            try {
                val origin = waitForHealth(process, log)
                issuer.allowRedirect(origin.port)
                return PackagedHostedTestServer(origin, process)
            } catch (failure: Throwable) {
                runCatching { stop(process) }.exceptionOrNull()?.let(failure::addSuppressed)
                throw failure
            }
        }

        private fun waitForHealth(process: Process, log: Path): URI {
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build().use { client ->
                val deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos()
                var origin: URI? = null
                while (System.nanoTime() < deadline) {
                    check(process.isAlive) { "Hosted boot JAR exited with status ${process.exitValue()} during startup ($log)" }
                    if (origin == null) {
                        origin = Files.newBufferedReader(log).useLines { lines ->
                            lines.mapNotNull { tomcatPort.find(it)?.groupValues?.get(1) }.firstOrNull()
                        }?.let { URI("http://127.0.0.1:$it") }
                    }
                    if (origin != null) {
                        val request = HttpRequest.newBuilder(origin.resolve("/health")).timeout(Duration.ofSeconds(2)).build()
                        try {
                            if (client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) return origin
                        } catch (_: IOException) {
                            // Tomcat can report its port before the health endpoint accepts requests.
                        }
                    }
                    Thread.sleep(100)
                }
            }
            error("Hosted boot JAR did not become healthy within 45 seconds ($log)")
        }

        private fun stop(process: Process) {
            val children = process.descendants().use { it.toList() }
            try {
                process.destroy()
                if (!process.waitFor(5, TimeUnit.SECONDS)) {
                    process.destroyForcibly()
                    check(process.waitFor(5, TimeUnit.SECONDS)) { "Hosted boot JAR could not be stopped" }
                }
            } finally {
                children.filter { it.isAlive }.forEach { it.destroyForcibly() }
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }
}
