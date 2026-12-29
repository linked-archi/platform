package org.linkedarchi.platform.editing

import java.io.StringWriter
import java.nio.file.Path
import java.util.UUID
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.Rio
import org.eclipse.rdf4j.rio.helpers.BasicWriterSettings

data class PublishedModelVersion(val manifest: Map<String, Any>, val trig: String)

/**
 * [adopted] is the identifier of the metamodel set the publication put the model on, when it adopted one.
 * [bundledAssets] and [previousBundledAssets] are those of the publication (see [PublishedModelPublication]).
 */
data class PublishedModelReceipt(val branchId: String, val versionId: String, val adopted: String? = null,
                                 val bundledAssets: String? = null, val previousBundledAssets: String? = null) {
    /** What the audit record of the publication says of the assets the version pins. */
    val assetDetails: Map<String, String> get() = publicationAssetDetails(adopted, bundledAssets, previousBundledAssets)
}

/** What the store has under the identifier of an added model: the model it stored now, the same one from before, or another. */
enum class AddedModel { STORED, SAME, ANOTHER }

/** Access to published model artifacts for server callers that already checked workspace and graph authorization. */
class PublishedModelStore private constructor(private val store: EditingStore) : AutoCloseable {
    fun modelIri(tenantId: String, modelId: String): String? = store.model(ModelKey(tenantId, modelId))?.modelIri

    fun branches(tenantId: String, modelId: String): List<Map<String, Any>> {
        val key = ModelKey(tenantId, modelId)
        return store.branches(key).map { it.json(key) }
    }

    /**
     * Returns the names that the model has at the head of its branch `main`, each with its `value` and, when it has one,
     * its `language`, without reading any RDF (PD-27). Returns `null` when that version does not record them, and when
     * the model that the store has under this identifier is not [modelIri]. The names are statements of the model graph,
     * so the caller gives them only to those who read that graph.
     */
    fun names(tenantId: String, modelId: String, modelIri: String): List<Map<String, String>>? =
        store.modelNames(ModelKey(tenantId, modelId), modelIri, "main")?.map(ModelName::json)

    fun version(tenantId: String, modelId: String, versionId: String,
                readRoles: Set<String> = graphRoles.toSet()): PublishedModelVersion? {
        require(readRoles.all { it in graphRoles }) { "Invalid model graph role." }
        if (!editingId.matches(versionId) || readRoles.isEmpty()) return null
        val key = ModelKey(tenantId, modelId)
        val definition = store.model(key) ?: return null
        val version = store.version(key, versionId) ?: return null
        return scopedVersion(key, definition, version, readRoles)
    }

    /** Match a server audit attempt to the immutable record of a committed review publication. */
    fun publicationReceipt(tenantId: String, modelId: String, reviewId: String, operationId: UUID,
                           reviewerId: String): PublishedModelReceipt? {
        val versionId = "version-$reviewId"
        if (!editingId.matches(reviewId) || !editingId.matches(versionId) || !editingId.matches(reviewerId)) return null
        val key = ModelKey(tenantId, modelId)
        val version = store.version(key, versionId) ?: return null
        if (version.id != versionId || version.publicationOperationId != operationId || version.reviewerId != reviewerId) return null
        val review = store.review(key, reviewId) ?: return null
        if (review.id != reviewId || review.state != "ready" || version.trig != review.candidate ||
            version.parents != listOfNotNull(review.targetVersion, review.sourceVersion)) return null
        val definition = store.model(key) ?: return null
        val target = store.version(key, review.targetVersion) ?: return null
        val (bundled, previous) = bundledAssetsChange(definition, target, version, review.assetBundle != null)
        return PublishedModelReceipt(review.branchId, versionId, review.assetBundle?.id, bundled, previous)
    }

    /**
     * The hosted caller supplies authority after checking the live workspace binding and graph grants.
     * [authorNames] answers the name of a review's author by the author's id, or `null` when the caller knows no
     * name. Every review that the editor returns carries that name.
     */
    fun editor(tenantId: String, modelId: String, actorId: String, readRoles: Set<String>, writeRoles: Set<String>,
               canEdit: Boolean, canPublish: Boolean, selfPublish: Boolean, codec: CanonicalModelCodec?,
               git: HostedGitBinding? = null, sourceBranchId: String? = null,
               canRefreshSource: Boolean = false, optionalReview: Boolean = false,
               revisions: (String) -> SetRevision? = { null },
               authorNames: (String) -> String? = { null }): PublishedModelEditor {
        val key = ModelKey(tenantId, modelId)
        require(editingId.matches(actorId) && readRoles.all { it in graphRoles } && readRoles.containsAll(writeRoles)) {
            "Invalid hosted editing authority."
        }
        require((sourceBranchId == null || editingId.matches(sourceBranchId)) && (!canRefreshSource || canEdit)) {
            "Invalid hosted source refresh authority."
        }
        val privileges = buildSet {
            if (canEdit) add("edit")
            if (canPublish) add("publish")
            if (git != null && canEdit) add("ingest")
            if (git != null && canPublish) add("export")
            if (canRefreshSource) add("refresh-source")
        }
        val actor = Editor(actorId, tenantId, privileges, readRoles.toSet(), writeRoles.toSet(), WorkspaceReview(selfPublish, sourceBranchId, optionalReview))
        return PublishedModelEditor(EditingService(store, EditingRdf(null, codec), revisions = revisions,
            authorNames = authorNames), key, actor, git)
    }

    fun storageManifest(tenantId: String, modelId: String, versionId: String): Map<String, Any>? {
        if (!editingId.matches(versionId)) return null
        val key = ModelKey(tenantId, modelId)
        val definition = store.model(key) ?: return null
        val version = store.version(key, versionId) ?: return null
        check(definition.graphs.keys == graphRoles.toSet()) { "Published model does not have the four editing graph roles" }
        val contexts = (store as? Rdf4jEditingStore)?.storedGraphContexts(key, versionId, definition.graphs.keys)
        val byGraph = readModelTriG(version.trig, definition.graphs.values).groupBy { it.context?.stringValue() }
        val graphs = graphRoles.map { role ->
            val logicalIri = definition.graphs.getValue(role)
            buildMap {
                put("role", role)
                put("logicalIri", logicalIri)
                put("sha256", graphDigest(byGraph[logicalIri].orEmpty()))
                contexts?.getValue(role)?.let { put("context", it) }
            }
        }
        return buildMap {
            put("schemaVersion", "linked-archi.model-version-manifest/v1")
            put("modelIri", definition.modelIri)
            put("modelId", key.modelId)
            put("versionId", version.id)
            put("backend", if (contexts == null) "git" else "rdf4j")
            put("rdfSha256", sha256(version.trig))
            put("assetBundle", version.pinnedAssets(definition).json())
            version.bundledAssetsSha256?.let { put("bundledAssetsSha256", it) }
            put("graphs", graphs)
        }
    }

    /** Programmatic seed for a trusted administrator or a qualification fixture. */
    fun provisionCanonicalTriG(tenantId: String, modelId: String, modelIri: String, trig: String, cli: Path): Map<String, Any> {
        val key = ModelKey(tenantId, modelId)
        val admin = Editor("registry-provisioner", tenantId, setOf("provision"), graphRoles.toSet(), emptySet())
        val service = EditingService(store, EditingRdf(cli))
        return service.bootstrap(key, admin, modelIri, trig, sha256(trig), gitSeed = null).json(key)
    }

    /** Normalize and validate an operator-supplied seed with its exact metamodel assets before storing it. */
    fun provisionNormalized(tenantId: String, modelId: String, input: String, format: String, codec: CanonicalModelCodec,
                            bundleId: String, expectedBundleSha256: String? = null): Map<String, Any> {
        val key = ModelKey(tenantId, modelId)
        val normalized = codec.convert(input, format, "trig", bundleId, expectedBundleSha256, validate = true)
        verifyModel(normalized.rdf, normalized.definition)
        return provisionModelSeed(store, key, normalized.definition, normalized.rdf, bundledAssets = normalized.bundledAssets,
            names = normalized.names).json(key)
    }

    /**
     * Stores a [checked] model as the first version of the new model [modelId]. When the store has a model under this
     * identifier already, nothing is changed, and the answer says whether it is the same one: a model whose branch
     * `main` is still at its first version, with the same content on the same metamodel assets.
     */
    fun add(tenantId: String, modelId: String, checked: CheckedModel): AddedModel {
        require(!checked.blocked) { "A model that breaks a rule of its metamodel is not stored." }
        val key = ModelKey(tenantId, modelId)
        return try {
            provisionModelSeed(store, key, checked.definition, checked.rdf, bundledAssets = checked.bundledAssets, names = checked.modelNames)
            AddedModel.STORED
        } catch (failure: EditingFailure) {
            if (failure.code != "branch_exists") throw failure
            if (holds(tenantId, modelId, checked)) AddedModel.SAME else AddedModel.ANOTHER
        }
    }

    /** Whether the store has the [checked] model under [modelId], and nothing was published to it since it was added. */
    fun holds(tenantId: String, modelId: String, checked: CheckedModel): Boolean {
        val key = ModelKey(tenantId, modelId)
        if (store.model(key) != checked.definition) return false
        val head = store.branches(key).firstOrNull { it.name == "main" }?.headVersion ?: return false
        return store.version(key, head)?.let { it.parents.isEmpty() && it.trig == checked.rdf } == true
    }

    /**
     * Export the complete immutable version using the asset pin recorded when that version was stored. A version
     * pinned to an earlier bundled set is exported with the installed one.
     */
    fun turtle(tenantId: String, modelId: String, versionId: String, codec: CanonicalModelCodec): String? {
        if (!editingId.matches(versionId)) return null
        val key = ModelKey(tenantId, modelId)
        val definition = store.model(key) ?: return null
        val version = store.version(key, versionId) ?: return null
        val pin = version.pinnedAssets(definition)
        val exported = codec.convert(version.trig, "trig", "turtle", pin.id, pin.sha256, validate = false)
        check(exported.definition.copy(assetBundle = pin) == definition.copy(assetBundle = pin)) { "Canonical export changed the stored model identity or graph IRIs." }
        return exported.rdf
    }

    override fun close() = store.close()

    companion object {
        fun git(root: Path): PublishedModelStore = PublishedModelStore(GitEditingStore(root))
        fun rdf4j(server: String, repository: String): PublishedModelStore = PublishedModelStore(Rdf4jEditingStore(server, repository))

        private fun graphDigest(quads: List<Statement>): String {
            if (quads.isEmpty()) return sha256("")
            val nquads = StringWriter()
            val writer = Rio.createWriter(RDFFormat.NQUADS, nquads)
            // Hash the sorted quad lines, excluding the optional RDF 1.2 version directive.
            writer.writerConfig.set(BasicWriterSettings.ANNOUNCE_RDF12_VERSION, false)
            Rio.write(quads, writer)
            return sha256(nquads.toString().lineSequence().filter(String::isNotEmpty).sorted().joinToString("\n", postfix = "\n"))
        }
    }
}

internal fun scopedVersion(key: ModelKey, definition: ModelDefinition, version: Version, readRoles: Set<String>): PublishedModelVersion {
    val visible = definition.graphs.filterKeys { it in readRoles }
    val trig = if (visible == definition.graphs) version.trig
        else scopedModelTriG(version.trig, definition, visible.values)
    return PublishedModelVersion(versionManifest(key, definition, version, visible, trig), trig)
}

internal fun scopedModelTriG(trig: String, definition: ModelDefinition, graphs: Collection<String>): String =
    writeModelTriG(readModelTriG(trig, definition.graphs.values).filter { it.context?.stringValue() in graphs })
