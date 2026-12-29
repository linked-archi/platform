package org.linkedarchi.platform.editing

import java.io.IOException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import org.linkedarchi.platform.Json
import org.linkedarchi.platform.RdfStore
import tools.jackson.databind.JsonNode

/**
 * What a codec run answered. The asset pin of [definition] is the one the run was made with, and [bundledAssets]
 * the bundled set of the installed kernel: for a run on the bundled assets the same digest. [changes] is what the
 * model changes in the baseline, where the run was asked for it and the list was short enough to keep (PD-24). [names]
 * are the model's names, which the codec gives when it validates a model (PD-27).
 */
internal data class CanonicalModel(
    val definition: ModelDefinition, val rdf: String, val validation: Validation? = null,
    val conflicts: List<Map<String, String>> = emptyList(),
    val resolutionGroups: List<MergeResolutionGroup> = emptyList(),
    val bundledAssets: String? = null,
    val changes: List<ConceptChange>? = null,
    val names: List<ModelName>? = null,
)
internal data class MergeInputs(val base: String, val source: String, val choices: Map<String, String>? = null)

/** A metamodel the kernel loaded from a sealed set: its IRI, and the name and language version its manifest gives. */
data class InspectedMetamodel(val iri: String, val name: String, val version: String)

/**
 * A sealed set the codec loaded through the kernel: the pin a model version would carry, what the set describes,
 * and the bundled set of the installed kernel it was loaded beside.
 */
data class InspectedAssetBundle(val id: String, val sha256: String, val metamodels: List<InspectedMetamodel>,
                                val bundledAssets: String)

/**
 * The bundled set of the installed kernel by its SHA-256, and the bundled sets of earlier kernel releases. A
 * version pinned to an earlier one is read with the installed set.
 */
data class BundledAssetSets(val installed: String, val earlier: List<String>)

/**
 * A model that the codec read and checked against its metamodel, before anything is stored. A [blocked] model breaks a
 * rule of its metamodel, and [findings] says where. The list also has warnings, which block nothing.
 */
class CheckedModel internal constructor(internal val definition: ModelDefinition, internal val rdf: String,
                                        internal val bundledAssets: String?, internal val modelNames: List<ModelName>?,
                                        val blocked: Boolean, val findings: List<Map<String, String>>) {
    val modelIri: String get() = definition.modelIri

    /** The names the model gives itself, each with its `value` and, when it has one, its `language` (PD-27). */
    val names: List<Map<String, String>>? get() = modelNames?.map(ModelName::json)
}

/** A run of the codec that ended without an answer because of the installation's limits, and not because of a fault. */
private class CodecLimit(val status: Int, val code: String, message: String) : IOException(message)

/**
 * Invokes a locally installed, version-pinned kernel codec with operator-managed assets. [prepare] is called
 * with the identifier of a sealed bundle before the codec reads it, so that its files can be put in place.
 *
 * Each run is a Node process of its own. [memoryMegabytes] limits the memory that Node uses for its objects in one run,
 * and `null` leaves the limit to Node, which takes it from the computer's memory. At most two runs of one codec work at
 * the same time, so that large models cannot take the memory of the whole computer. A run that finds both places taken
 * waits for [wait]. A run is stopped after [time].
 */
class CanonicalModelCodec(entry: Path, bundleDirectory: Path? = null, private val memoryMegabytes: Int? = null,
                          private val time: Duration = TOOL_TIME, private val wait: Duration = Duration.ofSeconds(10),
                          private val prepare: (String) -> Unit = {}) {
    init { require(memoryMegabytes == null || memoryMegabytes > 0) { "Invalid memory limit of the model codec." } }

    private val places = Semaphore(PLACES, true)
    private val entry = entry.toRealPath().also { require(Files.isRegularFile(it)) { "Invalid model codec entry point." } }
    private val bundleDirectory = bundleDirectory?.toRealPath()?.also {
        require(Files.isDirectory(it)) { "Invalid model codec bundle directory." }
    }

    /**
     * Checks a model that is about to be added against its metamodel. Unlike an operator's import, it also returns the
     * findings of a model that breaks a rule, for the person who has to correct the file.
     */
    fun check(trig: String, bundleId: String?, expectedBundleSha256: String?): CheckedModel {
        val checked = convert(trig, "trig", "trig", bundleId ?: DEFAULT_BUNDLE, expectedBundleSha256, validate = true, reportValidation = true)
        verifyModel(checked.rdf, checked.definition)
        val validation = checkNotNull(checked.validation)
        return CheckedModel(checked.definition, checked.rdf, checked.bundledAssets, checked.names, validation.blocked, validation.findings)
    }

    /**
     * Runs the codec on the request file in [work]. Throws [CodecLimit] when no place became free in time, when the run
     * took too long, and when it ran out of memory.
     */
    private fun run(work: Path): ToolResult {
        if (!places.tryAcquire(wait.toMillis(), TimeUnit.MILLISECONDS))
            throw CodecLimit(503, "unavailable", "The platform is checking other models. Try again in a minute.")
        try {
            val limit = memoryMegabytes?.let { listOf("--max-old-space-size=$it") }.orEmpty()
            val result = tool(work, listOf("node") + limit + listOf(entry.toString(), REQUEST_FILE),
                maxBytes = MAX_ANSWER_BYTES, inheritEnvironment = false, time = time)
            if (result.code in OUT_OF_MEMORY) throw CodecLimit(422, "model_too_large",
                "The model is too large for this installation: checking it needs more memory than the platform may use.")
            return result
        } catch (_: ToolTimeout) {
            throw CodecLimit(422, "model_too_large",
                "The model is too large for this installation: the check did not finish in ${time.toSeconds()} seconds.")
        } finally {
            places.release()
        }
    }

    /** Which bundled set this installation reads models with, and which earlier pins it reads as that set. */
    fun describe(): BundledAssetSets = scratch { work ->
        val requestFile = work.resolve(REQUEST_FILE)
        Files.writeString(requestFile, Json.encode(mapOf("describe" to true)))
        val result = run(work)
        if (result.code != 0) throw IOException("The model codec exited ${result.code}.")
        try {
            val response = EditingRecords.parse(decodeUtf8(result.bytes))
            val earlier = EditingRecords.strings(response.path("earlierBundledAssetsSha256"))
            BundledAssetSets(response.text("bundledAssetsSha256"), earlier).also {
                require((earlier + it.installed).all(sha256Pattern::matches) && it.installed !in earlier)
            }
        } catch (failure: Exception) {
            throw IOException("The model codec returned an invalid description.", failure)
        }
    }

    /**
     * Loads the sealed bundle [bundleId] of [directory] through the kernel, with no model: every metamodel it
     * describes, with the bundled assets beside it. A set the kernel does not read as its author meant is
     * refused with the reason (422 `invalid_asset_bundle`).
     */
    fun inspect(bundleId: String, directory: Path): InspectedAssetBundle {
        require(editingId.matches(bundleId) && bundleId != DEFAULT_BUNDLE) { "Invalid asset bundle identifier." }
        val root = directory.toRealPath().also { require(Files.isDirectory(it)) { "Invalid asset bundle directory." } }
        return scratch { work ->
            val requestFile = work.resolve(REQUEST_FILE)
            Files.writeString(requestFile, Json.encode(mapOf("inspect" to true, "bundleId" to bundleId, "bundleDirectory" to root.toString())))
            val result = run(work)
            if (result.code !in setOf(0, 2)) throw IOException("The model codec exited ${result.code}.")
            val response = try { EditingRecords.parse(decodeUtf8(result.bytes)) }
            catch (failure: Exception) { throw IOException("The model codec returned invalid metadata.", failure) }
            if (result.code == 2) throw EditingFailure(422, "invalid_asset_bundle", response.text("error"))
            try {
                val bundle = EditingRecords.asset(response.path("assetBundle"))
                val metamodels = response.path("metamodels").also { require(it.isArray && !it.isEmpty) }
                    .values().map { InspectedMetamodel(it.text("iri"), it.text("name"), it.text("version")) }
                val bundled = response.text("bundledAssetsSha256")
                require(bundle.id == bundleId && metamodels.all { absolute(it.iri) } && sha256Pattern.matches(bundled))
                InspectedAssetBundle(bundle.id, bundle.sha256, metamodels, bundled)
            } catch (failure: IllegalArgumentException) {
                throw IOException("The model codec returned an invalid inspection.", failure)
            }
        }
    }

    /**
     * [expectedBundleSha256] is the pin a stored version names. For the bundled assets the codec also reads a
     * version pinned to an earlier bundled set, with the installed one: the answer then carries the installed
     * pin, which is the one a version made from this run records. With [changes] the answer also says what the
     * model changes in [baseline], concept by concept, for History (PD-24).
     */
    internal fun convert(input: String, inputFormat: String, outputFormat: String, bundleId: String,
                         expectedBundleSha256: String?, validate: Boolean,
                         reportValidation: Boolean = false, baseline: String? = null,
                         merge: MergeInputs? = null, adoption: Boolean = false, changes: Boolean = false): CanonicalModel {
        require(inputFormat in formats && outputFormat in formats) { "Use the turtle or trig model format." }
        require(editingId.matches(bundleId)) { "Invalid asset bundle identifier." }
        // An adoption puts the model of [baseline] on the sealed bundle the request names.
        require(!adoption || (baseline != null && bundleId != DEFAULT_BUNDLE)) { "An adoption names a sealed bundle and a baseline." }
        require(expectedBundleSha256 == null || sha256Pattern.matches(expectedBundleSha256)) { "Invalid asset bundle digest." }
        require(!changes || (baseline != null && merge == null)) { "A list of changes compares a model with a baseline." }
        if (bundleId != DEFAULT_BUNDLE) prepare(bundleId)

        return scratch { directory ->
            val inputFile = directory.resolve("input.${extension(inputFormat)}")
            val outputFile = directory.resolve("output.${extension(outputFormat)}")
            val requestFile = directory.resolve(REQUEST_FILE)
            Files.write(inputFile, encodeRdf(input))
            baseline?.let { Files.write(directory.resolve("baseline.trig"), encodeRdf(it)) }
            if (merge != null) {
                Files.write(directory.resolve("base.trig"), encodeRdf(merge.base))
                Files.write(directory.resolve("source.trig"), encodeRdf(merge.source))
            }
            Files.writeString(requestFile, Json.encode(buildMap {
                put("input", inputFile.fileName.toString())
                put("output", outputFile.fileName.toString())
                put("inputFormat", inputFormat)
                put("outputFormat", outputFormat)
                put("bundleId", bundleId)
                put("bundleDirectory", bundleDirectory?.toString())
                expectedBundleSha256?.let { put("expectedBundleSha256", it) }
                put("validate", validate)
                if (reportValidation) put("reportValidation", true)
                if (baseline != null) put("baseline", "baseline.trig")
                if (adoption) put("adoption", true)
                if (changes) put("changes", CHANGES_FILE)
                if (merge != null) put("merge", buildMap {
                    put("base", "base.trig")
                    put("source", "source.trig")
                    merge.choices?.let { put("choices", it) }
                })
            }))

            // The person who sent the model can act on a limit, so its message is part of the answer.
            val result = try { run(directory) }
                catch (limit: CodecLimit) { throw EditingFailure(limit.status, limit.code, checkNotNull(limit.message)) }
            if (result.code !in setOf(0, 2)) throw IOException("The model codec exited ${result.code}.")
            val response = try { EditingRecords.parse(decodeUtf8(result.bytes)) }
            catch (failure: Exception) { throw IOException("The model codec returned invalid metadata.", failure) }
            if (result.code == 2) throw EditingFailure(422, "invalid_rdf", response.text("error"))

            val bundle = EditingRecords.asset(response.path("assetBundle"))
            val bundled = response.optionalText("bundledAssetsSha256")
            // A set of its own is read under the pin asked for and no other. The bundled set is the installed one.
            if (bundle.id != bundleId || bundled == null || !sha256Pattern.matches(bundled) ||
                (if (bundleId == DEFAULT_BUNDLE) bundle.sha256 != bundled
                 else expectedBundleSha256 != null && bundle.sha256 != expectedBundleSha256))
                throw IOException("The model codec returned a different asset bundle pin.")
            val modelIri = response.text("modelIri")
            val graphs = EditingRecords.stringMap(response.path("graphs"))
            if (!absolute(modelIri) || graphs.keys != graphRoles.toSet() || graphs.values.toSet().size != graphRoles.size ||
                !graphs.values.all(::absolute))
                throw IOException("The model codec returned invalid logical graph metadata.")
            val definition = ModelDefinition(modelIri, bundle, graphRoles.associateWith(graphs::getValue))
            if (merge != null && response.hasNonNull("conflicts")) {
                val conflicts = response.path("conflicts")
                if (!conflicts.isArray || conflicts.isEmpty) throw IOException("The model codec returned invalid conflicts.")
                val details = conflicts.values().map(EditingRecords::stringMap)
                if (details.any { it["kind"].isNullOrBlank() || it["subject"]?.let(::absolute) != true ||
                        it["graph"] !in graphs.values || it["predicate"]?.let(::absolute) == false })
                    throw IOException("The model codec returned conflicts outside the published model.")
                val groups = if (response.hasNonNull("resolutionGroups"))
                    EditingRecords.resolutionGroups(response.path("resolutionGroups")) else emptyList()
                val indexes = groups.flatMap { it.conflictIndexes }
                if (groups.isNotEmpty() && (indexes.sorted() != details.indices.toList() || groups.map { it.id }.toSet().size != groups.size))
                    throw IOException("The model codec returned an incomplete resolution plan.")
                return@scratch CanonicalModel(definition, "", conflicts = details, resolutionGroups = groups, bundledAssets = bundled)
            }
            val output = readUtf8File(outputFile, RdfStore.MAX_RDF_BYTES.toInt())
            val validation = if (reportValidation) {
                val report = response.path("validation")
                val blocked = report.path("blocked")
                val findings = report.path("findings")
                if (!blocked.isBoolean || !findings.isArray || findings.size() > MAX_FINDINGS)
                    throw IOException("The model codec returned an invalid validation report.")
                Validation(blocked.asBoolean(), findings.values().map(EditingRecords::stringMap), output, bundled)
            } else null
            CanonicalModel(definition, output, validation, bundledAssets = bundled,
                changes = if (changes) readChanges(directory, response) else null, names = readNames(response))
        }
    }

    /** Reads the model's names from the codec's answer. Returns `null` when it has none, as without a validation (PD-27). */
    private fun readNames(response: JsonNode): List<ModelName>? {
        if (!response.has("names")) return null
        return try {
            checkNotNull(EditingRecords.names(response.path("names"))) { "The names are not a list." }
        } catch (failure: RuntimeException) {
            throw IOException("The model codec returned invalid model names.", failure)
        }
    }

    /**
     * Reads the list of changes that the codec wrote beside its answer, which gives their number. Returns `null`
     * when the codec wrote none, because the list would have been too long to keep (PD-24).
     */
    private fun readChanges(directory: Path, response: JsonNode): List<ConceptChange>? {
        if (!response.has("changes")) return null
        return try {
            val count = response.path("changes")
            require(count.isInt)
            EditingRecords.decodeChanges(readUtf8File(directory.resolve(CHANGES_FILE), MAX_CHANGES_BYTES)).also { changes ->
                require(changes.size == count.intValue() && changes.distinctBy(ConceptChange::subject).size == changes.size)
            }
        } catch (failure: Exception) {
            throw IOException("The model codec returned an invalid list of changes.", failure)
        }
    }

    private companion object {
        const val DEFAULT_BUNDLE = BUNDLED_ASSETS_ID
        const val REQUEST_FILE = "request.json"
        const val CHANGES_FILE = "changes.json"

        /** Number of runs that work at the same time. */
        const val PLACES = 2

        /** Maximum size of the codec's answer, in bytes. The model itself is in a file. */
        const val MAX_ANSWER_BYTES = 64 * 1024

        /**
         * Exit codes of a run without enough memory: 134 when Node reaches its own limit and aborts, and 137 when the
         * system kills the process.
         */
        val OUT_OF_MEMORY = setOf(134, 137)

        /** Maximum size of the list of changes the codec writes, in bytes: the codec writes no longer list. */
        const val MAX_CHANGES_BYTES = 4 * 1024 * 1024

        /**
         * The most findings the codec reports: ten terms the pinned set does not define, and 41 SHACL results, the
         * one that blocks the change with 40 more. A report the codec can give is read, not taken for a failure.
         */
        const val MAX_FINDINGS = 10 + 41

        val formats = setOf("turtle", "trig")
        fun extension(format: String) = if (format == "turtle") "ttl" else "trig"
        fun absolute(value: String) = runCatching { URI.create(value).isAbsolute }.getOrDefault(false)
        fun invalidSize(): Nothing = throw EditingFailure(422, "invalid_rdf", "The RDF size limit was exceeded.")
        fun encodeRdf(text: String): ByteArray {
            if (text.length > RdfStore.MAX_RDF_BYTES) invalidSize()
            return try {
                UTF_8.newEncoder().encode(CharBuffer.wrap(text)).let { buffer ->
                    if (buffer.remaining() > RdfStore.MAX_RDF_BYTES) invalidSize()
                    ByteArray(buffer.remaining()).also { buffer.get(it) }
                }
            } catch (_: CharacterCodingException) {
                throw EditingFailure(422, "invalid_rdf", "The RDF is not valid UTF-8.")
            }
        }
    }
}

internal fun readUtf8File(path: Path, limit: Int): String {
    if (!Files.isRegularFile(path, NOFOLLOW_LINKS)) throw IOException("Expected a regular UTF-8 file.")
    val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
    if (bytes.size > limit) throw IOException("The file exceeds its size limit.")
    return decodeUtf8(bytes)
}

private fun decodeUtf8(bytes: ByteArray): String = UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
