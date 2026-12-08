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
import org.linkedarchi.platform.Json
import org.linkedarchi.platform.RdfStore

internal data class CanonicalModel(
    val definition: ModelDefinition, val rdf: String, val validation: Validation? = null,
    val conflicts: List<Map<String, String>> = emptyList(),
    val resolutionGroups: List<MergeResolutionGroup> = emptyList(),
)
internal data class MergeInputs(val base: String, val source: String, val choices: Map<String, String>? = null)

/** Invokes a locally installed, version-pinned kernel codec with operator-managed assets. */
class CanonicalModelCodec(entry: Path, bundleDirectory: Path? = null) {
    private val entry = entry.toRealPath().also { require(Files.isRegularFile(it)) { "Invalid model codec entry point." } }
    private val bundleDirectory = bundleDirectory?.toRealPath()?.also {
        require(Files.isDirectory(it)) { "Invalid model codec bundle directory." }
    }

    internal fun convert(input: String, inputFormat: String, outputFormat: String, bundleId: String,
                         expectedBundleSha256: String?, validate: Boolean,
                         reportValidation: Boolean = false, baseline: String? = null,
                         merge: MergeInputs? = null): CanonicalModel {
        require(inputFormat in formats && outputFormat in formats) { "Use the turtle or trig model format." }
        require(editingId.matches(bundleId)) { "Invalid asset bundle identifier." }
        require(expectedBundleSha256 == null || sha256Pattern.matches(expectedBundleSha256)) { "Invalid asset bundle digest." }

        return scratch { directory ->
            val inputFile = directory.resolve("input.${extension(inputFormat)}")
            val outputFile = directory.resolve("output.${extension(outputFormat)}")
            val requestFile = directory.resolve("request.json")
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
                if (merge != null) put("merge", buildMap {
                    put("base", "base.trig")
                    put("source", "source.trig")
                    merge.choices?.let { put("choices", it) }
                })
            }))

            val result = tool(directory, listOf("node", entry.toString(), requestFile.fileName.toString()),
                maxBytes = 64 * 1024, inheritEnvironment = false)
            if (result.code !in setOf(0, 2)) throw IOException("The model codec exited ${result.code}.")
            val response = try { EditingRecords.parse(decodeUtf8(result.bytes)) }
            catch (failure: Exception) { throw IOException("The model codec returned invalid metadata.", failure) }
            if (result.code == 2) throw EditingFailure(422, "invalid_rdf", response.text("error"))

            val bundle = EditingRecords.asset(response.path("assetBundle"))
            if (bundle.id != bundleId || (expectedBundleSha256 != null && bundle.sha256 != expectedBundleSha256))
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
                return@scratch CanonicalModel(definition, "", conflicts = details, resolutionGroups = groups)
            }
            val output = readUtf8File(outputFile, RdfStore.MAX_RDF_BYTES.toInt())
            val validation = if (reportValidation) {
                val report = response.path("validation")
                val blocked = report.path("blocked")
                val findings = report.path("findings")
                if (!blocked.isBoolean || !findings.isArray || findings.size() > 41)
                    throw IOException("The model codec returned an invalid validation report.")
                Validation(blocked.asBoolean(), findings.values().map(EditingRecords::stringMap), output)
            } else null
            CanonicalModel(definition, output, validation)
        }
    }

    private companion object {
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
