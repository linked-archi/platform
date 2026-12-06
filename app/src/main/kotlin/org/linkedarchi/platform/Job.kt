package org.linkedarchi.platform

import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.time.Instant
import java.util.Properties
import java.util.UUID
import java.util.function.Consumer

class Job private constructor(@JvmField val directory: Path, @Volatile private var state: Properties) {
    fun get(key: String): String = state.getProperty(key, "")
    fun id() = get("id")
    fun format() = InputFormat.persisted(get("inputFormat"))

    @Synchronized @Throws(IOException::class)
    fun change(action: Consumer<Properties>) {
        val next = Properties().apply { putAll(state) }
        action.accept(next)
        next.setProperty("updatedAt", Instant.now().toString())
        atomicProperties(directory.resolve("job.properties"), next)
        state = next
    }
    @Throws(IOException::class)
    fun status(status: String, message: String) {
        require(status in STATUSES) { "Invalid job status" }
        change { it.setProperty("status", status); it.setProperty("message", message) }
    }
    fun json(): Map<String, Any> {
        val snapshot = state
        val result = linkedMapOf<String, Any>()
        for (key in listOf("id", "filename", "status", "message", "createdAt", "updatedAt")) result[key] = snapshot.getProperty(key, "")
        result["counts"] = COUNT_KEYS.associateWith { snapshot.getProperty("count.$it", "0").toLong() }
        result["inputFormat"] = format().id
        result["conversion"] = mapOf("warnings" to snapshot.getProperty("conversion.warnings", "0").toInt(),
            "coverage" to if (format() == InputFormat.ARCHIMATE) "source-counts-checked" else "converter-subset")
        result["validation"] = mapOf("status" to snapshot.getProperty("validation.status", "pending"), "message" to snapshot.getProperty("validation.message", ""))
        val links = linkedMapOf<String, Any>()
        for (artifact in listOf("source", "rdf", "report")) if (Files.isRegularFile(artifact(artifact))) links[artifact] = "/api/imports/${id()}/$artifact"
        links["snapshot"] = "/api/imports/${id()}/snapshot"
        result["links"] = links
        return result
    }
    fun artifact(kind: String): Path = directory.resolve(when (kind) {
        "source" -> format().sourceName()
        "rdf" -> "model.trig"
        "report" -> "report.ttl"
        else -> throw IllegalArgumentException("Unknown artifact")
    })
    companion object {
        @JvmField val TERMINAL = setOf("ready", "failed")
        @JvmField val STATUSES = setOf("queued", "converting", "validating", "loading", "ready", "failed")
        @JvmField val COUNT_KEYS = arrayOf("statements", "elements", "relationships", "capabilities", "views", "graphs")
        @JvmStatic @JvmOverloads @Throws(IOException::class)
        fun create(directory: Path, filename: String, source: Uploads.SourceInfo, format: InputFormat = InputFormat.ARCHIMATE): Job {
            val props = Properties()
            props.setProperty("id", directory.fileName.toString())
            props.setProperty("filename", filename)
            props.setProperty("inputFormat", format.id)
            props.setProperty("sourceIdentifier", source.identifier)
            props.setProperty("modelId", if (format == InputFormat.PLANTUML && source.identifier.startsWith("declared:"))
                source.identifier.substringAfter("declared:") else Uploads.modelId(source.identifier))
            props.setProperty("status", "queued")
            props.setProperty("message", "Waiting for the import worker.")
            props.setProperty("createdAt", Instant.now().toString())
            props.setProperty("updatedAt", props.getProperty("createdAt"))
            props.setProperty("validation.status", "pending")
            props.setProperty("validation.message", "Validation has not run yet.")
            props.setProperty("input.elements", source.elements.toString())
            props.setProperty("input.relationships", source.relationships.toString())
            props.setProperty("input.views", source.views.toString())
            for (key in COUNT_KEYS) props.setProperty("count.$key", "0")
            atomicProperties(directory.resolve("job.properties"), props)
            return Job(directory, props)
        }
        @JvmStatic @Throws(IOException::class)
        fun load(directory: Path): Job {
            val props = Properties()
            Files.newInputStream(directory.resolve("job.properties")).use { props.load(it) }
            try {
                require(UUID.fromString(props.getProperty("id", "")).toString() == directory.fileName.toString() && props.getProperty("status") in STATUSES)
                Instant.parse(props.getProperty("createdAt"))
                InputFormat.persisted(props.getProperty("inputFormat"))
                Instant.parse(props.getProperty("updatedAt"))
                for (key in COUNT_KEYS) props.getProperty("count.$key", "0").toLong()
            } catch (e: RuntimeException) { throw IOException("Invalid persisted job metadata", e) }
            return Job(directory, props)
        }
        @JvmStatic @Throws(IOException::class)
        fun atomicProperties(destination: Path, props: Properties) {
            val temporary = Files.createTempFile(destination.parent, ".metadata-", ".tmp")
            try {
                Files.newOutputStream(temporary).use { props.store(it, "Linked.Archi local import") }
                FileChannel.open(temporary, StandardOpenOption.WRITE).use { it.force(true) }
                Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally { Files.deleteIfExists(temporary) }
        }
    }
}
