package org.linkedarchi.platform

import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Duration
import java.util.UUID
import java.util.concurrent.*
import org.eclipse.rdf4j.model.util.Models
import org.eclipse.rdf4j.model.vocabulary.SHACL
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.Rio

class ImportService @Throws(IOException::class) constructor(private val config: Config, private val store: RdfStore) : AutoCloseable {
    @JvmRecord data class Config(val data: Path, val converter: Path, val assets: Path, val runtimeManifest: Path,
                                val conversionTimeout: Duration, val validationTimeout: Duration)
    class ProcessLimitException(message: String) : IOException(message)
    private val jobsDirectory = config.data.resolve("imports")
    private val jobs = ConcurrentHashMap<String, Job>()
    private val capacity = Semaphore(9)
    private val viewCapacity = Semaphore(1)
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8), Thread.ofPlatform().name("import-worker").factory())
    private val snapshots = GraphSnapshots()
    @Volatile private var currentProcess: Process? = null
    init {
        Files.createDirectories(jobsDirectory); Files.createDirectories(config.data.resolve("uploads"))
        Files.list(jobsDirectory).use { directories ->
            for (directory in directories.filter { Files.isDirectory(it) }.toList()) {
                if (!Files.isRegularFile(directory.resolve("job.properties"))) continue
                try {
                    val job = Job.load(directory)
                    if (job.get("status") !in Job.TERMINAL) {
                        var message = "This import was interrupted by a service restart. Upload the source again to retry."
                        try { store.cleanup(job) } catch (cleanupFailure: Exception) {
                            message = "This import was interrupted by a service restart. Cleanup of its unpublished RDF graphs could not complete; earlier imports are unchanged."
                            System.err.println("Startup graph cleanup could not complete for import ${job.id()}")
                        }
                        val recoveryMessage = message
                        job.change { props ->
                            if (props.getProperty("status") == "validating") {
                                props.setProperty("validation.status", "error")
                                props.setProperty("validation.message", "Validation was interrupted by a service restart.")
                            }
                            props.setProperty("status", "failed"); props.setProperty("message", recoveryMessage)
                        }
                    }
                    jobs[job.id()] = job
                } catch (e: IOException) { System.err.println("Skipped unreadable local import metadata: ${directory.fileName}") }
            }
        }
        snapshots.backfill(jobs.values)
    }
    @Throws(IOException::class)
    fun snapshot(job: Job): Map<String, Any> {
        if (job.get("status") != "ready") throw Uploads.InvalidUpload(409, "This import is not ready to explore.")
        return snapshots.status(job)
    }
    fun list(): List<Map<String, Any>> = jobs.values.sortedByDescending { it.get("createdAt") }.map { it.json() }
    fun get(id: String): Job? = jobs[id]
    @Throws(IOException::class)
    fun view(job: Job, kind: String, root: String?, depth: Int): Map<String, Any> {
        if (job.get("status") != "ready") throw Uploads.InvalidUpload(409, "This import is not ready to explore. Check its processing status.")
        if (!viewCapacity.tryAcquire()) throw Uploads.InvalidUpload(503, "Another model view is loading. Try again shortly.")
        try {
            val model = store.semanticModel(job)
            val projection = try {
                when (kind) { "search" -> ModelViews.search(model, root); "graph" -> ModelViews.graph(model, root, depth); else -> ModelViews.capabilities(model) }
            } catch (invalid: IllegalArgumentException) { throw Uploads.InvalidUpload(404, "The selected element is not part of this import.") }
            val result = LinkedHashMap<String, Any>(projection)
            result["importId"] = job.id(); result["filename"] = job.get("filename"); result["modelId"] = job.get("modelId")
            result["validation"] = job.json().getValue("validation")
            if (kind != "search" && job.format() != InputFormat.ARCHIMATE) {
                val warnings = (result["warnings"] as List<*>).toMutableList()
                warnings.add("This model uses the ${job.format().label} converter subset; full source-count equivalence is not verified. " +
                    "${job.get("conversion.warnings")} converter warnings were recorded. The original source is retained.")
                result["warnings"] = warnings
            }
            return result
        } finally { viewCapacity.release() }
    }
    @JvmOverloads @Throws(IOException::class)
    fun accept(input: InputStream, filename: String, declaredLength: Long, format: InputFormat = InputFormat.ARCHIMATE): Job {
        if (declaredLength > Uploads.MAX_BYTES) throw Uploads.InvalidUpload(413, "The file exceeds the 20 MiB upload limit.")
        if (!Files.isRegularFile(format.converter(config.converter))) throw Uploads.InvalidUpload(503, "This converter is not installed. Prepare and rebuild the local platform runtime.")
        if (!capacity.tryAcquire()) throw Uploads.InvalidUpload(503, "The import queue is full. Retry when an import finishes.")
        var temporary: Path? = null
        var queued = false
        try {
            val upload = Files.createTempFile(config.data.resolve("uploads"), "upload-", format.extension)
            temporary = upload
            Files.newOutputStream(upload).use { Uploads.copyBounded(input, it, Uploads.MAX_BYTES) }
            val source = Uploads.inspect(upload, format, filename)
            val directory = jobsDirectory.resolve(UUID.randomUUID().toString())
            Files.createDirectory(directory)
            Files.move(upload, directory.resolve(format.sourceName()), StandardCopyOption.ATOMIC_MOVE)
            if (Files.isRegularFile(config.runtimeManifest)) Files.copy(config.runtimeManifest, directory.resolve("runtime-manifest.json"))
            SemanticAssets.capture(config.assets, directory, format)
            val job = Job.create(directory, filename, source, format)
            jobs[job.id()] = job
            try { worker.execute { process(job) } } catch (e: RejectedExecutionException) {
                job.status("failed", "The service is shutting down. Upload again after it restarts.")
                throw Uploads.InvalidUpload(503, "The service is shutting down. Retry shortly.")
            }
            queued = true
            return job
        } finally { temporary?.let { Files.deleteIfExists(it) }; if (!queued) capacity.release() }
    }
    private fun process(job: Job) {
        var failureMessage = "Conversion could not complete. The original source has been retained."
        try {
            job.status("converting", "Converting ${job.format().label} to Linked.Archi RDF.")
            val pendingRdf = job.directory.resolve("model.trig.pending")
            val conversion = run(job, "conversion.log", job.format().conversionArguments(job, pendingRdf), pendingRdf,
                RdfStore.MAX_RDF_BYTES, config.conversionTimeout, CONVERSION_HEAP_MIB)
            if (conversion != 0 || !Files.isRegularFile(pendingRdf)) throw IOException("Converter failed")
            Files.move(pendingRdf, job.artifact("rdf"), StandardCopyOption.ATOMIC_MOVE)
            failureMessage = "The converted RDF could not be read from local storage. The source and converted RDF have been retained."
            val canonical = RdfStore.readCanonical(job.artifact("rdf"))
            val counts = RdfStore.counts(canonical)
            job.change { props -> counts.forEach { (key, value) -> props.setProperty("count.$key", value.toString()) } }
            Files.lines(job.directory.resolve("conversion.log")).use { lines ->
                val warnings = lines.filter { it.contains("WARN") }.count()
                job.change { it.setProperty("conversion.warnings", warnings.toString()) }
            }
            if (job.format() != InputFormat.ARCHIMATE && counts["elements"] == 0L) {
                failureMessage = "The converter found no supported model elements. Check the source syntax and supported diagram types."
                throw IOException("Empty conversion")
            }
            for (kind in listOf("elements", "relationships", "views")) {
                val input = job.get("input.$kind").toLong()
                if (input >= 0 && counts[kind] != input) {
                    failureMessage = "Conversion emitted ${counts[kind]} of $input $kind. The model was not loaded because source concepts were omitted or changed."
                    throw IOException("Source/output count mismatch")
                }
            }
            failureMessage = "Validation could not complete. The source and converted RDF have been retained."
            job.status("validating", "Validating against the local core and ${job.format().label} SHACL shapes.")
            validate(job)
            failureMessage = "The RDF store could not verify this import. Earlier imports are unchanged; retry the upload."
            job.status("loading", "Loading this version into RDF4J and verifying its complete dataset.")
            val prepared = RdfStore.prepare(job, canonical)
            canonical.clear(); store.publish(prepared)
            job.status("ready", if (job.get("validation.status") == "nonconforming") "Imported with validation findings. Review the SHACL report." else "Imported and verified in RDF4J.")
            snapshots.ensure(job)
        } catch (failure: Exception) {
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            System.err.printf("Import %s failed during %s (%s).%n", job.id(), job.get("status"), failure.javaClass.simpleName)
            try { store.cleanup(job) } catch (cleanupFailure: Exception) { System.err.println("Scoped graph cleanup could not complete for import ${job.id()}") }
            try {
                val message = if (failure is RdfStore.CanonicalReadException || failure is ProcessLimitException) failure.message else failureMessage
                job.change { props ->
                    if (props.getProperty("status") == "validating") {
                        props.setProperty("validation.status", "error"); props.setProperty("validation.message", "Validation did not finish successfully.")
                    }
                    props.setProperty("status", "failed"); props.setProperty("message", message)
                }
            } catch (metadataFailure: IOException) { System.err.println("Failed to persist import failure ${job.id()}") }
        } finally { capacity.release() }
    }
    private fun validate(job: Job) {
        val pending = job.directory.resolve("report.ttl.pending")
        val arguments = mutableListOf("validate", "--input", job.artifact("rdf").toString())
        for (shape in job.format().shapes()) arguments.addAll(listOf("--shapes", job.directory.resolve("semantic-assets").resolve(shape).toString()))
        for (ontology in job.format().ontologies()) arguments.addAll(listOf("--ontology", job.directory.resolve("semantic-assets").resolve(ontology).toString()))
        arguments.addAll(listOf("--offline", "--report", pending.toString()))
        val result = run(job, "validation.log", arguments, pending, 16L * 1024 * 1024, config.validationTimeout, VALIDATION_HEAP_MIB)
        if (result != 0 && result != 1) throw IOException("Validator execution failed")
        if (Files.readString(job.directory.resolve("validation.log")).contains("VACUOUS")) throw IOException("No validation constraints matched the data")
        acceptValidationReport(pending, job.artifact("report"), result)
        job.change { props ->
            props.setProperty("validation.status", if (result == 0) "conforms" else "nonconforming")
            props.setProperty("validation.message", if (result == 0) "The model conforms to the selected SHACL shapes." else "SHACL found modelling issues. The report is available for review.")
        }
    }
    private fun run(job: Job, logName: String, arguments: List<String>, output: Path, maxOutput: Long, timeout: Duration, heapMiB: Int): Int {
        val log = job.directory.resolve(logName)
        val command = mutableListOf(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx${heapMiB}m",
            "-DPLANTUML_SECURITY_PROFILE=SANDBOX", "-Djava.awt.headless=true", "-jar", job.format().converter(config.converter).toString())
        command.addAll(arguments)
        val builder = ProcessBuilder(command).directory(job.directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile())
        builder.environment().clear()
        builder.environment().putAll(mapOf("LANG" to "C.UTF-8", "LC_ALL" to "C.UTF-8", "PATH" to "${Path.of(System.getProperty("java.home"), "bin") }:/usr/bin:/bin"))
        val process = builder.start(); currentProcess = process
        val started = System.nanoTime(); val validation = arguments.first() == "validate"
        try {
            while (!process.waitFor(200, TimeUnit.MILLISECONDS)) checkProcessLimits(System.nanoTime() - started, timeout, Files.size(log),
                if (Files.exists(output)) Files.size(output) else 0, maxOutput, validation)
            checkProcessLimits(System.nanoTime() - started, timeout, Files.size(log), if (Files.exists(output)) Files.size(output) else 0, maxOutput, validation)
            return process.exitValue()
        } finally {
            if (process.isAlive) { process.descendants().forEach { it.destroyForcibly() }; process.destroyForcibly(); process.waitFor(5, TimeUnit.SECONDS) }
            currentProcess = null
        }
    }
    override fun close() {
        worker.shutdownNow()
        currentProcess?.let { process -> process.descendants().forEach { it.destroyForcibly() }; process.destroyForcibly() }
        try { worker.awaitTermination(5, TimeUnit.SECONDS) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
        snapshots.close(); store.close()
    }
    companion object {
        const val MAX_PROCESS_LOG_BYTES = 8L * 1024 * 1024
        const val CONVERSION_HEAP_MIB = 512
        const val VALIDATION_HEAP_MIB = 1024
        @JvmStatic @Throws(IOException::class)
        fun acceptValidationReport(pending: Path, destination: Path, exitCode: Int) {
            if (exitCode != 0 && exitCode != 1) throw IOException("Validator execution failed")
            if (!Files.exists(pending)) {
                if (exitCode == 1) throw IOException("Nonconforming validation did not produce its report")
                return
            }
            Files.newInputStream(pending).use { input ->
                val report = Rio.parse(input, "", RDFFormat.TURTLE)
                val conforms = Models.objectLiteral(report.filter(null, SHACL.CONFORMS, null)).orElseThrow().booleanValue()
                if (conforms != (exitCode == 0)) throw IOException("Report contradicts validation exit status")
            }
            Files.move(pending, destination, StandardCopyOption.ATOMIC_MOVE)
        }
        @JvmStatic @Throws(ProcessLimitException::class)
        fun checkProcessLimits(elapsedNanos: Long, timeout: Duration, logBytes: Long, outputBytes: Long, maxOutputBytes: Long, validation: Boolean) {
            val stage = if (validation) "Validation" else "Conversion"
            val retained = ". The source and available artifacts have been retained."
            if (elapsedNanos > timeout.toNanos()) throw ProcessLimitException("$stage exceeded the local time limit (${timeout.toSeconds()} seconds)$retained")
            if (logBytes > MAX_PROCESS_LOG_BYTES) throw ProcessLimitException("$stage exceeded the local log limit ($MAX_PROCESS_LOG_BYTES bytes)$retained")
            if (outputBytes > maxOutputBytes) throw ProcessLimitException("$stage exceeded the local output limit ($maxOutputBytes bytes)$retained")
        }
    }
}
