package org.linkedarchi.platform

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Derived, immutable artifacts. Failures never change an import or its RDF graphs. */
class GraphSnapshots @JvmOverloads constructor(private val python: String = System.getenv("GRAPH_PROJECTOR_PYTHON") ?: "/opt/linked-archi/python/bin/python") : AutoCloseable {
    private val worker = ThreadPoolExecutor(1, 1, 0, TimeUnit.MILLISECONDS, ArrayBlockingQueue(8), Thread.ofPlatform().name("snapshot-worker").factory())
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var process: Process? = null
    fun backfill(jobs: Collection<Job>) {
        val selected = jobs.filter { it.get("status") == "ready" && !ready(it) }.filter { pending.add(it.id()) }
        if (selected.isNotEmpty()) worker.execute { selected.forEach(::generate) }
    }
    fun ensure(job: Job) {
        if (job.get("status") != "ready" || ready(job) || job.id() in failed || !pending.add(job.id())) return
        try { worker.execute { generate(job) } } catch (busy: RejectedExecutionException) { pending.remove(job.id()) }
    }
    fun status(job: Job): Map<String, Any> {
        ensure(job)
        val state = when { ready(job) -> "ready"; job.id() in failed -> "failed"; else -> "pending" }
        return mapOf("importId" to job.id(), "status" to state, "message" to when (state) {
            "ready" -> "Snapshot available."
            "failed" -> "Snapshot generation failed. The imported RDF is unchanged. Check snapshot.log and restart the app to retry."
            else -> "Preparing a graph snapshot from the stored RDF. Refresh the dataset shortly."
        }, "links" to if (state == "ready") mapOf("graph" to "/api/imports/${job.id()}/graph.json", "details" to "/api/imports/${job.id()}/details.json") else emptyMap())
    }
    private fun generate(job: Job) {
        val staging = job.directory.resolve(".$VERSION-pending")
        try {
            if (Thread.currentThread().isInterrupted) throw InterruptedException()
            if (ready(job)) return
            clear(staging); Files.createDirectory(staging)
            val log = job.directory.resolve("snapshot.log")
            val command = mutableListOf(python, "-m", "linked_archi_graph", "--data", job.artifact("rdf").toString(),
                "--out", staging.toString(), "--dataset-id", job.id(), "--revision", "import:${job.id()}", "--memory-limit-mib", "768")
            if (job.format() != InputFormat.ARCHIMATE) command.addAll(listOf("--warning",
                "This import uses the ${job.format().label} converter subset; full source-count equivalence is not verified. " +
                    "${job.get("conversion.warnings")} converter warnings were recorded. The original source is retained."))
            val builder = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile())
            builder.environment().clear(); builder.environment()["LANG"] = "C.UTF-8"
            val child = builder.start()
            process = child
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120)
            while (!child.waitFor(200, TimeUnit.MILLISECONDS)) checkLimits(staging, log, deadline)
            checkLimits(staging, log, deadline)
            if (child.exitValue() != 0) throw IOException("Projector failed")
            publish(staging, job.directory.resolve(VERSION))
        } catch (failure: Exception) {
            failed.add(job.id())
            if (failure is InterruptedException) Thread.currentThread().interrupt()
            System.err.println("Graph snapshot failed for import ${job.id()} (${failure.javaClass.simpleName}). RDF is unchanged.")
        } finally {
            process?.let { if (it.isAlive) { it.descendants().forEach { descendant -> descendant.destroyForcibly() }; it.destroyForcibly() } }
            process = null
            try { clear(staging) } catch (ignored: IOException) { }
            pending.remove(job.id())
        }
    }
    override fun close() {
        worker.shutdownNow()
        process?.let { it.descendants().forEach { descendant -> descendant.destroyForcibly() }; it.destroyForcibly() }
        try { worker.awaitTermination(5, TimeUnit.SECONDS) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
    }
    companion object {
        const val VERSION = "graph-snapshot-v1"
        const val MAX_BYTES = 64L * 1024 * 1024
        @JvmStatic fun artifact(job: Job, name: String): Path {
            require(name in setOf("graph.json", "details.json")) { "Invalid snapshot artifact" }
            return job.directory.resolve(VERSION).resolve(name)
        }
        @JvmStatic fun ready(job: Job) = Files.isRegularFile(artifact(job, "graph.json")) && Files.isRegularFile(artifact(job, "details.json"))
        @JvmStatic @Throws(IOException::class)
        fun publish(staging: Path, destination: Path) {
            for (name in listOf("graph.json", "details.json")) {
                val file = staging.resolve(name)
                if (!Files.isRegularFile(file) || Files.size(file) == 0L || Files.size(file) > MAX_BYTES) throw IOException("Incomplete or oversized snapshot pair")
            }
            // Both artifacts become visible together.
            Files.move(staging, destination, StandardCopyOption.ATOMIC_MOVE)
        }
        private fun checkLimits(staging: Path, log: Path, deadline: Long) {
            if (System.nanoTime() > deadline || Files.size(log) > ImportService.MAX_PROCESS_LOG_BYTES) throw IOException("Snapshot process limit")
            Files.list(staging).use { files -> for (file in files.toList()) if (Files.size(file) > MAX_BYTES) throw IOException("Snapshot output limit") }
        }
        private fun clear(directory: Path) {
            if (!Files.exists(directory)) return
            Files.list(directory).use { files -> for (file in files.toList()) Files.delete(file) }
            Files.delete(directory)
        }
    }
}
