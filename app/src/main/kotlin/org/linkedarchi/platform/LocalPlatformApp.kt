package org.linkedarchi.platform

import com.sun.net.httpserver.Headers
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLEncoder
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Unauthenticated local prototype. Deployment must bind this service to loopback. */
class LocalPlatformApp(private val imports: ImportService) {
    private fun handle(exchange: HttpExchange) {
        try {
            securityHeaders(exchange.responseHeaders)
            validateHost(exchange.requestHeaders)
            val path = exchange.requestURI.rawPath; val method = exchange.requestMethod
            when {
                method == "GET" && path == "/health" -> json(exchange, 200, mapOf("status" to "ok", "mode" to "local-prototype"))
                path == "/api/import-formats" -> if (method == "GET") json(exchange, 200, InputFormat.catalog()) else methodNotAllowed(exchange, "GET")
                path == "/api/imports" -> when (method) {
                    "GET" -> json(exchange, 200, mapOf("imports" to imports.list()))
                    "POST" -> upload(exchange)
                    else -> methodNotAllowed(exchange, "GET, POST")
                }
                path.startsWith("/api/imports/") -> if (method != "GET") methodNotAllowed(exchange, "GET") else job(exchange, path)
                path in STATIC -> if (method != "GET") methodNotAllowed(exchange, "GET") else resource(exchange, STATIC.getValue(path))
                else -> error(exchange, 404, "Not found.")
            }
        } catch (invalid: Uploads.InvalidUpload) {
            try { error(exchange, invalid.status, invalid.message ?: "Invalid upload.") } catch (ignored: IOException) { }
        } catch (failure: Exception) {
            System.err.println("HTTP request failed (${failure.javaClass.simpleName}).")
            try { error(exchange, 500, "The local service could not complete this request.") } catch (ignored: IOException) { }
        } finally { exchange.close() }
    }
    private fun upload(exchange: HttpExchange) {
        validateMutation(exchange.requestHeaders)
        val format = InputFormat.fromRequest(exchange.requestHeaders.getFirst("Content-Type"), exchange.requestHeaders.getFirst("X-Input-Format"))
        val declared = exchange.requestHeaders.getFirst("Content-Length")
        val length = if (declared == null) -1L else try {
            declared.toLong().also { if (it < 0) throw NumberFormatException() }
        } catch (invalid: NumberFormatException) { throw Uploads.InvalidUpload(400, "Invalid Content-Length.") }
        val name = Uploads.filename(exchange.requestHeaders.getFirst("X-Filename"))
        val job = imports.accept(exchange.requestBody, name, length, format)
        exchange.responseHeaders.set("Location", "/api/imports/${job.id()}")
        json(exchange, 202, job.json())
    }
    private fun job(exchange: HttpExchange, path: String) {
        val parts = path.removePrefix("/api/imports/").split('/')
        if (parts.size !in 1..2 || !validId(parts[0])) { error(exchange, 404, "Import not found."); return }
        val job = imports.get(parts[0]) ?: run { error(exchange, 404, "Import not found."); return }
        if (parts.size == 1) { json(exchange, 200, job.json()); return }
        val kind = parts[1]
        if (kind == "snapshot") { json(exchange, 200, imports.snapshot(job)); return }
        if (kind in setOf("graph.json", "details.json")) {
            imports.snapshot(job)
            if (!GraphSnapshots.ready(job)) { error(exchange, 409, "The graph snapshot is not ready yet."); return }
            val file = GraphSnapshots.artifact(job, kind)
            exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(200, Files.size(file))
            Files.newInputStream(file).use { it.transferTo(exchange.responseBody) }
            return
        }
        if (kind in setOf("graph", "capabilities", "search")) {
            val parameters = viewParameters(exchange.requestURI.rawQuery, kind)
            val root = parameters[if (kind == "search") "q" else "root"]
            if (kind == "search" && root == null) throw Uploads.InvalidUpload(400, "Search requires q.")
            val depth = parameters.getOrDefault("depth", "1").toInt()
            try { json(exchange, 200, imports.view(job, kind, root, depth)) }
            catch (invalid: Uploads.InvalidUpload) { throw invalid }
            catch (failure: Exception) {
                System.err.println("Model view failed (${failure.javaClass.simpleName}).")
                error(exchange, 503, "The stored model view is unavailable. Check the RDF service and retry.")
            }
            return
        }
        if (kind !in setOf("source", "rdf", "report")) { error(exchange, 404, "Artifact not found."); return }
        val artifact = job.artifact(kind)
        if (!Files.isRegularFile(artifact)) { error(exchange, 404, "This artifact is not available yet."); return }
        val filename = when (kind) { "source" -> job.get("filename"); "rdf" -> "model-${job.id()}.trig"; else -> "validation-${job.id()}.ttl" }
        val mime = when (kind) { "source" -> job.format().mediaType; "rdf" -> "application/trig"; else -> "text/turtle" }
        exchange.responseHeaders.set("Content-Type", mime)
        exchange.responseHeaders.set("Content-Disposition", "attachment; filename=\"download\"; filename*=UTF-8''" +
            URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20"))
        exchange.sendResponseHeaders(200, Files.size(artifact))
        Files.newInputStream(artifact).use { it.transferTo(exchange.responseBody) }
    }
    companion object {
        private val STATIC = mapOf("/" to "web/index.html", "/index.html" to "web/index.html", "/app.js" to "web/app.js",
            "/style.css" to "web/style.css", "/views.js" to "web/views.js", "/fixtures/capability-demo.xml" to "fixtures/capability-demo.xml")
        @JvmStatic @Throws(IOException::class)
        fun main(args: Array<String>) {
            System.setProperty("sun.net.httpserver.maxReqTime", "60")
            System.setProperty("sun.net.httpserver.maxRspTime", "120")
            System.setProperty("sun.net.httpserver.drainAmount", "0")
            System.setProperty("jdk.httpserver.maxConnections", "64")
            System.setProperty("sun.net.httpserver.maxReqHeaders", "64")
            val config = ImportService.Config(Path.of(env("DATA_DIR", "/var/linked-archi")),
                Path.of(env("CONVERTER_JAR", "/opt/linked-archi/converter.jar")),
                Path.of(env("SEMANTIC_ASSETS", "/opt/linked-archi/semantic-assets/current")),
                Path.of(env("RUNTIME_MANIFEST", "/opt/linked-archi/runtime-manifest.json")), Duration.ofSeconds(120), Duration.ofSeconds(300))
            val store = RdfStore(env("RDF4J_SERVER_URL", "http://rdf4j:8080/rdf4j-server"), env("RDF4J_REPOSITORY", "linked-archi"))
            val imports = ImportService(config, store)
            val app = LocalPlatformApp(imports)
            val server = HttpServer.create(InetSocketAddress("0.0.0.0", 8080), 32)
            val requests = ThreadPoolExecutor(8, 8, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(64),
                Thread.ofPlatform().name("http-worker-", 0).factory(), ThreadPoolExecutor.CallerRunsPolicy())
            server.executor = requests
            server.createContext("/", app::handle)
            Runtime.getRuntime().addShutdownHook(Thread({ server.stop(1); requests.shutdownNow(); imports.close() }, "platform-shutdown"))
            server.start()
            println("Linked.Archi local upload service is listening on port 8080.")
        }
        private fun env(key: String, fallback: String) = System.getenv(key)?.takeUnless { it.isBlank() } ?: fallback
        private fun validId(value: String) = try { UUID.fromString(value).toString() == value } catch (e: IllegalArgumentException) { false }
        @JvmStatic @Throws(Uploads.InvalidUpload::class)
        fun viewParameters(query: String?, kind: String): Map<String, String> {
            val parameters = linkedMapOf<String, String>()
            if (query.isNullOrEmpty()) return parameters
            if (query.length > 8192) throw Uploads.InvalidUpload(400, "View parameters are too long.")
            try {
                for (part in query.split('&')) {
                    val pair = part.split('=', limit = 2)
                    require(pair.size == 2)
                    val key = URLDecoder.decode(pair[0], StandardCharsets.UTF_8)
                    val value = URLDecoder.decode(pair[1], StandardCharsets.UTF_8)
                    require((kind == "graph" && key in setOf("root", "depth") || kind == "search" && key == "q" && value.length <= 256) &&
                        value.isNotBlank() && parameters.putIfAbsent(key, value) == null)
                }
                if ("depth" in parameters) require("root" in parameters && parameters["depth"] in setOf("1", "2", "3"))
                parameters["root"]?.let { require(it.length <= 4096 && URI.create(it).isAbsolute) }
            } catch (invalid: IllegalArgumentException) {
                throw Uploads.InvalidUpload(400, "Use root and depth=1, 2 or 3 for graph views, q (up to 256 characters) for search; capability maps take no parameters.")
            }
            return parameters
        }
        @JvmStatic @Throws(Uploads.InvalidUpload::class)
        fun validateHost(headers: Headers) {
            val host = headers.getFirst("Host")
            if (host == null || headers["Host"]!!.size != 1) throw Uploads.InvalidUpload(400, "A valid local Host header is required.")
            try {
                val uri = URI.create("http://$host")
                require(uri.host != null && uri.userInfo == null && uri.rawPath.isEmpty() && uri.rawQuery == null && uri.rawFragment == null &&
                    uri.host.lowercase(Locale.ROOT) in setOf("localhost", "127.0.0.1", "[::1]", "::1", "app"))
            } catch (e: IllegalArgumentException) { throw Uploads.InvalidUpload(403, "This local service only accepts local hostnames.") }
        }
        @JvmStatic @Throws(Uploads.InvalidUpload::class)
        fun validateMutation(headers: Headers) {
            validateHost(headers)
            val site = headers.getFirst("Sec-Fetch-Site")
            if (site != null && site !in setOf("same-origin", "none")) throw Uploads.InvalidUpload(403, "Cross-site uploads are not allowed.")
            val origin = headers.getFirst("Origin") ?: return
            try {
                val supplied = URI.create(origin); val expected = URI.create("http://" + headers.getFirst("Host"))
                require(headers["Origin"]!!.size == 1 && supplied.scheme == "http" && supplied.host != null &&
                    supplied.host.equals(expected.host, ignoreCase = true) && port(supplied) == port(expected) && supplied.userInfo == null &&
                    supplied.rawPath.isEmpty() && supplied.rawQuery == null && supplied.rawFragment == null)
            } catch (e: IllegalArgumentException) { throw Uploads.InvalidUpload(403, "The upload Origin must match this local service.") }
        }
        private fun port(uri: URI) = if (uri.port == -1) 80 else uri.port
        private fun securityHeaders(headers: Headers) {
            headers.set("X-Content-Type-Options", "nosniff"); headers.set("Referrer-Policy", "no-referrer")
            headers.set("X-Frame-Options", "DENY"); headers.set("Cache-Control", "no-store")
            headers.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; base-uri 'none'; frame-ancestors 'none'; form-action 'self'")
        }
        private fun resource(exchange: HttpExchange, name: String) {
            LocalPlatformApp::class.java.classLoader.getResourceAsStream(name).use { input ->
                if (input == null) { error(exchange, 404, "Resource not found."); return }
                val type = when { name.endsWith(".html") -> "text/html"; name.endsWith(".js") -> "text/javascript"; name.endsWith(".css") -> "text/css"; else -> "application/xml" }
                val body = input.readAllBytes()
                exchange.responseHeaders.set("Content-Type", "$type; charset=utf-8")
                exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.write(body)
            }
        }
        private fun methodNotAllowed(exchange: HttpExchange, allow: String) { exchange.responseHeaders.set("Allow", allow); error(exchange, 405, "Method not allowed.") }
        private fun error(exchange: HttpExchange, status: Int, message: String) { exchange.responseHeaders.set("Connection", "close"); json(exchange, status, mapOf("error" to message)) }
        private fun json(exchange: HttpExchange, status: Int, body: Any) {
            val bytes = Json.encode(body).toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes); it.flush() }
        }
    }
}
