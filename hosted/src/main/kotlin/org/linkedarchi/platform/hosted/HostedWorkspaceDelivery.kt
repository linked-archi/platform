package org.linkedarchi.platform.hosted

import java.nio.file.Path
import java.time.Duration
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.http.CacheControl
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@ConfigurationProperties("linked-archi.workspace-delivery")
internal data class WorkspaceDeliverySettings(
    val archive: Path,
    val sha256: String,
    val metamodelAssets: Path,
    val metamodelSha256: String,
    val tenantId: String,
    val modelId: String,
)

@RestController
@RequestMapping("/workspace")
@ConditionalOnProperty(prefix = "linked-archi.workspace-delivery", name = ["archive"])
@EnableConfigurationProperties(WorkspaceDeliverySettings::class)
internal class HostedWorkspaceDelivery(private val settings: WorkspaceDeliverySettings, private val registry: HostedModelRegistry,
                                       backends: HostedModelBackends) {
    init {
        require(validId(settings.tenantId) && validId(settings.modelId)) { "Invalid Workspace landing model." }
    }

    private val artifacts = WorkspaceDeliveryArtifacts(settings.archive, settings.sha256, settings.metamodelAssets, settings.metamodelSha256)
    private val launch = checkNotNull(javaClass.getResourceAsStream("/workspace-delivery/launch.js")).use { it.readAllBytes() }

    /**
     * The earlier bundled sets a version may be pinned to and still be opened with the set this page serves: those
     * the model codec reads with its installed set, where that set is the page's. The Workspace is told them, since
     * it opens a version only on the assets of its pin.
     */
    private val earlierAssets: List<String> by lazy {
        try {
            backends.codec?.describe()?.takeIf { it.installed == artifacts.assetSha256 }?.earlier.orEmpty()
        } catch (failure: Exception) {
            log.warn("The model codec did not say which earlier bundled sets it reads.", failure)
            emptyList()
        }
    }

    @GetMapping("", "/")
    fun workspace(@RequestParam(name = "tenant", required = false) tenant: String?,
                  @RequestParam(name = "model", required = false) model: String?,
                  @AuthenticationPrincipal user: OidcUser): ResponseEntity<String> {
        val tenantId = tenant ?: settings.tenantId
        val modelId = model ?: settings.modelId
        if (!validId(tenantId) || !validId(modelId)) throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid workspace model.")
        if (registry.find(tenantId, modelId, user.hostedPrincipal()) == null) missing()

        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(html)
            .header("Content-Security-Policy", pageCsp).body("""
                <!doctype html>
                <html lang="en">
                <head>
                  <meta charset="utf-8">
                  <meta name="viewport" content="width=device-width, initial-scale=1">
                  <link rel="icon" href="data:,">
                  <title>Linked.Archi Workspace</title>
                  <script type="module" src="/workspace/launch.js"></script>
                </head>
                <body>
                  <main id="workspace-host" data-tenant="$tenantId" data-model="$modelId"
                    data-build="/workspace/build/${artifacts.buildSha256}/"
                    data-metamodel="/workspace/metamodel/${artifacts.assetSha256}/"
                    data-earlier-metamodels="${earlierAssets.joinToString(" ")}">
                    <p id="status" role="status">Opening Workspace…</p>
                  </main>
                </body>
                </html>
            """.trimIndent())
    }

    @GetMapping("/launch.js")
    fun launch(): ResponseEntity<ByteArray> = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .contentType(javascript).body(launch)

    @GetMapping("/build/{sha256}/{*entry}")
    fun buildFile(@PathVariable sha256: String, @PathVariable entry: String): ResponseEntity<ByteArray> {
        if (sha256 != artifacts.buildSha256) missing()
        val path = entry.removePrefix("/")
        val editor = path == "la-gram-session/index.html"
        val mediaType = if (editor) html else mediaTypes[path.substringAfterLast('.', "")] ?: missing()
        val bytes = artifacts.buildFile(path) ?: missing()
        val response = ResponseEntity.ok().cacheControl(immutable).contentType(mediaType)
            .header("X-Workspace-Version", artifacts.version)
        if (editor) response.header("Content-Security-Policy", editorCsp).header("X-Frame-Options", "SAMEORIGIN")
        else response.header("Content-Security-Policy", pageCsp)
        return response.body(bytes)
    }

    @GetMapping("/metamodel/{sha256}/files.json")
    fun manifest(@PathVariable sha256: String): ResponseEntity<Map<String, Map<String, String>>> {
        if (sha256 != artifacts.assetSha256) missing()
        return ResponseEntity.ok().cacheControl(immutable).contentType(MediaType.APPLICATION_JSON).body(artifacts.assetsManifest)
    }

    @GetMapping("/metamodel/{sha256}/assets/{*entry}")
    fun metamodelFile(@PathVariable sha256: String, @PathVariable entry: String): ResponseEntity<ByteArray> {
        if (sha256 != artifacts.assetSha256) missing()
        val path = entry.removePrefix("/")
        val mediaType = mediaTypes[path.substringAfterLast('.', "")] ?: missing()
        return ResponseEntity.ok().cacheControl(immutable).contentType(mediaType)
            .header("Content-Security-Policy", pageCsp).body(artifacts.assetFile(path) ?: missing())
    }

    @ExceptionHandler(ResponseStatusException::class)
    fun error(failure: ResponseStatusException): ResponseEntity<String> = ResponseEntity.status(failure.statusCode)
        .cacheControl(CacheControl.noStore()).contentType(MediaType.TEXT_PLAIN).body(failure.reason.orEmpty())

    private companion object {
        val log = LoggerFactory.getLogger(HostedWorkspaceDelivery::class.java)
        val id = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        val immutable = CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable()
        val html = MediaType.parseMediaType("text/html; charset=UTF-8")
        val javascript = MediaType.parseMediaType("text/javascript; charset=UTF-8")
        val mediaTypes = mapOf(
            "js" to javascript, "mjs" to javascript, "json" to MediaType.APPLICATION_JSON,
            "css" to MediaType.valueOf("text/css"), "wasm" to MediaType.valueOf("application/wasm"),
            "ttl" to MediaType.valueOf("text/turtle"), "trig" to MediaType.valueOf("application/trig"),
            "svg" to MediaType.valueOf("image/svg+xml"), "ico" to MediaType.valueOf("image/x-icon"),
            "png" to MediaType.IMAGE_PNG, "webp" to MediaType.valueOf("image/webp"),
            "woff2" to MediaType.valueOf("font/woff2"), "txt" to MediaType.TEXT_PLAIN,
        )
        val pageCsp = listOf(
            "default-src 'self'", "script-src 'self' 'wasm-unsafe-eval'", "style-src 'self'",
            "img-src 'self' data: https:", "connect-src 'self'", "object-src 'none'", "base-uri 'none'",
            "frame-ancestors 'none'",
        ).joinToString("; ")
        val editorCsp = pageCsp.replace("frame-ancestors 'none'", "frame-ancestors 'self'")
            .replace("style-src 'self'", "style-src 'self' 'unsafe-inline'")

        fun validId(value: String) = value.matches(id)
        fun missing(): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND)
    }
}
