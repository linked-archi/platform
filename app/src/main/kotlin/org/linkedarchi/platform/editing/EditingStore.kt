package org.linkedarchi.platform.editing

import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID
import org.linkedarchi.platform.Json
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

class EditingFailure(val status: Int, val code: String, message: String) : RuntimeException(message)

internal val editingId = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
internal val sha256Pattern = Regex("[a-f0-9]{64}")
internal val gitObjectId = Regex("(?:[a-f0-9]{40}|[a-f0-9]{64})")
internal val sourceRevisionId = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
internal val graphRoles = listOf("model", "semantic", "views", "provenance")

internal fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
internal fun sha256(text: String): String = sha256(text.toByteArray(UTF_8))

internal data class ModelKey(val tenantId: String, val modelId: String) {
    init { require(editingId.matches(tenantId) && editingId.matches(modelId)) }
}

/** The assets every installation of the kernel has: a model on them alone pins no set of its own. */
internal const val BUNDLED_ASSETS_ID = "la-gram-bundled"

internal data class AssetBundle(val id: String, val sha256: String) {
    fun json() = mapOf("id" to id, "sha256" to sha256)
}

internal data class ModelDefinition(val modelIri: String, val assetBundle: AssetBundle, val graphs: Map<String, String>)

internal data class Branch(val id: String, val name: String, val headVersion: String) {
    fun json(model: ModelKey) = mapOf("id" to id, "name" to name, "modelId" to model.modelId, "headVersion" to headVersion)
}

internal data class SourceRefresh(val revision: String, val sha256: String) {
    init { require(sourceRevisionId.matches(revision) && sha256Pattern.matches(sha256)) }

    fun json() = mapOf("revision" to revision, "sha256" to sha256)
}

internal data class Version(
    val id: String, val parents: List<String>, val trig: String, val gitCommit: String? = null,
    val reviewerId: String? = null, val assetBundle: AssetBundle? = null,
    val sourceRefresh: SourceRefresh? = null,
    val publicationOperationId: UUID? = null,
    /** For a version on a set of its own: the bundled set of the kernel that validated it, by its SHA-256. */
    val bundledAssetsSha256: String? = null,
) {
    fun pinnedAssets(definition: ModelDefinition): AssetBundle = assetBundle ?: definition.assetBundle

    /**
     * The bundled set that validated this version: its pin when it is on the bundled assets alone, the set
     * recorded beside its pin otherwise. A version stored before that was recorded has none.
     */
    fun bundledAssets(definition: ModelDefinition): String? =
        pinnedAssets(definition).let { if (it.id == BUNDLED_ASSETS_ID) it.sha256 else bundledAssetsSha256 }
}

internal fun versionManifest(
    key: ModelKey, definition: ModelDefinition, version: Version,
    visible: Map<String, String> = definition.graphs, trig: String = version.trig,
): Map<String, Any> = buildMap {
    val complete = visible == definition.graphs
    put("id", version.id)
    put("modelId", key.modelId)
    put("modelIri", definition.modelIri)
    put("parents", version.parents)
    put("assetBundle", version.pinnedAssets(definition).json())
    version.bundledAssetsSha256?.let { put("bundledAssetsSha256", it) }
    put("graphs", visible.map { (role, graph) -> mapOf("role" to role, "iri" to graph) })
    put("sha256", sha256(trig))
    put("complete", complete)
    version.gitCommit?.takeIf { complete }?.let { put("gitCommit", it) }
    version.sourceRefresh?.takeIf { complete }?.let { put("sourceRefresh", it.json()) }
}

/**
 * What the record of a publication says of the bundled set: the set [published] records, where the publication
 * adopted a set or the bundled set differs from that of [target], the version it follows; and then that earlier
 * one too.
 */
internal fun bundledAssetsChange(definition: ModelDefinition, target: Version, published: Version,
                                 adopted: Boolean): Pair<String?, String?> {
    val now = published.bundledAssets(definition)
    val before = target.bundledAssets(definition)
    val changed = now != null && before != null && now != before
    return now.takeIf { changed || adopted } to before.takeIf { changed }
}

internal data class MergeResolutionGroup(val id: String, val conflictIndexes: List<Int>, val target: List<String>, val source: List<String>) {
    fun json() = mapOf("id" to id, "conflictIndexes" to conflictIndexes, "target" to target, "source" to source)
}

internal data class ReviewResolution(val sourceBranchId: String, val sourceHeadVersion: String,
                                    val groups: List<MergeResolutionGroup>) {
    fun json() = mapOf("sourceBranchId" to sourceBranchId, "sourceHeadVersion" to sourceHeadVersion,
        "groups" to groups.map { it.json() })
}

internal data class ReviewSummary(
    val id: String, val branchId: String, val targetVersion: String, val state: String,
    val authorId: String, val origin: String, val createdAt: Instant?, val message: String?,
) {
    /**
     * Returns the summary's fields for an answer, with [authorName] when the caller knows the author's name. The hosted
     * service knows the names of its programs.
     */
    fun json(authorName: String? = null): Map<String, Any> = buildMap {
        put("id", id)
        put("branchId", branchId)
        put("targetVersion", targetVersion)
        put("state", state)
        put("authorId", authorId)
        authorName?.let { put("authorName", it) }
        put("origin", origin)
        createdAt?.let { put("createdAt", it.toString()) }
        message?.let { put("message", it) }
    }
}

internal data class Review(
    val id: String, val branchId: String, val baseVersion: String, val targetVersion: String, val sourceVersion: String?,
    val state: String, val authorId: String, val origin: String, val candidate: String?, val gitCommit: String? = null,
    val conflicts: List<Map<String, String>> = emptyList(), val findings: List<Map<String, String>> = emptyList(),
    val resolution: ReviewResolution? = null, val resolvedFrom: String? = null,
    val sourceRefresh: SourceRefresh? = null, val createdAt: Instant? = Instant.now(), val message: String? = null,
    /** The metamodel set this change puts the model on: the version published from it pins the set. */
    val assetBundle: AssetBundle? = null,
    /**
     * The bundled set of the kernel that validated the candidate, by its SHA-256. The version published from
     * this review records it: as its pin when the model is on the bundled assets alone, beside the pin of its set
     * otherwise. A review made before this was recorded has none, and its version keeps the pin of its target.
     */
    val bundledAssetsSha256: String? = null,
) {
    fun summary() = ReviewSummary(id, branchId, targetVersion, state, authorId, origin, createdAt, message)

    /** Returns the review's fields for an answer, with [authorName] as [ReviewSummary.json] has it. */
    fun json(model: ModelKey, authorName: String? = null): Map<String, Any> = buildMap {
        putAll(summary().json(authorName))
        put("modelId", model.modelId)
        put("baseVersion", baseVersion)
        sourceVersion?.let { put("sourceVersion", it) }
        candidate?.let { put("candidateSha256", sha256(it)) }
        if (conflicts.isNotEmpty()) put("conflicts", conflicts)
        if (findings.isNotEmpty()) put("findings", findings)
        resolution?.takeIf { it.groups.isNotEmpty() }?.let { put("resolution", it.json()) }
        resolvedFrom?.let { put("resolvedFrom", it) }
        sourceRefresh?.let { put("sourceRefresh", it.json()) }
        assetBundle?.let { put("assetBundle", it.json()) }
    }
}

/** Successful publication makes the version and new branch head visible together. */
internal interface EditingStore : AutoCloseable {
    fun model(key: ModelKey): ModelDefinition?
    fun provision(key: ModelKey, definition: ModelDefinition, main: Branch, seed: Version): Boolean
    fun branches(key: ModelKey): List<Branch>
    fun version(key: ModelKey, id: String): Version?
    fun createBranch(key: ModelKey, branch: Branch): Boolean
    fun reviewSummaries(key: ModelKey, branchId: String): List<ReviewSummary>
    fun review(key: ModelKey, id: String): Review?
    fun saveReview(key: ModelKey, review: Review)
    fun publish(key: ModelKey, branchId: String, expectedHead: String, version: Version): Boolean
    override fun close() {}
}

internal object EditingRecords {
    private val reader = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build()

    fun parse(text: String): JsonNode = reader.readTree(text).also { require(it.isObject) }
    fun encodeModel(model: ModelDefinition): String = Json.encode(mapOf(
        "modelIri" to model.modelIri, "assetBundle" to model.assetBundle.json(), "graphs" to model.graphs,
    ))
    fun decodeModel(text: String): ModelDefinition = parse(text).let {
        ModelDefinition(it.text("modelIri"), asset(it.path("assetBundle")), stringMap(it.path("graphs")))
    }
    fun encodeVersion(version: Version): String = Json.encode(buildMap {
        put("id", version.id)
        put("parents", version.parents)
        put("gitCommit", version.gitCommit)
        put("reviewerId", version.reviewerId)
        put("assetBundle", version.assetBundle?.json())
        put("sourceRefresh", version.sourceRefresh?.json())
        version.publicationOperationId?.let { put("publicationOperationId", it.toString()) }
        version.bundledAssetsSha256?.let { put("bundledAssetsSha256", it) }
    })
    fun decodeVersion(text: String, trig: String): Version = parse(text).let {
        Version(it.text("id"), strings(it.path("parents")), trig, it.optionalText("gitCommit"), it.optionalText("reviewerId"),
            if (it.hasNonNull("assetBundle")) asset(it.path("assetBundle")) else null, sourceRefresh(it),
            it.optionalText("publicationOperationId")?.let(UUID::fromString), bundled(it))
    }
    fun encodeBranch(branch: Branch): String = Json.encode(mapOf(
        "id" to branch.id, "name" to branch.name, "headVersion" to branch.headVersion,
    ))
    fun decodeBranch(text: String): Branch = parse(text).let {
        Branch(it.text("id"), it.text("name"), it.text("headVersion"))
    }
    fun encodeReviewSummary(review: Review): String = Json.encode(review.summary().json())
    /** Reads both the compact listing record and older complete review records. */
    fun decodeReviewSummary(text: String): ReviewSummary = parse(text).let {
        ReviewSummary(it.text("id"), it.text("branchId"), it.text("targetVersion"), it.text("state"),
            it.text("authorId"), it.text("origin"), it.optionalText("createdAt")?.let(Instant::parse), it.optionalText("message"))
    }
    fun encodeReview(review: Review): String = Json.encode(review.summary().json() + mapOf(
        "baseVersion" to review.baseVersion, "sourceVersion" to review.sourceVersion, "candidate" to review.candidate,
        "gitCommit" to review.gitCommit, "conflicts" to review.conflicts, "findings" to review.findings,
        "resolution" to review.resolution?.json(), "resolvedFrom" to review.resolvedFrom, "sourceRefresh" to review.sourceRefresh?.json(),
        "assetBundle" to review.assetBundle?.json(), "bundledAssetsSha256" to review.bundledAssetsSha256,
    ))
    fun decodeReview(text: String): Review = parse(text).let {
        Review(it.text("id"), it.text("branchId"), it.text("baseVersion"), it.text("targetVersion"),
            it.optionalText("sourceVersion"), it.text("state"), it.text("authorId"), it.text("origin"),
            it.optionalText("candidate"), it.optionalText("gitCommit"),
            it.path("conflicts").values().map(::stringMap), it.path("findings").values().map(::stringMap),
            if (it.hasNonNull("resolution")) reviewResolution(it.path("resolution")) else null, it.optionalText("resolvedFrom"),
            sourceRefresh(it), it.optionalText("createdAt")?.let(Instant::parse), it.optionalText("message"),
            if (it.hasNonNull("assetBundle")) asset(it.path("assetBundle")) else null, bundled(it))
    }
    private fun bundled(node: JsonNode): String? =
        node.optionalText("bundledAssetsSha256")?.also { require(sha256Pattern.matches(it)) }
    private fun sourceRefresh(node: JsonNode): SourceRefresh? =
        if (node.hasNonNull("sourceRefresh")) node.path("sourceRefresh").let { SourceRefresh(it.text("revision"), it.text("sha256")) }
        else null
    private fun reviewResolution(node: JsonNode): ReviewResolution = ReviewResolution(node.text("sourceBranchId"),
        node.text("sourceHeadVersion"), resolutionGroups(node.path("groups")))

    fun resolutionGroups(node: JsonNode): List<MergeResolutionGroup> {
        require(node.isArray)
        return node.values().map { group ->
            val id = group.text("id")
            val indexes = group.path("conflictIndexes")
            require(sha256Pattern.matches(id) && indexes.isArray && !indexes.isEmpty)
            MergeResolutionGroup(id, indexes.values().map { index ->
                require(index.isInt)
                index.intValue()
            }, strings(group.path("target")), strings(group.path("source")))
        }
    }
    fun asset(node: JsonNode): AssetBundle = AssetBundle(node.text("id"), node.text("sha256")).also {
        require(editingId.matches(it.id) && sha256Pattern.matches(it.sha256))
    }
    fun strings(node: JsonNode): List<String> {
        require(node.isArray)
        return node.values().map { value -> value.stringValue() ?: throw IllegalArgumentException("Expected a string") }
    }
    fun stringMap(node: JsonNode): Map<String, String> {
        require(node.isObject)
        return node.properties().associate { it.key to (it.value.stringValue() ?: throw IllegalArgumentException("Expected a string")) }
    }
}

internal fun JsonNode.text(key: String): String = path(key).stringValue() ?: throw IllegalArgumentException("Expected '$key' as a string")
internal fun JsonNode.optionalText(key: String): String? = if (hasNonNull(key)) text(key) else null
