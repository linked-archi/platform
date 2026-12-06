package org.linkedarchi.platform

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Properties
import org.eclipse.rdf4j.common.transaction.IsolationLevels
import org.eclipse.rdf4j.http.client.SharedHttpClientSessionManager
import org.eclipse.rdf4j.http.client.spi.RDF4JHttpClientConfig
import org.eclipse.rdf4j.model.*
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.query.resultio.TupleQueryResultFormat
import org.eclipse.rdf4j.repository.http.HTTPRepository
import org.eclipse.rdf4j.rio.*
import org.eclipse.rdf4j.rio.helpers.StatementCollector
import org.eclipse.rdf4j.rio.turtle.TurtleWriterSettings

class RdfStore(server: String, repositoryId: String) : AutoCloseable {
    private val sessions = SharedHttpClientSessionManager()
    private val repository: HTTPRepository
    @JvmRecord data class Prepared(val expected: Model, val contexts: Array<Resource>, val payload: Path)
    class CanonicalReadException(message: String) : IOException(message)
    private class StatementLimitException : RDFHandlerException("Local RDF statement limit reached")
    init {
        sessions.setHttpClientConfig(RDF4JHttpClientConfig.newBuilder().connectTimeoutMs(5_000)
            .connectionRequestTimeoutMs(5_000).socketTimeoutMs(30_000)
            .maxConnectionsPerRoute(4).maxConnectionsTotal(8).followRedirects(false).build())
        repository = HTTPRepository(server, repositoryId)
        repository.setHttpClientSessionManager(sessions)
        repository.setPreferredRDFFormat(RDFFormat.NQUADS)
        repository.setPreferredTupleQueryResultFormat(TupleQueryResultFormat.BINARY)
        repository.init()
    }
    @Throws(IOException::class)
    fun publish(prepared: Prepared) {
        repository.connection.use { connection ->
            connection.begin(IsolationLevels.SNAPSHOT_READ)
            try {
                Files.newInputStream(prepared.payload).use { input ->
                    if (connection.size(*prepared.contexts) != 0L) throw IOException("Import graph identifiers already exist")
                    connection.add(input, "", RDFFormat.TRIG)
                    connection.commit()
                }
            } finally { if (connection.isActive) connection.rollback() }
        }
        // One response preserves shared blank node identity across all contexts.
        repository.connection.use { connection ->
            connection.getStatements(null, null, null, false, *prepared.contexts).use { rows ->
                val actual = LinkedHashModel()
                while (rows.hasNext()) {
                    if (actual.size > prepared.expected.size) throw IOException("Stored import has extra statements")
                    actual.add(rows.next())
                }
                if (!DatasetVerifier.isomorphic(prepared.expected, actual)) throw IOException("Committed RDF differs from the import dataset")
            }
        }
    }
    @Throws(IOException::class)
    fun semanticModel(job: Job): Model {
        val contexts = semanticContexts(job)
        val model = LinkedHashModel()
        repository.connection.use { connection ->
            connection.getStatements(null, null, null, false, *contexts).use { statements ->
                while (statements.hasNext()) {
                    if (model.size >= MAX_STATEMENTS) throw IOException("Model view exceeds the local RDF limit")
                    model.add(statements.next())
                }
            }
        }
        return model
    }
    @Throws(IOException::class)
    fun cleanup(job: Job) {
        val path = job.directory.resolve("graph-manifest.properties")
        if (!Files.isRegularFile(path)) return
        val manifest = Properties()
        Files.newInputStream(path).use { manifest.load(it) }
        val count = manifest.getProperty("graph.count", "0").toInt()
        if (count !in 1..32 || job.id() != manifest.getProperty("importId")) throw IOException("Invalid cleanup manifest")
        val contexts = Array<Resource>(count) { i ->
            val graph = manifest.getProperty("graph.$i.version", "")
            if (graph != graphPrefix(job) + i) throw IOException("Cleanup graph is outside this import")
            iri(graph)
        }
        repository.connection.use { connection ->
            connection.begin(IsolationLevels.SNAPSHOT_READ)
            try { connection.clear(*contexts); connection.commit() }
            finally { if (connection.isActive) connection.rollback() }
        }
    }
    override fun close() { try { repository.shutDown() } finally { sessions.shutDown() } }
    companion object {
        const val MAX_RDF_BYTES = 64L * 1024 * 1024
        const val MAX_STATEMENTS = 500_000
        private const val CORE = "https://meta.linked.archi/core#"
        @JvmStatic @JvmOverloads @Throws(IOException::class)
        fun readCanonical(file: Path, maxBytes: Long = MAX_RDF_BYTES, maxStatements: Int = MAX_STATEMENTS): Model {
            require(maxBytes > 0 && maxStatements > 0) { "RDF limits must be positive" }
            if (Files.size(file) > maxBytes) throw CanonicalReadException("The converted RDF exceeds the local byte limit ($maxBytes bytes). The source and converted RDF have been retained.")
            val model = LinkedHashModel()
            val parser = Rio.createParser(RDFFormat.TRIG)
            parser.setRDFHandler(object : StatementCollector(model) {
                override fun handleStatement(statement: Statement) {
                    if (model.size >= maxStatements && !model.contains(statement)) throw StatementLimitException()
                    super.handleStatement(statement)
                }
            })
            try { Files.newInputStream(file).use { parser.parse(it, "") } }
            catch (exceeded: StatementLimitException) { throw CanonicalReadException("The converted RDF exceeds the local statement limit ($maxStatements statements). The source and converted RDF have been retained.") }
            catch (invalid: RDFParseException) { throw CanonicalReadException("The converted RDF could not be parsed as TriG. The source and converted RDF have been retained.") }
            return model
        }
        @JvmStatic fun counts(model: Model): Map<String, Long> = linkedMapOf(
            "statements" to model.size.toLong(), "elements" to count(model, CORE + "Element"),
            "relationships" to count(model, CORE + "QualifiedRelationship"), "capabilities" to count(model, "https://meta.linked.archi/archimate3/onto#Capability"),
            "views" to count(model, CORE + "View"), "graphs" to model.contexts().size.toLong())
        private fun count(model: Model, type: String): Long = model.filter(null, RDF.TYPE, iri(type)).subjects().size.toLong()
        @JvmStatic @Throws(IOException::class)
        fun prepare(job: Job, canonical: Model): Prepared {
            if (canonical.contexts().isEmpty() || canonical.contexts().size > 32 || canonical.contexts().any { it !is IRI })
                throw IOException("Converter output must contain named IRI graphs")
            val bindings = canonical.contexts().sortedBy { it.stringValue() }.mapIndexed { index, context ->
                val original = context.stringValue()
                // The converter knows its role convention; consumers use this saved role.
                val role = when {
                    original.endsWith("/graph/semantic") || original.contains("/graph/semantic/") -> "asserted"
                    original.endsWith("/graph/views") -> "views"
                    else -> "metadata"
                }
                DatasetGraphMapping.Binding(context, iri(graphPrefix(job) + index), role)
            }
            val mapping = DatasetGraphMapping(bindings)
            val manifest = mapping.properties().apply { setProperty("importId", job.id()); setProperty("modelId", job.get("modelId")) }
            val remapped = mapping.toStorage(canonical)
            RdfExportCapabilities.requireLossless(remapped, RDFFormat.TRIG)
            val temporary = job.directory.resolve("store.trig.pending"); val payload = job.directory.resolve("store.trig")
            Files.newOutputStream(temporary).use { output ->
                val writer = Rio.createWriter(RDFFormat.TRIG, output)
                writer.writerConfig.set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false)
                Rio.write(remapped, writer)
            }
            Files.move(temporary, payload, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            // Persist before any mutation, including a commit whose response is lost.
            Job.atomicProperties(job.directory.resolve("graph-manifest.properties"), manifest)
            return Prepared(remapped, bindings.map { it.storage as Resource }.toTypedArray(), payload)
        }
        @JvmStatic @Throws(IOException::class)
        fun semanticContexts(job: Job): Array<Resource> {
            val manifest = Properties()
            Files.newInputStream(job.directory.resolve("graph-manifest.properties")).use { manifest.load(it) }
            try {
                val count = manifest.getProperty("graph.count", "0").toInt()
                require(count in 1..32 && job.id() == manifest.getProperty("importId") && job.get("modelId") == manifest.getProperty("modelId")) { "Invalid import manifest" }
                if (manifest.containsKey("mapping.version")) {
                    val asserted = DatasetGraphMapping.fromProperties(manifest, graphPrefix(job)).bindings()
                        .filter { it.role == "asserted" }.map { it.storage as Resource }
                    require(asserted.isNotEmpty()) { "No asserted graph in import manifest" }
                    return asserted.toTypedArray()
                }
                // Compatibility with existing imports; no rewrite of user data.
                val contexts = mutableListOf<Resource>()
                for (index in 0 until count) {
                    val original = manifest.getProperty("graph.$index.original", "")
                    val stored = manifest.getProperty("graph.$index.version", "")
                    require(stored == graphPrefix(job) + index && original.isNotBlank()) { "Invalid graph mapping" }
                    if (original.endsWith("/graph/semantic") || original.contains("/graph/semantic/")) contexts.add(iri(stored))
                }
                require(contexts.isNotEmpty()) { "No semantic graph in import manifest" }
                return contexts.toTypedArray()
            } catch (invalid: IllegalArgumentException) { throw IOException("Invalid stored model manifest", invalid) }
        }
        private fun graphPrefix(job: Job) = "https://model.localhost/imports/${job.id()}/graphs/"
        private fun iri(value: String): IRI = SimpleValueFactory.getInstance().createIRI(value)
    }
}
