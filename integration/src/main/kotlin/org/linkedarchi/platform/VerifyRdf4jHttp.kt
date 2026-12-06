package org.linkedarchi.platform

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.StringReader
import java.nio.file.Files
import java.nio.file.Path
import org.eclipse.rdf4j.common.transaction.IsolationLevels
import org.eclipse.rdf4j.model.*
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.eclipse.rdf4j.model.vocabulary.XSD
import org.eclipse.rdf4j.query.resultio.TupleQueryResultFormat
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.http.HTTPRepository
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.Rio
import org.eclipse.rdf4j.rio.turtle.TurtleWriterSettings

/** Fixture acceptance check for an existing isolated RDF4J Server repository. */
object VerifyRdf4jHttp {
    private const val CORE = "https://meta.linked.archi/core#"
    private const val ARCHIMATE = "https://meta.linked.archi/archimate3/onto#"
    private const val MODEL = "https://model.example.org/workspaces/demo/archimate/commerce"
    private const val PROOF = "https://model.example.org/integration-proof/"
    private val VF = SimpleValueFactory.getInstance()
    private val SEMANTIC = iri(MODEL + "/graph/semantic")
    private val GRAPH_A = iri(PROOF + "graph/a")
    private val GRAPH_B = iri(PROOF + "graph/b")
    private val STATE_GRAPH = iri(PROOF + "graph/state")
    private val REMOVED = iri(PROOF + "removed")
    private val RETAINED = iri(PROOF + "retained")
    private val BEFORE_KILL = iri(PROOF + "committed-before-kill")
    private val ROLLED_BACK = iri(PROOF + "rolled-back")
    private val MARKER_VALUE = VF.createLiteral("transaction marker")
    private val DECIMAL = VF.createLiteral("020.00", XSD.DECIMAL)
    private val INTEGER = VF.createLiteral("007", XSD.INTEGER)
    private val DIRECTIONAL = VF.createLiteral("مرحبا", "ar", Literal.BaseDirection.RTL)

    @JvmStatic fun main(arguments: Array<String>) {
        require(arguments.size == 4, "Usage: java -jar rdf4j-http-proof.jar <server-url> <repository-id> <model.trig> <seed|check|commit-before-kill|after-kill|recovered>")
        val mode = arguments[3]
        require(mode in setOf("seed", "check", "commit-before-kill", "after-kill", "recovered"), "Unknown mode: $mode")
        val canonical = Files.newInputStream(Path.of(arguments[2])).use { Rio.parse(it, "", RDFFormat.TRIG) }
        require(canonical.contexts() == setOf(SEMANTIC, iri(MODEL + "/graph/model"), iri(MODEL + "/graph/views"), iri(MODEL + "/graph/provenance")),
            "Input is not the converter fixture with its four expected graph roles")
        val base = LinkedHashModel(canonical); base.addAll(syntheticFixture())
        val contextsFixture = contextFixture(); base.addAll(contextsFixture); base.addAll(contextMapping(contextsFixture).toStorage(contextsFixture))
        val initial = LinkedHashModel(base).apply { add(REMOVED, RDF.VALUE, MARKER_VALUE, STATE_GRAPH) }
        val committed = LinkedHashModel(base).apply { add(RETAINED, RDF.VALUE, MARKER_VALUE, STATE_GRAPH) }
        val afterKill = LinkedHashModel(base).apply { add(BEFORE_KILL, RDF.VALUE, MARKER_VALUE, STATE_GRAPH) }
        val expectBeforeKillCommit = mode in setOf("commit-before-kill", "after-kill", "recovered")
        val expected = if (expectBeforeKillCommit) afterKill else committed
        val repository = HTTPRepository(arguments[0], arguments[1])
        // N-Quads preserves numeric spellings and literal direction; binary tuple results preserve direction too.
        repository.setPreferredRDFFormat(RDFFormat.NQUADS)
        repository.setPreferredTupleQueryResultFormat(TupleQueryResultFormat.BINARY); repository.init()
        try {
            if (mode == "seed") {
                seed(repository, initial)
                repository.connection.use { verify(it, initial, canonical); rollbackProbe(it, initial); commitProbe(it, RETAINED, REMOVED) }
            } else if (mode == "commit-before-kill") repository.connection.use {
                verify(it, committed, canonical); commitProbe(it, BEFORE_KILL, RETAINED)
            }
            repository.connection.use { connection ->
                verify(connection, expected, canonical)
                val expectedMarker = if (expectBeforeKillCommit) BEFORE_KILL else RETAINED
                require(connection.hasStatement(expectedMarker, RDF.VALUE, MARKER_VALUE, false, STATE_GRAPH), "Committed insertion is missing")
                require(!connection.hasStatement(REMOVED, RDF.VALUE, MARKER_VALUE, false, STATE_GRAPH), "Committed deletion was not retained")
                if (expectBeforeKillCommit) require(!connection.hasStatement(RETAINED, RDF.VALUE, MARKER_VALUE, false, STATE_GRAPH), "Deletion committed immediately before SIGKILL was not retained")
                require(!connection.hasStatement(ROLLED_BACK, null, null, false, STATE_GRAPH), "Rolled-back insertion survived")
            }
        } finally { repository.shutDown() }
        println("RDF4J HTTP $mode passed: ${canonical.size} canonical + ${expected.size - canonical.size} synthetic/state statements, " +
            "${expected.contexts().size} contexts (including default and blank-node graphs), exact literal terms, shared blank node, capabilities, " +
            "RDF 1.2 triple-term SPARQL and committed insert/delete state.")
        if (mode == "seed") println("HTTP transactions used SNAPSHOT_READ; insert/delete rollback restored the full dataset.")
    }
    private fun syntheticFixture(): Model = LinkedHashModel().apply {
        val shared = VF.createBNode("shared-across-two-graphs")
        add(iri(PROOF + "anchor-a"), iri(PROOF + "shared"), shared, GRAPH_A)
        add(shared, iri(PROOF + "decimal"), DECIMAL, GRAPH_A); add(shared, iri(PROOF + "integer"), INTEGER, GRAPH_A)
        add(shared, RDFS.LABEL, DIRECTIONAL, GRAPH_A)
        add(iri(PROOF + "anchor-b"), iri(PROOF + "shared"), shared, GRAPH_B)
        add(shared, RDFS.LABEL, VF.createLiteral("shared node", "en"), GRAPH_B)
    }
    private fun contextFixture(): Model {
        val text = buildString {
            for (name in listOf("dataset", "rdf12")) {
                VerifyRdf4jHttp::class.java.getResourceAsStream("/compatibility/$name.trig").use { input ->
                    require(input != null, "Missing synthetic context fixture")
                    append(input!!.readAllBytes().toString(Charsets.UTF_8)); append('\n')
                }
            }
        }
        return Rio.parse(StringReader(text), "", RDFFormat.TRIG)
    }
    private fun contextMapping(canonical: Model): DatasetGraphMapping {
        val bindings = canonical.contexts().mapIndexed { index, context -> DatasetGraphMapping.Binding(context, iri(PROOF + "mapped/" + index), "asserted") }
        return DatasetGraphMapping.fromProperties(DatasetGraphMapping(bindings).properties(), PROOF + "mapped/")
    }
    private fun verifyContextMapping(connection: RepositoryConnection) {
        try {
            val canonical = contextFixture(); val mapping = contextMapping(canonical)
            val graphs = mapping.bindings().map { it.storage as Resource }.toTypedArray()
            val stored = LinkedHashModel()
            connection.getStatements(null, null, null, false, *graphs).use { rows -> while (rows.hasNext()) stored.add(rows.next()) }
            val restored = mapping.toCanonical(stored)
            require(DatasetVerifier.isomorphic(canonical, restored), "Manifest restoration changed logical contexts or graph-node identity")
            for (format in listOf(RDFFormat.TRIG, RDFFormat.NQUADS)) {
                val output = ByteArrayOutputStream(); val writer = Rio.createWriter(format, output)
                writer.writerConfig.set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false); Rio.write(restored, writer)
                require(DatasetVerifier.isomorphic(canonical, Rio.parse(ByteArrayInputStream(output.toByteArray()), "", format)), "Export lost RDF dataset terms")
            }
            val query = connection.prepareTupleQuery("""
                    PREFIX ex: <https://example.org/compatibility/>
                    SELECT ?shared ?g WHERE {
                        GRAPH ?g { ?shared ex:label "One node across three contexts" . ?g ex:self ?g }
                        FILTER(isBlank(?shared) && isBlank(?g))
                    }
                    """.trimIndent())
            query.evaluate().use { rows ->
                require(rows.hasNext(), "SPARQL lost the blank-node graph identity join"); rows.next()
                require(!rows.hasNext(), "Unexpected blank-node graph join multiplicity")
            }
            val defaults = connection.prepareTupleQuery("""
                    PREFIX ex: <https://example.org/compatibility/>
                    SELECT ?shared ?g WHERE { ex:root ex:shared ?shared ; ex:graph ?g }
                    """.trimIndent())
            val defaultScope = org.eclipse.rdf4j.query.impl.SimpleDataset()
            defaultScope.addDefaultGraph(org.eclipse.rdf4j.model.vocabulary.RDF4J.NIL); defaults.dataset = defaultScope
            defaults.evaluate().use { rows ->
                require(rows.hasNext(), "Explicit default graph query returned no data")
                val row = rows.next()
                require(row.getValue("shared").isBNode && row.getValue("g").isBNode, "Default graph query leaked mapped terms")
                require(!rows.hasNext(), "Explicit default graph query leaked other contexts")
            }
        } catch (failure: IOException) { throw IllegalStateException("Could not read context fixture", failure) }
    }
    private fun seed(repository: HTTPRepository, initial: Model) {
        repository.connection.use { connection ->
            require(connection.isEmpty, "Seed requires an empty isolated test repository; refusing to overwrite it")
            val bytes = ByteArrayOutputStream(); val writer = Rio.createWriter(RDFFormat.TRIG, bytes)
            writer.writerConfig.set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false); Rio.write(initial, writer)
            connection.begin(IsolationLevels.SNAPSHOT_READ)
            try {
                ByteArrayInputStream(bytes.toByteArray()).use { connection.add(it, "", RDFFormat.TRIG); connection.commit() }
            } finally { if (connection.isActive) connection.rollback() }
        }
    }
    private fun verify(connection: RepositoryConnection, expected: Model, canonical: Model) {
        assertDataset(connection, expected); verifyCapabilities(connection); verifyRelationships(connection, canonical)
        verifySyntheticTerms(connection); verifyContextMapping(connection)
    }
    private fun assertDataset(connection: RepositoryConnection, expected: Model) {
        val actual = LinkedHashModel()
        connection.getStatements(null, null, null, false).use { statements -> while (statements.hasNext()) actual.add(statements.next()) }
        require(DatasetVerifier.isomorphic(expected, actual), "HTTP dataset differs, including literal spelling, graph placement or blank-node identity: expected ${expected.size} statements, got ${actual.size}")
    }
    private fun verifyCapabilities(connection: RepositoryConnection) {
        val query = connection.prepareTupleQuery("""
                SELECT ?capability WHERE { GRAPH ?graph { ?capability a <%s> } }
                """.trimIndent().format(ARCHIMATE + "Capability"))
        query.setBinding("graph", SEMANTIC)
        val capabilities = hashSetOf<Resource>()
        query.evaluate().use { rows -> while (rows.hasNext()) require(capabilities.add(rows.next().getValue("capability") as Resource), "Duplicate capability query row") }
        require(capabilities == setOf(element("commerce"), element("billing"), element("fulfilment"), element("customer-data")), "HTTP capability query changed the fixture capability identities")
        query.setBinding("graph", iri(MODEL + "/graph/model"))
        query.evaluate().use { require(!it.hasNext(), "Graph-scoped query leaked capabilities from the semantic graph") }
    }
    private fun verifyRelationships(connection: RepositoryConnection, canonical: Model) {
        val query = connection.prepareTupleQuery("""
                PREFIX arch: <%s>
                PREFIX rdf: <%s>
                SELECT ?relationship ?term ?source ?predicate ?target ?qualifiedSource ?qualifiedTarget WHERE {
                    GRAPH ?graph {
                        ?relationship a arch:QualifiedRelationship ;
                            arch:source ?qualifiedSource ; arch:target ?qualifiedTarget ; rdf:reifies ?term .
                        FILTER(isTRIPLE(?term))
                        BIND(SUBJECT(?term) AS ?source)
                        BIND(PREDICATE(?term) AS ?predicate)
                        BIND(OBJECT(?term) AS ?target)
                        ?source ?predicate ?target .
                    }
                }
                """.trimIndent().format(CORE, RDF.NAMESPACE))
        query.setBinding("graph", SEMANTIC)
        val relationships = hashSetOf<Resource>(); val parents = hashSetOf<Resource>()
        query.evaluate().use { rows ->
            while (rows.hasNext()) {
                val row = rows.next(); val relationship = row.getValue("relationship") as Resource
                require(relationships.add(relationship), "Duplicate relationship query row")
                require(row.getValue("term") is TripleTerm, "HTTP tuple result lost its RDF 1.2 triple term")
                require(canonical.contains(relationship, RDF.REIFIES, row.getValue("term"), SEMANTIC), "HTTP tuple result changed the canonical reified triple")
                val term = row.getValue("term") as TripleTerm
                require(term.subject == row.getValue("source") && term.predicate == row.getValue("predicate") && term.`object` == row.getValue("target"), "SPARQL triple-term accessor functions returned different components")
                require(row.getValue("source") == row.getValue("qualifiedSource") && row.getValue("target") == row.getValue("qualifiedTarget"), "HTTP query returned inconsistent qualified endpoints")
                if (row.getValue("target") == element("customer-data")) parents.add(row.getValue("source") as Resource)
            }
        }
        val expected = canonical.filter(null, RDF.TYPE, iri(CORE + "QualifiedRelationship"), SEMANTIC).subjects()
        require(expected.size == 4 && relationships == expected, "HTTP did not query all four relationships")
        require(parents == setOf(element("billing"), element("fulfilment")), "HTTP hierarchy query lost either distinct parent of Customer information management")
    }
    private fun verifySyntheticTerms(connection: RepositoryConnection) {
        val query = connection.prepareTupleQuery("""
                SELECT ?shared ?decimal ?integer ?directional WHERE {
                    GRAPH ?a {
                        <%sanchor-a> <%sshared> ?shared .
                        ?shared <%sdecimal> ?decimal ; <%sinteger> ?integer ; <%s> ?directional .
                    }
                    GRAPH ?b { <%sanchor-b> <%sshared> ?shared }
                    FILTER(isBlank(?shared))
                }
                """.trimIndent().format(PROOF, PROOF, PROOF, PROOF, RDFS.LABEL, PROOF, PROOF))
        query.setBinding("a", GRAPH_A); query.setBinding("b", GRAPH_B)
        query.evaluate().use { rows ->
            require(rows.hasNext(), "HTTP cross-graph join lost the shared blank node")
            val row = rows.next()
            require(DECIMAL == row.getValue("decimal"), "HTTP normalized the decimal lexical form 020.00")
            require(INTEGER == row.getValue("integer"), "HTTP normalized the integer lexical form 007")
            require(DIRECTIONAL == row.getValue("directional"), "HTTP changed the directional language literal")
            require((row.getValue("directional") as Literal).baseDirection == Literal.BaseDirection.RTL, "HTTP tuple result lost the literal's RTL direction")
            require(!rows.hasNext(), "Shared blank node fixture returned extra rows")
        }
    }
    private fun rollbackProbe(connection: RepositoryConnection, expected: Model) {
        connection.begin(IsolationLevels.SNAPSHOT_READ)
        try {
            updateMarkers(connection, ROLLED_BACK, REMOVED)
            require(connection.hasStatement(ROLLED_BACK, RDF.VALUE, MARKER_VALUE, false, STATE_GRAPH) &&
                !connection.hasStatement(REMOVED, RDF.VALUE, MARKER_VALUE, false, STATE_GRAPH), "HTTP insert/delete effects were not visible inside the transaction")
        } finally { connection.rollback() }
        assertDataset(connection, expected)
    }
    private fun commitProbe(connection: RepositoryConnection, inserted: IRI, deleted: IRI) {
        connection.begin(IsolationLevels.SNAPSHOT_READ)
        try { updateMarkers(connection, inserted, deleted); connection.commit() } finally { if (connection.isActive) connection.rollback() }
    }
    private fun updateMarkers(connection: RepositoryConnection, inserted: IRI, deleted: IRI) {
        connection.prepareUpdate("""
                INSERT DATA { GRAPH <%s> { <%s> <%s> "transaction marker" } } ;
                DELETE DATA { GRAPH <%s> { <%s> <%s> "transaction marker" } }
                """.trimIndent().format(STATE_GRAPH, inserted, RDF.VALUE, STATE_GRAPH, deleted, RDF.VALUE)).execute()
    }
    private fun element(id: String) = iri("$MODEL/element/$id")
    private fun iri(value: String): IRI = VF.createIRI(value)
    private fun require(condition: Boolean, message: String) { if (!condition) throw IllegalStateException(message) }
}
