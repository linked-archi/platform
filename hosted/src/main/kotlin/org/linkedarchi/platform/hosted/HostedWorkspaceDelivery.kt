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
    /** An integrator's folder: the page loads its `extension.css` and `extension.js` with the Workspace. */
    val extensionDirectory: Path? = null,
)

@RestController
@RequestMapping("/workspace")
@ConditionalOnProperty(prefix = "linked-archi.workspace-delivery", name = ["archive"])
@EnableConfigurationProperties(WorkspaceDeliverySettings::class)
internal class HostedWorkspaceDelivery(private val settings: WorkspaceDeliverySettings, private val registry: HostedModelRegistry,
                                       private val accounts: Accounts, backends: HostedModelBackends,
                                       private val signOut: HostedSignOut) {
    init {
        require(validId(settings.tenantId) && validId(settings.modelId)) { "Invalid Workspace landing model." }
    }

    private val artifacts = WorkspaceDeliveryArtifacts(settings.archive, settings.sha256, settings.metamodelAssets, settings.metamodelSha256)
    private val launch = resource("launch.js")
    private val pageStyles = resource("page.css")
    private val extension = settings.extensionDirectory?.let(::WorkspaceExtensionFolder)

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
                  @AuthenticationPrincipal user: OidcUser?): ResponseEntity<String> {
        val principal = user.signedIn().hostedPrincipal()
        val tenantId = tenant ?: settings.tenantId
        if (!validId(tenantId) || (model != null && !validId(model)))
            throw ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid workspace model.")
        // An address without a model opens the model that the account chose (PD-31), and otherwise the installation's
        // landing model. An account that cannot read either gets the first model that it can read, instead of a page that
        // says nothing was found (PD-27).
        val binding = (if (model != null) registry.find(tenantId, model, principal)
            else accounts.firstModel(tenantId, principal)?.let { registry.find(tenantId, it, principal) }
                ?: registry.find(tenantId, settings.modelId, principal) ?: registry.first(tenantId, principal)) ?: missing()

        // The integrator's stylesheet and module, when the folder has them at this request (WorkspaceExtensionFolder).
        val extensionStyles = if (extension?.has(EXTENSION_STYLES) == true)
            "\n  <link rel=\"stylesheet\" href=\"$EXTENSION_PATH$EXTENSION_STYLES\">" else ""
        val extensionModule = if (extension?.has(EXTENSION_MODULE) == true)
            "\n    data-extension=\"$EXTENSION_PATH$EXTENSION_MODULE\"" else ""
        // The Workspace has a main region of its own, so the element's holder is a plain block.
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).contentType(html)
            .header("Content-Security-Policy", pageCsp).body("""
                |<!doctype html>
                |<html lang="en">
                |<head>
                |  <meta charset="utf-8">
                |  <meta name="viewport" content="width=device-width, initial-scale=1">
                |  <link rel="icon" href="data:,">
                |  <title>Linked.Archi Workspace</title>
                |  <link rel="stylesheet" href="/workspace/page.css">$extensionStyles
                |  <script type="module" src="/workspace/launch.js"></script>
                |</head>
                |<body>
                |  <div id="workspace-host" data-tenant="$tenantId" data-model="${binding.id}"
                |    data-build="${buildPath()}"
                |    data-metamodel="${metamodelPath()}"
                |    data-earlier-metamodels="${earlierAssets.joinToString(" ")}"
                |    data-after-sign-out="${signOut.afterSignOut}"$extensionModule>
                |    <p id="status" role="status">Opening Workspace…</p>
                |  </div>
                |</body>
                |</html>
            """.trimMargin())
    }

    /**
     * Where this installation's Workspace build and metamodel set are, for a page of an integrator's own that embeds
     * the Workspace. Answered without a session, as the files it names are.
     */
    @GetMapping("/delivery.json")
    fun delivery(): ResponseEntity<Map<String, Any>> = ResponseEntity.ok().cacheControl(CacheControl.noCache())
        .contentType(MediaType.APPLICATION_JSON).body(mapOf(
            "version" to artifacts.version,
            "build" to buildPath(),
            "metamodel" to metamodelPath(),
            "earlierMetamodels" to earlierAssets,
        ))

    @GetMapping("/page.css")
    fun pageStyles(): ResponseEntity<ByteArray> = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .contentType(css).body(pageStyles)

    @GetMapping("/extension/{*entry}")
    fun extensionFile(@PathVariable entry: String): ResponseEntity<ByteArray> {
        val folder = extension ?: missing()
        val path = entry.removePrefix("/")
        val mediaType = mediaTypes[path.substringAfterLast('.', "")] ?: missing()
        // Read again at each request: the folder is the integrator's to change, and the page shows a change on reload.
        return ResponseEntity.ok().cacheControl(CacheControl.noCache()).contentType(mediaType)
            .header("Content-Security-Policy", pageCsp).body(folder.read(path) ?: missing())
    }

    private fun buildPath() = "/workspace/build/${artifacts.buildSha256}/"
    private fun metamodelPath() = "/workspace/metamodel/${artifacts.assetSha256}/"

    @GetMapping("/launch.js")
    fun launch(): ResponseEntity<ByteArray> = ResponseEntity.ok().cacheControl(CacheControl.noStore())
        .contentType(javascript).body(launch)

    @GetMapping("/build/{sha256}/{*entry}")
    fun buildFile(@PathVariable sha256: String, @PathVariable entry: String): ResponseEntity<ByteArray> {
        if (sha256 != artifacts.buildSha256) missing()
        val path = entry.removePrefix("/")
        // A page the Workspace frames is HTML under a policy of its own, which lets only this origin frame it.
        val framed = framedPages[path]
        val mediaType = if (framed != null) html else buildMediaTypes[path.substringAfterLast('.', "")] ?: missing()
        val bytes = artifacts.buildFile(path) ?: missing()
        val response = ResponseEntity.ok().cacheControl(immutable).contentType(mediaType)
            .header("X-Workspace-Version", artifacts.version)
        if (framed != null) response.header("Content-Security-Policy", framed).header("X-Frame-Options", "SAMEORIGIN")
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

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.getResourceAsStream("/workspace-delivery/$name")).use { it.readAllBytes() }

    private companion object {
        val log = LoggerFactory.getLogger(HostedWorkspaceDelivery::class.java)
        const val EXTENSION_PATH = "/workspace/extension/"
        const val EXTENSION_STYLES = "extension.css"
        const val EXTENSION_MODULE = "extension.js"
        val id = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        val immutable = CacheControl.maxAge(Duration.ofDays(365)).cachePublic().immutable()
        val html = MediaType.parseMediaType("text/html; charset=UTF-8")
        val javascript = MediaType.parseMediaType("text/javascript; charset=UTF-8")
        val css = MediaType.parseMediaType("text/css; charset=UTF-8")
        // The licence texts in the build hold characters such as "©", which a browser shows wrongly when the type
        // does not name the character set.
        val text = MediaType.parseMediaType("text/plain; charset=UTF-8")
        val mediaTypes = mapOf(
            "js" to javascript, "mjs" to javascript, "json" to MediaType.APPLICATION_JSON,
            "css" to MediaType.valueOf("text/css"), "wasm" to MediaType.valueOf("application/wasm"),
            "ttl" to MediaType.valueOf("text/turtle"), "trig" to MediaType.valueOf("application/trig"),
            "svg" to MediaType.valueOf("image/svg+xml"), "ico" to MediaType.valueOf("image/x-icon"),
            "png" to MediaType.IMAGE_PNG, "webp" to MediaType.valueOf("image/webp"),
            "woff2" to MediaType.valueOf("font/woff2"), "txt" to text,
        )
        // The build also holds the licence and notices of the Metamodel Studio's page: its N3 bundle carries none of
        // its own, so they are answered beside it, as text (PD-21).
        val buildMediaTypes = mediaTypes + mapOf("" to text, "md" to text)
        val pageCsp = listOf(
            "default-src 'self'", "script-src 'self' 'wasm-unsafe-eval'", "style-src 'self'",
            "img-src 'self' data: https:", "connect-src 'self'", "object-src 'none'", "base-uri 'none'",
            "frame-ancestors 'none'",
        ).joinToString("; ")
        val editorCsp = pageCsp.replace("frame-ancestors 'none'", "frame-ancestors 'self'")
            .replace("style-src 'self'", "style-src 'self' 'unsafe-inline'")
        // The Metamodel Studio's page needs no inline script or style and no WebAssembly, and loads only its own files
        // (PD-21): the policy the Workspace's host guide gives for it.
        val studioCsp = listOf(
            "default-src 'self'", "script-src 'self'", "style-src 'self'", "img-src 'self' data:", "connect-src 'self'",
            "object-src 'none'", "base-uri 'none'", "frame-ancestors 'self'",
        ).joinToString("; ")
        val framedPages = mapOf("la-gram-session/index.html" to editorCsp, "metamodel-studio/index.html" to studioCsp)

        fun validId(value: String) = value.matches(id)
        fun missing(): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND)
    }
}
