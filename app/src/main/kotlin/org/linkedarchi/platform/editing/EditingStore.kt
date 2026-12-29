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

/**
 * An absolute IRI as N-Triples writes one: a scheme, a colon, and no space, control character or other character
 * that N-Triples escapes in an IRI. The model codec records only IRIs that match it.
 */
internal val absoluteIri = Regex("[A-Za-z][A-Za-z0-9+.-]*:[^\\x00-\\x20<>\"{}|\\\\^`]*")

internal fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
internal fun sha256(text: String): String = sha256(text.toByteArray(UTF_8))

internal data class ModelKey(val tenantId: String, val modelId: String) {
    init { require(editingId.matches(tenantId) && editingId.matches(modelId)) }
}

/** A language tag as RDF has it, for example `en` or `de-AT`. */
internal val languageTag = Regex("[A-Za-z]{1,8}(-[A-Za-z0-9]{1,8})*")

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

/**
 * One concept's change in a version against its first parent, as the codec worked it out for the review the version
 * was published from (PD-24). [graphs] are the roles of the graphs that hold the changed lines. [properties] are the
 * predicates of a changed concept's values that changed, and [types], [source] and [target] belong to a relationship.
 */
internal data class ConceptChange(
    val subject: String, val kind: String, val status: String, val graphs: List<String>,
    val properties: List<String> = emptyList(), val types: List<String> = emptyList(),
    val source: String? = null, val target: String? = null,
) {
    init {
        require(kind in conceptKinds && status in changeStatuses && graphs.isNotEmpty() && graphs.all(graphRoles::contains) &&
            (listOf(subject) + properties + types + listOfNotNull(source, target)).all(absoluteIri::matches)) { "Invalid concept change" }
    }

    /** Returns true when the change is to [element] itself, or to a relationship with an end at it. */
    fun concerns(element: String): Boolean = subject == element || (kind == "relationship" && (source == element || target == element))

    fun json(): Map<String, Any> = buildMap {
        put("subject", subject)
        put("kind", kind)
        put("status", status)
        put("graphs", graphs)
        if (properties.isNotEmpty()) put("properties", properties)
        if (types.isNotEmpty()) put("types", types)
        source?.let { put("source", it) }
        target?.let { put("target", it) }
    }
}

/**
 * A name of a model, as the model itself gives it, with its [language] tag when it has one. The codec reads the names
 * when it validates a model, and each version records them, so that a list of models can show them without reading any
 * RDF (PD-27).
 */
internal data class ModelName(val value: String, val language: String? = null) {
    init {
        require(value.isNotEmpty() && value.codePointCount(0, value.length) <= MAX_CHARACTERS &&
            (language == null || languageTag.matches(language))) { "Invalid model name" }
    }

    fun json(): Map<String, String> = buildMap {
        put("value", value)
        language?.let { put("language", it) }
    }

    private companion object {
        /** The codec cuts a longer name. */
        const val MAX_CHARACTERS = 200
    }
}

internal val conceptKinds = setOf("model", "element", "relationship", "view", "folder", "other")
internal val changeStatuses = listOf("added", "changed", "removed")

internal data class Version(
    val id: String, val parents: List<String>, val trig: String, val gitCommit: String? = null,
    val reviewerId: String? = null, val assetBundle: AssetBundle? = null,
    val sourceRefresh: SourceRefresh? = null,
    val publicationOperationId: UUID? = null,
    /** For a version on a set of its own: the bundled set of the kernel that validated it, by its SHA-256. */
    val bundledAssetsSha256: String? = null,
    /** The review it was published from. A version published before this was recorded names none, nor does a model's first. */
    val reviewId: String? = null,
    /** What it changed against its first parent, or `null` where that was not recorded (PD-24). */
    val changes: List<ConceptChange>? = null,
    /** The names the model has in this version, or `null` where they were not recorded (PD-27). */
    val names: List<ModelName>? = null,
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

/**
 * A version without its RDF, as History lists it (PD-24). [publishedAt] is when it was published, or for a model's
 * first version when it was stored, where the store recorded that.
 */
internal data class VersionRecord(
    val id: String, val parents: List<String>, val publishedAt: Instant?, val publishedBy: String?,
    val reviewId: String?, val changes: List<ConceptChange>?,
)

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
    /** What the candidate changes in the target, concept by concept, or `null` where the codec did not record it (PD-24). */
    val changes: List<ConceptChange>? = null,
    /** The names the model has in the candidate, or `null` where the codec did not record them (PD-27). */
    val names: List<ModelName>? = null,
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

    /**
     * Returns the summaries of the reviews [ids], by review id, without the reviews' candidates where the store keeps
     * a summary apart. A review the model does not have is left out. A summary's state is the one it was saved with.
     */
    fun reviewSummariesOf(key: ModelKey, ids: Set<String>): Map<String, ReviewSummary>
    fun review(key: ModelKey, id: String): Review?
    fun saveReview(key: ModelKey, review: Review)
    fun publish(key: ModelKey, branchId: String, expectedHead: String, version: Version): Boolean

    /**
     * Reads the record of version [start] and then those of its first parents, newest first, without their RDF, and
     * passes each to [visit] until [visit] returns false or [limit] records were read (PD-24). Reads nothing when the
     * model has no version [start].
     */
    fun firstParents(key: ModelKey, start: String, limit: Int, visit: (VersionRecord) -> Boolean)

    /**
     * Returns the names that the model [modelIri] has at the head of the branch named [branch], from the head version's
     * record and without its RDF (PD-27). Returns `null` when that version records none, when the model has no such
     * branch, and when the store has no model or another one under [key].
     */
    fun modelNames(key: ModelKey, modelIri: String, branch: String): List<ModelName>?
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
        version.reviewId?.let { put("reviewId", it) }
        version.changes?.let { changes -> put("changes", changes.map(ConceptChange::json)) }
        version.names?.let { names -> put("names", names.map(ModelName::json)) }
    })
    fun decodeVersion(text: String, trig: String): Version = parse(text).let {
        Version(it.text("id"), strings(it.path("parents")), trig, it.optionalText("gitCommit"), it.optionalText("reviewerId"),
            if (it.hasNonNull("assetBundle")) asset(it.path("assetBundle")) else null, sourceRefresh(it),
            it.optionalText("publicationOperationId")?.let(UUID::fromString), bundled(it), it.optionalText("reviewId"),
            changes(it.path("changes")), names(it.path("names")))
    }
    /** Reads the fields of a version's record that History lists, with the time the store gives it. */
    fun decodeVersionRecord(text: String, publishedAt: Instant?): VersionRecord = parse(text).let {
        VersionRecord(it.text("id"), strings(it.path("parents")), publishedAt, it.optionalText("reviewerId"),
            it.optionalText("reviewId"), changes(it.path("changes")))
    }
    /** Reads the model's names from a version's record. A version stored before names were recorded has none: `null`. */
    fun decodeVersionNames(text: String): List<ModelName>? = names(parse(text).path("names"))
    /** Reads the list of changes that the model codec wrote. */
    fun decodeChanges(text: String): List<ConceptChange> = reader.readTree(text).let {
        require(it.isArray)
        checkNotNull(changes(it))
    }
    /** Reads a recorded list of changes. A record made before changes were recorded has none: `null`. */
    fun changes(node: JsonNode): List<ConceptChange>? = if (!node.isArray) null else node.values().map { change ->
        ConceptChange(change.text("subject"), change.text("kind"), change.text("status"), strings(change.path("graphs")),
            optionalStrings(change.path("properties")), optionalStrings(change.path("types")), change.optionalText("source"),
            change.optionalText("target"))
    }
    /** Reads recorded names of a model. A record made before names were recorded has none: `null`. */
    fun names(node: JsonNode): List<ModelName>? = if (!node.isArray) null else node.values().map { name ->
        ModelName(name.text("value"), name.optionalText("language"))
    }
    private fun optionalStrings(node: JsonNode): List<String> = if (node.isMissingNode || node.isNull) emptyList() else strings(node)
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
        "changes" to review.changes?.map(ConceptChange::json), "names" to review.names?.map(ModelName::json),
    ))
    fun decodeReview(text: String): Review = parse(text).let {
        Review(it.text("id"), it.text("branchId"), it.text("baseVersion"), it.text("targetVersion"),
            it.optionalText("sourceVersion"), it.text("state"), it.text("authorId"), it.text("origin"),
            it.optionalText("candidate"), it.optionalText("gitCommit"),
            it.path("conflicts").values().map(::stringMap), it.path("findings").values().map(::stringMap),
            if (it.hasNonNull("resolution")) reviewResolution(it.path("resolution")) else null, it.optionalText("resolvedFrom"),
            sourceRefresh(it), it.optionalText("createdAt")?.let(Instant::parse), it.optionalText("message"),
            if (it.hasNonNull("assetBundle")) asset(it.path("assetBundle")) else null, bundled(it), changes(it.path("changes")),
            names(it.path("names")))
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
