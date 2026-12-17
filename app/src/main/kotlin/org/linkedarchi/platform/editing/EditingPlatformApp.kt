package org.linkedarchi.platform.editing

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import org.linkedarchi.platform.Json
import org.linkedarchi.platform.RdfStore
import tools.jackson.core.JacksonException
import tools.jackson.databind.JsonNode

/** Loopback entry point for qualifying the editing contract with real stores and an isolated tenant. */
internal class EditingPlatformApp(
    private val services: Map<String, EditingService>,
    private val defaultBackend: String,
    private val modelRoutes: Map<String, String>,
    private val actors: Map<String, Editor>,
    private val assets: AssetBundle,
    private val inbox: GitInbox?,
) {
    private fun handle(request: HttpExchange) {
        request.use { exchange ->
            exchange.responseHeaders.set("Cache-Control", "no-store")
            exchange.responseHeaders.set("X-Content-Type-Options", "nosniff")
            try {
                route(exchange)
            } catch (failure: EditingFailure) {
                sendJson(exchange, failure.status, mapOf("code" to failure.code, "message" to failure.message))
            } catch (failure: Exception) {
                if (failure !is IllegalArgumentException && failure !is JacksonException) {
                    System.err.println("Editing request failed (${failure.javaClass.simpleName}): ${failure.message?.take(160)}")
                    sendJson(exchange, 503, mapOf("code" to "unavailable", "message" to "The editing operation could not complete."))
                } else sendJson(exchange, 422, mapOf("code" to "invalid_change_set", "message" to "The request does not match the editing contract."))
            }
        }
    }

    private fun route(exchange: HttpExchange) {
        val path = exchange.requestURI.rawPath
        val method = exchange.requestMethod
        if (path == "/health" && method == "GET") return sendJson(exchange, 200, mapOf("status" to "ok"))
        val parts = path.split('/').drop(1)
        if (parts.size < 6 || parts.take(3) != listOf("api", "v1", "tenants") ||
            parts.drop(3).any { !editingId.matches(it) }) missing()
        val tenant = parts[3]
        val editor = authenticate(exchange, tenant)
        if (parts[4] == "editing") return control(exchange, editor, parts.drop(5))
        if (parts[4] != "models" || parts.size < 7) missing()
        val key = ModelKey(tenant, parts[5])
        val service = serviceFor(key)
        val tail = parts.drop(6)

        when (tail[0]) {
            "branches" -> when {
                tail.size == 1 && method == "GET" ->
                    sendJson(exchange, 200, mapOf("branches" to service.list(key, editor).map { it.json(key) }))
                tail.size == 1 && method == "POST" -> {
                    val body = body(exchange, setOf("name", "fromVersion"))
                    sendJson(exchange, 201, service.createBranch(key, editor, body.text("name"), body.id("fromVersion")).json(key))
                }
                tail.size == 2 && method == "GET" ->
                    sendJson(exchange, 200, service.branch(key, editor, tail[1]).json(key))
                tail.size == 3 && tail[2] == "reviews" && method == "GET" ->
                    sendJson(exchange, 200, mapOf("reviews" to service.listReviews(key, editor, tail[1])))
                tail.size == 3 && tail[2] == "change-sets" && method == "POST" -> {
                    val body = body(exchange, setOf("baseVersion", "removed", "added"), setOf("message", "origin"))
                    val removed = rdfPart(body.path("removed"))
                    val added = rdfPart(body.path("added"))
                    val origin = body.optionalText("origin") ?: "workspace"
                    require(origin in setOf("workspace", "la-gram", "import", "agent"))
                    val review = service.submit(key, editor, tail[1], body.id("baseVersion"),
                        removed.first, removed.second, added.first, added.second, origin, body.optionalText("message"))
                    sendJson(exchange, 201, service.getReview(key, editor, review.id))
                }
                tail.size == 3 && tail[2] == "merges" && method == "POST" -> {
                    val body = body(exchange, setOf("sourceBranchId", "sourceVersion", "expectedHeadVersion"))
                    val review = service.previewMerge(key, editor, tail[1], body.id("sourceBranchId"),
                        body.id("expectedHeadVersion"), body.id("sourceVersion"))
                    sendJson(exchange, 201, review.json(key))
                }
                else -> missing()
            }
            "versions" -> when {
                tail.size == 2 && method == "GET" -> sendJson(exchange, 200, service.snapshot(key, editor, tail[1]).first)
                tail.size == 3 && tail[2] == "rdf" && method == "GET" ->
                    send(exchange, 200, "application/trig", service.snapshot(key, editor, tail[1]).second)
                else -> missing()
            }
            "reviews" -> when {
                tail.size == 2 && method == "GET" -> sendJson(exchange, 200, service.getReview(key, editor, tail[1]))
                tail.size == 3 && tail[2] == "rdf" && method == "GET" ->
                    send(exchange, 200, "application/trig", service.reviewRdf(key, editor, tail[1]))
                tail.size == 3 && tail[2] == "publish" && method == "POST" -> {
                    val body = body(exchange, setOf("expectedHeadVersion", "candidateSha256"))
                    sendJson(exchange, 201, service.publish(key, editor, tail[1], body.id("expectedHeadVersion"),
                        body.digest("candidateSha256")))
                }
                else -> missing()
            }
            else -> missing()
        }
    }

    private fun control(exchange: HttpExchange, editor: Editor, path: List<String>) {
        when {
            path == listOf("asset-bundle") && exchange.requestMethod == "GET" -> {
                editor.requirePrivilege("provision")
                sendJson(exchange, 200, assets.json())
            }
            path == listOf("models") && exchange.requestMethod == "POST" -> {
                editor.requirePrivilege("provision")
                val body = body(exchange, setOf("modelId", "modelIri", "trig", "sha256", "assetBundle"), setOf("gitSeedCommit"))
                require(EditingRecords.asset(body.path("assetBundle")) == assets)
                val key = ModelKey(editor.tenantId, body.id("modelId"))
                val gitSeed = body.optionalText("gitSeedCommit")?.also { require(gitObjectId.matches(it)) }
                val trig = body.text("trig")
                if (gitSeed != null) {
                    if (inbox == null || inbox.readSeed(key, gitSeed) != trig)
                        throw EditingFailure(422, "invalid_change_set", "The registered Git seed differs from the model being provisioned.")
                }
                val main = serviceFor(key).bootstrap(key, editor, body.text("modelIri"), trig, body.digest("sha256"), gitSeed)
                sendJson(exchange, 201, mapOf("modelId" to key.modelId, "main" to main.json(key)))
            }
            path.size == 5 && path[0] == "models" && path[2] == "branches" && path[4] == "git" &&
                exchange.requestMethod == "POST" && inbox != null -> {
                editor.requirePrivilege("ingest")
                val body = body(exchange, setOf("gitRef", "gitCommit", "expectedHeadVersion"))
                val key = ModelKey(editor.tenantId, path[1])
                val service = serviceFor(key)
                val branch = service.branch(key, editor, path[3])
                require(body.text("gitRef") == "refs/heads/${branch.name}")
                val review = service.ingestGit(key, editor, branch.id, body.id("expectedHeadVersion"), body.text("gitCommit"), inbox)
                sendJson(exchange, 201, review.json(key))
            }
            path.size == 5 && path[0] == "models" && path[2] == "branches" && path[4] == "git-publication" &&
                exchange.requestMethod == "POST" -> {
                val body = body(exchange, setOf("expectedHeadVersion"))
                val key = ModelKey(editor.tenantId, path[1])
                val publication = serviceFor(key).publishGit(key, editor, path[3], body.id("expectedHeadVersion"))
                sendJson(exchange, 200, publication.json())
            }
            else -> missing()
        }
    }

    private fun serviceFor(key: ModelKey) =
        services.getValue(modelRoutes["${key.tenantId}/${key.modelId}"] ?: defaultBackend)

    private fun authenticate(exchange: HttpExchange, tenant: String): Editor {
        val token = exchange.requestHeaders["Authorization"]?.singleOrNull()
        val actor = token?.takeIf { it.startsWith("Bearer ", true) && it.length <= 512 }
            ?.let { actors[sha256(it.substring(7))] }
            ?: throw EditingFailure(401, "unauthenticated", "A valid bearer credential is required.")
        if (actor.tenantId != tenant) missing()
        return actor
    }

    private fun body(exchange: HttpExchange, required: Set<String>, optional: Set<String> = emptySet()): JsonNode {
        require(exchange.requestHeaders.getFirst("Content-Type")?.substringBefore(';')?.trim() == "application/json")
        val limit = RdfStore.MAX_RDF_BYTES.toInt()
        val bytes = exchange.requestBody.readNBytes(limit + 1)
        if (bytes.size > limit) throw EditingFailure(422, "invalid_change_set", "The request size limit was exceeded.")
        val text = try { UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
        catch (_: java.nio.charset.CharacterCodingException) { throw IllegalArgumentException("Expected UTF-8") }
        val value = EditingRecords.parse(text)
        require(value.propertyNames().containsAll(required) && value.propertyNames().all { it in required || it in optional })
        return value
    }

    private fun rdfPart(value: JsonNode): Pair<String, String> {
        require(value.isObject && value.propertyNames().toSet() == setOf("trig", "sha256"))
        return value.text("trig") to value.digest("sha256")
    }

    private fun sendJson(exchange: HttpExchange, status: Int, body: Any) =
        send(exchange, status, "application/json", Json.encode(body))

    private fun send(exchange: HttpExchange, status: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(UTF_8)
        exchange.responseHeaders.set("Content-Type", "$contentType; charset=utf-8")
        exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1L else bytes.size.toLong())
        exchange.responseBody.write(bytes)
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            require(args.size == 1) { "Pass the path to the editing server configuration." }
            val config = EditingRecords.parse(Files.readString(Path.of(args.single())))
            val rdf = EditingRdf(Path.of(config.text("laGramGitCli")))
            val actors = config.path("principals").values().associate { actor ->
                val roles = graphRoles.toSet()
                val read = EditingRecords.strings(actor.path("read")).toSet()
                val write = EditingRecords.strings(actor.path("write")).toSet()
                val privileges = EditingRecords.strings(actor.path("privileges")).toSet()
                require(read.all { it in roles } && write.all { it in read } &&
                    privileges.all { it in setOf("provision", "edit", "publish", "ingest", "export") })
                actor.digest("tokenSha256") to Editor(actor.id("id"), actor.id("tenantId"), privileges, read, write)
            }
            require(actors.isNotEmpty() && actors.size == config.path("principals").size())
            val inboxRoot = config.optionalText("gitInbox")?.let { Path.of(it).toRealPath() }
            val inbox = inboxRoot?.let { GitInbox(it, config.text("gitModelFile")) }
            val defaultBackend = config.text("backend")
            val routes = if (config.has("modelRoutes")) EditingRecords.stringMap(config.path("modelRoutes")) else emptyMap()
            require(routes.keys.all { route ->
                val path = route.split('/')
                path.size == 2 && path.all(editingId::matches)
            })
            val backends = routes.values.toSet() + defaultBackend
            require(backends.all { it in setOf("git", "rdf4j") }) { "Use the git or rdf4j editing backend." }
            val gitRoot = if ("git" in backends) Path.of(config.text("gitRoot")).toAbsolutePath().normalize() else null
            val outbox = config.optionalText("gitOutbox")?.let { path ->
                val root = Path.of(path).toRealPath()
                val otherRoots = listOfNotNull(inboxRoot, gitRoot).map { configured ->
                    val existing = generateSequence(configured, Path::getParent).first { Files.exists(it) }
                    existing.toRealPath().resolve(existing.relativize(configured))
                }
                require(otherRoots.none { root.startsWith(it) || it.startsWith(root) }) {
                    "Use separate directories for Git publication, ingress and the private editing store."
                }
                GitOutbox(root, config.text("gitModelFile"))
            }
            val services = backends.associateWith { backend ->
                val store = when (backend) {
                    "git" -> GitEditingStore(checkNotNull(gitRoot))
                    else -> Rdf4jEditingStore(config.text("rdf4jServer"), config.text("rdf4jRepository"))
                }
                EditingService(store, rdf, outbox)
            }
            val app = EditingPlatformApp(services, defaultBackend, routes, actors, rdf.assetBundle, inbox)
            System.setProperty("sun.net.httpserver.maxReqTime", "45")
            System.setProperty("sun.net.httpserver.maxRspTime", "120")
            System.setProperty("jdk.httpserver.maxConnections", "64")
            val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), config.path("port").intValue()), 32)
            val workers = ThreadPoolExecutor(4, 4, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(32),
                ThreadPoolExecutor.CallerRunsPolicy())
            server.executor = workers
            server.createContext("/", app::handle)
            Runtime.getRuntime().addShutdownHook(Thread({
                server.stop(1)
                workers.shutdownNow()
                services.values.forEach(EditingService::close)
            }, "editing-shutdown"))
            server.start()
            println("Linked.Archi editing backend listening at http://127.0.0.1:${server.address.port}")
        }

        private fun JsonNode.id(key: String) = text(key).also { require(editingId.matches(it)) }
        private fun JsonNode.digest(key: String) = text(key).also { require(sha256Pattern.matches(it)) }
        private fun missing(): Nothing = throw EditingFailure(404, "not_found", "The requested resource was not found.")
    }
}
