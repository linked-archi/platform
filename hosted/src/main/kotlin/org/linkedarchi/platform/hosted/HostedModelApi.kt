package org.linkedarchi.platform.hosted

import java.io.IOException
import java.time.Duration
import java.util.concurrent.Semaphore
import org.linkedarchi.platform.editing.EditingFailure
import org.linkedarchi.platform.editing.PublishedModelStore
import org.linkedarchi.platform.editing.PublishedModelVersion
import org.slf4j.LoggerFactory
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException

@RestController
@RequestMapping("/api/v1/tenants/{tenantId}")
internal class HostedModelApi(
    private val registry: HostedModelRegistry,
    private val workspaces: WorkspaceRegistry,
    private val backends: HostedModelBackends,
    private val git: HostedGitBindings,
    private val assetBundles: PublishedAssetBundles,
    private val additions: ModelAdditions,
) {
    private val turtleExportSlots = Semaphore(2)

    /**
     * Lists the workspace's models that the account can read. Each has the names that the model gives itself at the head
     * of `main`, so that a person can tell the models apart (PD-27). `add` says whether the account can add a model
     * (PD-29), and `manage` whether it can turn editing on for a model and remove one (PD-30).
     */
    @GetMapping("/workspaces/{workspaceId}/models")
    fun list(@PathVariable tenantId: String, @PathVariable workspaceId: String, principal: HostedPrincipal): Map<String, Any> {
        val membership = workspaces.find(tenantId, workspaceId, principal) ?: missing()
        val started = System.nanoTime()
        val manage = managesMembers(membership.role) && !principal.isService
        return mapOf("add" to additions.offers(membership.role, principal), "manage" to manage, "models" to registry.list(tenantId, workspaceId, principal).map { binding ->
            buildMap {
                put("id", binding.id)
                put("workspaceId", binding.workspaceId)
                put("modelIri", binding.modelIri)
                // The list is of use without the names, so a slow store holds it up for a few seconds only, and not once
                // for each model.
                if (System.nanoTime() - started < NAMES_TIME.toNanos()) names(tenantId, binding)?.let { put("names", it) }
            }
        })
    }

    /**
     * Returns the model's names. Returns `null` when the account does not read the model graph, which holds them, when the
     * head of `main` does not record them, and when the store cannot be read.
     */
    private fun names(tenantId: String, binding: HostedModelBinding): List<Map<String, String>>? {
        if ("model" !in binding.readRoles) return null
        val store = backends.store(binding.backend) ?: return null
        return try {
            store.names(tenantId, binding.id, binding.modelIri)
        } catch (failure: Exception) {
            logger.warn("Reading a model's names failed ({})", failure.javaClass.simpleName)
            null
        }
    }

    @GetMapping("/models/{modelId}/editing-access")
    fun editingAccess(@PathVariable tenantId: String, @PathVariable modelId: String, principal: HostedPrincipal) =
        withModel(tenantId, modelId, principal) { _, binding ->
            val writable = binding.editingEnabled && backends.codec != null && binding.writeRoles.isNotEmpty()
            val fullRead = binding.readRoles == hostedGraphRoles
            // Git holds the complete model: its controls are offered with the grants the Git requests check.
            val bound = if (git.find(tenantId, modelId) == null) emptyMap() else mapOf("git" to mapOf(
                "deliver" to (binding.editingEnabled && backends.codec != null && binding.canReview && fullRead),
                "submit" to (writable && binding.canDraft && fullRead && binding.writeRoles == hostedGraphRoles)))
            // Shared report definitions are read with the whole model. The flags say whether the account shares
            // definitions, looks after the ones that other accounts shared, and keeps definitions of its own (PD-33).
            val reports = binding.reportDefinitionAccess(principal)
                ?.let { mapOf("reportDefinitions" to mapOf("add" to it.add, "manage" to it.manage, "keep" to it.keep)) }.orEmpty()
            // Searches are read with the whole model too. The flags say whether the account keeps searches of its own,
            // shares them, and changes the ones that other accounts shared (PD-32).
            val searches = binding.searchAccess(principal)
                ?.let { mapOf("searches" to mapOf("add" to it.add, "share" to it.share, "manage" to it.manage)) }.orEmpty()
            // The workspace's metamodel sets are listed for its members. The flags say who publishes one here, and
            // who submits a change that puts this model on one: a set decides how every graph is read and checked.
            val sets = mapOf("assetBundles" to mapOf(
                "publish" to assetBundles.publishes(tenantId, binding.workspaceId, binding.role),
                "adopt" to (assetBundles.offered && writable && binding.canDraft && fullRead && binding.writeRoles == hostedGraphRoles)))
            // A key never administers and never saves directly, whatever its role (PD-23).
            val administers = managesMembers(binding.role) && !principal.isService
            bound + reports + searches + sets + mapOf("propose" to (writable && binding.canDraft),
                "publish" to (writable && binding.canReview && binding.readRoles == hostedGraphRoles),
                "workspaceId" to binding.workspaceId, "reviewPolicy" to binding.reviewPolicy,
                "manageReviewPolicy" to administers,
                "manageMembers" to administers,
                "manageServicePrincipals" to administers,
                "directSave" to (writable && binding.canDraft && binding.readRoles == hostedGraphRoles &&
                    binding.reviewPolicy == "optional" && !principal.isService),
                // Every account that reads the model reads its History, which needs no codec (PD-24).
                "history" to true)
        }

    @GetMapping("/models/{modelId}/branches")
    fun branches(@PathVariable tenantId: String, @PathVariable modelId: String, principal: HostedPrincipal) =
        withModel(tenantId, modelId, principal) { store, _ -> mapOf("branches" to store.branches(tenantId, modelId)) }

    @GetMapping("/models/{modelId}/branches/{branchId}")
    fun branch(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable branchId: String,
               principal: HostedPrincipal) = withModel(tenantId, modelId, principal) { store, _ ->
        store.branches(tenantId, modelId).firstOrNull { it["id"] == branchId } ?: missing()
    }

    @GetMapping("/models/{modelId}/versions/{versionId}")
    fun version(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable versionId: String,
                principal: HostedPrincipal) = publishedVersion(tenantId, modelId, versionId, principal).manifest

    @GetMapping("/models/{modelId}/versions/{versionId}/rdf", produces = ["application/trig"])
    fun rdf(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable versionId: String,
            principal: HostedPrincipal): ResponseEntity<ByteArray> = ResponseEntity.ok()
        .contentType(MediaType.parseMediaType("application/trig; charset=UTF-8"))
        .body(publishedVersion(tenantId, modelId, versionId, principal).trig.toByteArray(Charsets.UTF_8))

    /**
     * The index of the metamodel bundle a version pins beside the bundled assets, byte for byte: the pin covers
     * these bytes, and the tool that opens the version computes it again. Whoever reads the version reads its metamodel.
     */
    @GetMapping("/models/{modelId}/versions/{versionId}/asset-bundle", produces = ["application/json"])
    fun assetBundle(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable versionId: String,
                    principal: HostedPrincipal): ResponseEntity<ByteArray> =
        withBundle(tenantId, modelId, versionId, principal) { bundleId ->
            ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(backends.bundles.index(bundleId))
        }

    /** One document of that bundle, named by the SHA-256 its index gives it. */
    @GetMapping("/models/{modelId}/versions/{versionId}/asset-bundle/documents/{sha256}")
    fun assetDocument(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable versionId: String,
                      @PathVariable sha256: String, principal: HostedPrincipal): ResponseEntity<ByteArray> =
        withBundle(tenantId, modelId, versionId, principal) { bundleId ->
            val document = backends.bundles.document(bundleId, sha256) ?: missing()
            ResponseEntity.ok().contentType(rdfType(document.path)).body(document.bytes)
        }

    @GetMapping("/models/{modelId}/versions/{versionId}/turtle", produces = ["text/turtle"])
    fun turtle(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable versionId: String,
               principal: HostedPrincipal): ResponseEntity<ByteArray> =
        withModel(tenantId, modelId, principal) { store, binding ->
            requireCompleteScope(binding)
            val codec = backends.codec ?: throw unavailable()
            if (!turtleExportSlots.tryAcquire())
                throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Turtle export is busy. Retry shortly.")
            try {
                val rdf = store.turtle(tenantId, modelId, versionId, codec) ?: missing()
                ResponseEntity.ok().contentType(MediaType.parseMediaType("text/turtle; charset=UTF-8"))
                    .body(rdf.toByteArray(Charsets.UTF_8))
            } finally {
                turtleExportSlots.release()
            }
        }

    @GetMapping("/models/{modelId}/versions/{versionId}/storage-manifest")
    fun storageManifest(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable versionId: String,
                        principal: HostedPrincipal) = withModel(tenantId, modelId, principal) { store, binding ->
        if (binding.role != "administrator")
            throw ResponseStatusException(HttpStatus.FORBIDDEN, "Storage manifests require a workspace administrator.")
        requireCompleteScope(binding)
        store.storageManifest(tenantId, modelId, versionId) ?: missing()
    }

    @ExceptionHandler(ResponseStatusException::class)
    fun response(failure: ResponseStatusException): ResponseEntity<Map<String, String>> {
        val code = when (failure.statusCode.value()) {
            401 -> "unauthenticated"
            403 -> "forbidden"
            404 -> "not_found"
            else -> "unavailable"
        }
        return ResponseEntity.status(failure.statusCode).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("code" to code, "message" to (failure.reason ?: code)))
    }

    private fun publishedVersion(tenantId: String, modelId: String, versionId: String, principal: HostedPrincipal): PublishedModelVersion =
        withModel(tenantId, modelId, principal) { store, binding -> store.version(tenantId, modelId, versionId, binding.readRoles) ?: missing() }

    private fun <T> withBundle(tenantId: String, modelId: String, versionId: String, principal: HostedPrincipal, read: (String) -> T): T {
        val pin = publishedVersion(tenantId, modelId, versionId, principal).manifest.getValue("assetBundle") as Map<*, *>
        val bundleId = pin["id"] as String
        // A version on the bundled assets alone has no bundle of its own.
        if (bundleId == BUNDLED_ASSETS) missing()
        return try {
            // A set the workspace published is kept in the database: its files are put back when the directory lacks them.
            backends.published.restore(bundleId)
            read(bundleId)
        } catch (failure: IOException) {
            logger.warn("Metamodel bundle read failed ({})", failure.javaClass.simpleName)
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The metamodel bundle of this version is unavailable.")
        }
    }

    private fun <T> withModel(tenantId: String, modelId: String, principal: HostedPrincipal,
                              read: (PublishedModelStore, HostedModelBinding) -> T): T {
        val binding = registry.find(tenantId, modelId, principal) ?: missing()
        val store = backends.store(binding.backend) ?: throw unavailable()
        return try {
            if (store.modelIri(tenantId, modelId) != binding.modelIri) throw unavailable()
            read(store, binding)
        } catch (failure: ResponseStatusException) {
            throw failure
        } catch (failure: EditingFailure) {
            // A model that is too large to export, or a codec that is busy: the message says which.
            if (failure.code !in setOf("model_too_large", "unavailable")) throw unavailable(failure)
            throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, failure.message)
        } catch (failure: Exception) {
            throw unavailable(failure)
        }
    }

    private fun unavailable(failure: Exception): ResponseStatusException {
        logger.warn("Published model read failed ({})", failure.javaClass.simpleName)
        return unavailable()
    }

    private companion object {
        const val BUNDLED_ASSETS = "la-gram-bundled"

        /** Time that a list of models spends on reading their names. The models after that are listed without names. */
        val NAMES_TIME: Duration = Duration.ofSeconds(3)
        val logger = LoggerFactory.getLogger(HostedModelApi::class.java)
        fun rdfType(path: String): MediaType = MediaType.parseMediaType(when (path.substringAfterLast('.').lowercase()) {
            "trig" -> "application/trig"
            "nt" -> "application/n-triples"
            "nq" -> "application/n-quads"
            else -> "text/turtle"
        } + "; charset=UTF-8")
        fun requireCompleteScope(binding: HostedModelBinding) {
            if (binding.readRoles != hostedGraphRoles)
                throw ResponseStatusException(HttpStatus.FORBIDDEN, "This representation requires read access to all model graphs.")
        }
        fun missing(): Nothing = throw ResponseStatusException(HttpStatus.NOT_FOUND, "The requested resource was not found.")
        fun unavailable() = ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "The model storage is unavailable.")
    }
}
