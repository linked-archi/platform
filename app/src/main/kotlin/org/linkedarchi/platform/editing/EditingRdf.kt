package org.linkedarchi.platform.editing

import java.io.IOException
import java.io.StringReader
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.eclipse.rdf4j.model.BNode
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.TripleTerm
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.RDFParseException
import org.eclipse.rdf4j.rio.Rio
import org.eclipse.rdf4j.rio.helpers.StatementCollector
import org.eclipse.rdf4j.rio.turtle.TurtleWriterSettings
import org.linkedarchi.platform.RdfStore

internal data class MergeResult(val trig: String?, val conflicts: List<Map<String, String>> = emptyList(),
                                val resolutionGroups: List<MergeResolutionGroup> = emptyList())
/**
 * [bundledAssets] is the bundled set of the installed kernel the validation ran with, where the codec ran it.
 * [changes] is what the model changes in the version it was made from, where the codec recorded that (PD-24), and
 * [names] are the model's names, where the codec gave them (PD-27).
 */
internal data class Validation(val blocked: Boolean, val findings: List<Map<String, String>>, val canonical: String? = null,
                               val bundledAssets: String? = null, val changes: List<ConceptChange>? = null,
                               val names: List<ModelName>? = null)

internal class EditingRdf(cli: Path?, private val codec: CanonicalModelCodec? = null) {
    private val cli = cli?.toRealPath()
    private val assets = this.cli?.let { entry ->
        generateSequence(entry.parent, Path::getParent).take(8).map { it.resolve("assets") }
            .first { Files.isRegularFile(it.resolve("core/core-onto.ttl")) }
    }
    private val cliBundle = assets?.let { AssetBundle(BUNDLED_ASSETS_ID, assetDigest(it)) }
    val assetBundle: AssetBundle get() = checkNotNull(cliBundle) { "No la-gram-git asset bundle is configured." }

    fun read(trig: String, graphs: Collection<String>): Model = readModelTriG(trig, graphs)

    fun write(quads: Collection<Statement>): String = writeModelTriG(quads)

    /**
     * Validates [trig] against the bundle of [definition]. With [adoption] the edit puts the model of
     * [targetTriG] on that bundle: the codec holds it to the rule of an adoption. With [reveal] the codec's
     * reason for refusing the edit is told: whoever puts a model on a set, or on another revision of it,
     * reads the whole model. With [targetTriG] the codec also records what [trig] changes in it, for History.
     */
    fun validate(trig: String, definition: ModelDefinition, targetTriG: String? = null, adoption: Boolean = false,
                 reveal: Boolean = adoption): Validation {
        val canonical = codec ?: run {
            // The command-line validator reads the assets it was installed with, and no set beside them.
            if (reveal) throw EditingFailure(422, "invalid_change_set", "This installation has no metamodel sets to adopt.")
            return validateWithCli(trig, definition)
        }
        val bundle = definition.assetBundle
        val result = codecOperation(definition, reveal = reveal) {
            canonical.convert(trig, "trig", "trig", bundle.id, bundle.sha256, validate = true,
                reportValidation = true, baseline = targetTriG, adoption = adoption, changes = targetTriG != null)
        }
        return checkNotNull(result.validation).copy(changes = result.changes, names = result.names)
    }

    fun merge(base: String, target: String, source: String, definition: ModelDefinition,
              choices: Map<String, String>? = null): MergeResult {
        val canonical = codec ?: run {
            check(choices == null) { "Conflict resolution requires the hosted model codec." }
            return mergeWithCli(base, target, source, definition)
        }
        val bundle = definition.assetBundle
        val result = codecOperation(definition) {
            canonical.convert(target, "trig", "trig", bundle.id, bundle.sha256, validate = false,
                merge = MergeInputs(base, source, choices))
        }
        return if (result.conflicts.isEmpty()) MergeResult(result.rdf) else MergeResult(null, result.conflicts, result.resolutionGroups)
    }

    private fun codecOperation(definition: ModelDefinition, reveal: Boolean = false, action: () -> CanonicalModel): CanonicalModel {
        val result = try {
            action()
        } catch (failure: EditingFailure) {
            if (failure.code != "invalid_rdf") throw failure
            // A scoped edit must not reveal hidden graph content through the codec's diagnostics.
            throw EditingFailure(422, "validation_failed",
                failure.message?.takeIf { reveal } ?: "The edit could not be validated against the pinned model.")
        }
        // The codec reads a version pinned to an earlier bundled set with the installed one, and says so in its pin.
        if (result.definition.copy(assetBundle = definition.assetBundle) != definition)
            throw EditingFailure(422, "validation_failed", "An edit must preserve the published model and its graph identities.")
        return result
    }

    private fun validateWithCli(trig: String, definition: ModelDefinition): Validation = scratch { directory ->
        verifyAssets(definition.assetBundle)
        val validator = checkNotNull(cli)
        val file = directory.resolve("model.trig")
        Files.writeString(file, trig)
        val check = tool(directory, listOf("node", validator.toString(), "check", file.fileName.toString()))
        verifyAssets(definition.assetBundle)
        val lines = check.text.lineSequence().map(String::trim).toList()
        if (lines.any { it.startsWith("· validated without ") || it.contains("could not be opened:") })
            throw EditingFailure(422, "validation_failed", "The pinned metamodel could not be loaded for validation.")
        if (check.code !in 0..1 || lines.none { it.startsWith("✓ model.trig") || it.startsWith("✗ model.trig") })
            throw IOException("The model validator exited ${check.code}: ${lines.firstOrNull()}")
        val findings = lines.drop(1).mapNotNull { line ->
            val advisory = Regex("^·\\s+(info|warning|violation):\\s+(.*)$").matchEntire(line)
            when {
                advisory != null -> mapOf("severity" to advisory.groupValues[1].replaceFirstChar(Char::uppercase),
                    "message" to advisory.groupValues[2], "advisory" to "true")
                line.isEmpty() || line.startsWith("·") || line.startsWith("not as la-gram writes it") ||
                    line.matches(Regex("^\\d+ of \\d+ model files? failed\\.$")) -> null
                check.code == 1 -> mapOf("severity" to "Violation", "message" to line)
                else -> null
            }
        }
        Validation(findings.any { it["severity"] == "Violation" && it["advisory"] != "true" }, findings)
    }

    private fun mergeWithCli(base: String, target: String, source: String, definition: ModelDefinition): MergeResult = scratch { directory ->
        verifyAssets(definition.assetBundle)
        val driver = checkNotNull(cli)
        val inputs = listOf("base.trig" to base, "target.trig" to target, "source.trig" to source)
        inputs.forEach { (name, data) -> Files.writeString(directory.resolve(name), data) }
        val outcome = tool(directory, listOf("node", driver.toString(), "merge") + inputs.map { it.first } + "model.trig")
        verifyAssets(definition.assetBundle)
        val graphs = definition.graphs.values
        val merged = Files.readString(directory.resolve("target.trig"))
        val mergedQuads = read(merged, graphs)
        if (outcome.code == 0) return@scratch MergeResult(merged)
        if (outcome.code != 1 || !outcome.text.contains("made on both sides to the same thing"))
            throw IOException("The semantic merge exited ${outcome.code}: ${outcome.text.lineSequence().firstOrNull()}")

        val before = read(base, graphs)
        val left = read(target, graphs)
        val right = read(source, graphs)
        val combined = (before.intersect(left).intersect(right) + (left - before) + (right - before)).toSet()
        val held = (combined - mergedQuads) + (mergedQuads - combined)
        val conflicts = held.distinctBy { Triple(it.subject, it.context, it.predicate) }.map {
            mapOf("kind" to "semantic_conflict", "subject" to it.subject.stringValue(),
                "graph" to checkNotNull(it.context).stringValue(), "predicate" to it.predicate.stringValue())
        }
        if (conflicts.isEmpty()) throw IOException("The semantic merge did not identify held RDF changes")
        MergeResult(null, conflicts)
    }

    private fun assetDigest(assets: Path): String = Files.walk(assets).use { paths ->
        sha256(paths.filter(Files::isRegularFile).sorted().map {
            check(!Files.isSymbolicLink(it)) { "Bundled assets cannot be symbolic links" }
            assets.relativize(it).toString() + "\t" + sha256(Files.readAllBytes(it)) + "\n"
        }.toList().joinToString(""))
    }

    private fun verifyAssets(bundle: AssetBundle) {
        if (assets == null || bundle != cliBundle || assetDigest(assets) != bundle.sha256)
            throw EditingFailure(422, "validation_failed", "The pinned metamodel asset bundle is unavailable.")
    }
}

internal fun writeModelTriG(quads: Iterable<Statement>): String {
    val sorted = quads.sortedBy { it.toString() }
    if (sorted.isEmpty()) return ""
    val out = StringWriter()
    val writer = Rio.createWriter(RDFFormat.TRIG, out)
    writer.writerConfig.set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false)
    Rio.write(sorted, writer)
    return out.toString()
}

internal fun readModelTriG(trig: String, graphs: Collection<String>): Model {
    if (trig.toByteArray(Charsets.UTF_8).size > RdfStore.MAX_RDF_BYTES)
        throw EditingFailure(422, "invalid_rdf", "The RDF size limit was exceeded.")
    val result = LinkedHashModel()
    val parser = Rio.createParser(RDFFormat.TRIG)
    parser.setRDFHandler(object : StatementCollector(result) {
        override fun handleStatement(statement: org.eclipse.rdf4j.model.Statement) {
            if (statement.context !is IRI || statement.context?.stringValue() !in graphs ||
                containsBlank(statement.subject) || containsBlank(statement.`object`))
                throw EditingFailure(422, "unsupported_dataset", "Use the declared named graphs and stable RDF terms.")
            if (result.size >= RdfStore.MAX_STATEMENTS && !result.contains(statement))
                throw EditingFailure(422, "invalid_rdf", "The RDF statement limit was exceeded.")
            super.handleStatement(statement)
        }
    })
    try {
        StringReader(trig).use { parser.parse(it, "") }
    } catch (_: RDFParseException) {
        throw EditingFailure(422, "invalid_rdf", "The RDF could not be parsed as TriG.")
    }
    return result
}

private fun containsBlank(value: Value): Boolean = when (value) {
    is BNode -> true
    is TripleTerm -> containsBlank(value.subject) || containsBlank(value.`object`)
    else -> false
}

internal data class ToolResult(val code: Int, val bytes: ByteArray) {
    val text: String get() = bytes.toString(Charsets.UTF_8)
}

/** A program that [tool] started did not end in time, and was stopped. */
internal class ToolTimeout : IOException("Editing process timed out")

/** Time that a program started by [tool] has. */
internal val TOOL_TIME: Duration = Duration.ofSeconds(45)

internal fun tool(directory: Path, command: List<String>, maxBytes: Int = 1024 * 1024,
                  inheritEnvironment: Boolean = true, time: Duration = TOOL_TIME): ToolResult {
    val process = ProcessBuilder(command).directory(directory.toFile()).redirectErrorStream(true).apply {
        environment().apply {
            if (!inheritEnvironment) keys.retainAll(setOf("PATH"))
            keys.removeIf { it.startsWith("GIT_") || it.startsWith("NODE_") }
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_GLOBAL", "/dev/null")
            put("GIT_TERMINAL_PROMPT", "0")
            put("LC_ALL", "C")
        }
    }.start()
    process.outputStream.close()
    Executors.newVirtualThreadPerTaskExecutor().use { io ->
        val output = io.submit<ByteArray> {
            process.inputStream.use {
                it.readNBytes(maxBytes + 1).also { bytes ->
                    if (bytes.size > maxBytes) throw IOException("Editing process exceeded its output limit")
                }
            }
        }
        try {
            if (!process.waitFor(time.toMillis(), TimeUnit.MILLISECONDS)) throw ToolTimeout()
            return ToolResult(process.exitValue(), output.get(2, TimeUnit.SECONDS))
        } finally {
            if (process.isAlive) {
                process.descendants().use { paths -> paths.forEach { it.destroyForcibly() } }
                process.destroyForcibly()
            }
        }
    }
}

internal fun <T> scratch(work: (Path) -> T): T {
    val directory = Files.createTempDirectory("linked-archi-editing-")
    try { return work(directory) }
    finally { Files.walk(directory).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
}
