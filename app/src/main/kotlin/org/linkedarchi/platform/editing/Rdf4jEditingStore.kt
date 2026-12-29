package org.linkedarchi.platform.editing

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.HexFormat
import org.eclipse.rdf4j.common.transaction.IsolationLevel
import org.eclipse.rdf4j.common.transaction.IsolationLevels
import org.eclipse.rdf4j.http.client.SharedHttpClientSessionManager
import org.eclipse.rdf4j.http.client.spi.RDF4JHttpClientConfig
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.Resource
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.XSD
import org.eclipse.rdf4j.query.resultio.TupleQueryResultFormat
import org.eclipse.rdf4j.repository.Repository
import org.eclipse.rdf4j.repository.RepositoryConnection
import org.eclipse.rdf4j.repository.RepositoryException
import org.eclipse.rdf4j.repository.http.HTTPRepository
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.Rio
import org.eclipse.rdf4j.rio.turtle.TurtleWriterSettings
import org.linkedarchi.platform.DatasetVerifier

/** Editing records and materialized versions share one RDF4J repository and transaction boundary. */
internal class Rdf4jEditingStore private constructor(
    private val repository: Repository,
    private val sessions: SharedHttpClientSessionManager?,
) : EditingStore {
    constructor(server: String, repo: String) : this(HTTPRepository(server, repo), newSessions())

    /** Takes ownership of the supplied repository. */
    constructor(repository: Repository) : this(repository, null)

    init {
        try {
            if (repository is HTTPRepository) {
                if (sessions != null) repository.setHttpClientSessionManager(sessions)
                repository.setPreferredRDFFormat(RDFFormat.NQUADS)
                repository.setPreferredTupleQueryResultFormat(TupleQueryResultFormat.BINARY)
            }
            repository.init()
        } catch (failure: RuntimeException) {
            sessions?.shutDown()
            throw failure
        }
    }

    override fun model(key: ModelKey): ModelDefinition? = repository.connection.use {
        it.modelDefinition(key)
    }

    override fun provision(key: ModelKey, definition: ModelDefinition, main: Branch, seed: Version): Boolean {
        check(main.headVersion == seed.id && seed.parents.isEmpty()) { "Invalid initial version" }
        val context = modelContext(key)
        return mutate(
            change = {
                if (modelDefinition(key) != null) return@mutate false
                putVersion(context, definition, seed)
                putBranch(context, main)
                putRecord(context, context, MODEL, EditingRecords.encodeModel(definition))
                true
            },
            reconcile = {
                modelDefinition(key)?.let { existing ->
                    existing == definition && branch(context, main.id) == main && readVersion(context, seed.id) == seed
                }
            },
        )
    }

    override fun branches(key: ModelKey): List<Branch> = repository.connection.use { connection ->
        connection.getStatements(null, BRANCH, null, false, modelContext(key)).use { rows ->
            buildList {
                while (rows.hasNext()) add(EditingRecords.decodeBranch((rows.next().`object` as Literal).label))
            }.sortedWith(compareBy(Branch::name, Branch::id))
        }
    }

    override fun version(key: ModelKey, id: String): Version? = repository.connection.use {
        it.readVersion(modelContext(key), id)
    }

    fun storedGraphContexts(key: ModelKey, versionId: String, roles: Set<String>): Map<String, String> = repository.connection.use {
        val context = modelContext(key)
        val subject = entry(context, "version", versionId)
        val expected = graphContexts(subject, roles)
        val recorded = it.getStatements(subject, PHYSICAL_GRAPH, null, false, context).use { rows ->
            buildSet { while (rows.hasNext()) add(rows.next().`object`) }
        }
        check(recorded == expected.values.toSet()) { "Stored version has different physical graph bindings" }
        expected.mapValues { (_, graph) -> graph.stringValue() }
    }

    override fun createBranch(key: ModelKey, branch: Branch): Boolean {
        val context = modelContext(key)
        val name = entry(context, "branch-name", branch.name)
        return mutate(
            change = {
                if (record(context, name, BRANCH_NAME) != null) return@mutate false
                check(branch(context, branch.id) == null) { "Branch identifier already exists" }
                check(hasVersion(context, branch.headVersion)) { "Missing branch version" }
                putBranch(context, branch)
                true
            },
            reconcile = {
                record(context, name, BRANCH_NAME)?.let { it == branch.id && branch(context, branch.id) == branch }
            },
        )
    }

    override fun review(key: ModelKey, id: String): Review? = repository.connection.use {
        val context = modelContext(key)
        it.record(context, entry(context, "review", id), REVIEW)?.let(EditingRecords::decodeReview)
    }

    override fun reviewSummaries(key: ModelKey, branchId: String): List<ReviewSummary> {
        val context = modelContext(key)
        // The fallback reads only records that predate the summary index. Selecting version IRIs
        // establishes publication without fetching the published datasets.
        val query = """
            SELECT ?record ?version WHERE { GRAPH ?context {
                { ?review <$REVIEW_SUMMARY> ?record ; <$REVIEW_BRANCH> ?branch . }
                UNION { ?review <$REVIEW> ?record . FILTER NOT EXISTS { ?review <$REVIEW_SUMMARY> ?summary } }
                UNION { ?version <$VERSION> ?metadata . }
            } }
        """.trimIndent()
        return repository.connection.use { connection ->
            val versions = mutableSetOf<String>()
            val summaries = mutableListOf<ReviewSummary>()
            connection.prepareTupleQuery(query).apply {
                setBinding("context", context)
                setBinding("branch", VF.createLiteral(branchId))
            }.evaluate().use { rows ->
                while (rows.hasNext()) {
                    val row = rows.next()
                    val record = row.getValue("record")
                    if (record == null) versions.add(row.getValue("version").stringValue())
                    else {
                        val summary = EditingRecords.decodeReviewSummary(record.stringValue())
                        if (summary.branchId == branchId) summaries.add(summary)
                    }
                }
            }
            summaries.map {
                if (entry(context, "version", "version-${it.id}").stringValue() in versions) it.copy(state = "published") else it
            }
        }
    }

    override fun reviewSummariesOf(key: ModelKey, ids: Set<String>): Map<String, ReviewSummary> {
        val context = modelContext(key)
        return repository.connection.use { connection ->
            ids.mapNotNull { id ->
                val subject = entry(context, "review", id)
                // A review saved before the summary index has only its full record, which holds the candidate.
                (connection.record(context, subject, REVIEW_SUMMARY) ?: connection.record(context, subject, REVIEW))
                    ?.let(EditingRecords::decodeReviewSummary)?.takeIf { it.id == id }
            }.associateBy(ReviewSummary::id)
        }
    }

    override fun saveReview(key: ModelKey, review: Review) {
        val context = modelContext(key)
        val subject = entry(context, "review", review.id)
        transaction(IsolationLevels.SERIALIZABLE) {
            check(branch(context, review.branchId) != null) { "Missing review branch" }
            check(record(context, subject, REVIEW) == null) { "Review identifier already exists" }
            putRecord(context, subject, REVIEW, EditingRecords.encodeReview(review))
            putRecord(context, subject, REVIEW_SUMMARY, EditingRecords.encodeReviewSummary(review))
            putRecord(context, subject, REVIEW_BRANCH, review.branchId)
        }
    }

    override fun publish(key: ModelKey, branchId: String, expectedHead: String, version: Version): Boolean {
        val context = modelContext(key)
        return mutate(
            change = {
                val target = branch(context, branchId) ?: return@mutate false
                if (target.headVersion != expectedHead) return@mutate false
                check(version.parents.firstOrNull() == expectedHead && version.parents.all { hasVersion(context, it) }) {
                    "Invalid publication parents"
                }
                val definition = checkNotNull(modelDefinition(key)) { "Missing model definition" }
                putVersion(context, definition, version)
                val subject = entry(context, "branch", branchId)
                remove(subject, BRANCH, null, context)
                putRecord(context, subject, BRANCH, EditingRecords.encodeBranch(target.copy(headVersion = version.id)))
                true
            },
            reconcile = {
                when {
                    readVersion(context, version.id) == version -> true
                    branch(context, branchId)?.headVersion != expectedHead -> false
                    else -> null
                }
            },
        )
    }

    override fun firstParents(key: ModelKey, start: String, limit: Int, visit: (VersionRecord) -> Boolean) {
        require(limit > 0) { "Invalid history limit" }
        val context = modelContext(key)
        // A version's first parent is known only from its record, so the walk reads one version at a time. The query
        // leaves out the version's RDF, which the same subject holds.
        val query = """
            SELECT ?record ?at WHERE { GRAPH ?context {
                ?version <$VERSION> ?record . OPTIONAL { ?version <$PUBLISHED_AT> ?at }
            } }
        """.trimIndent()
        repository.connection.use { connection ->
            val read = connection.prepareTupleQuery(query).apply { setBinding("context", context) }
            var id: String? = start
            var count = 0
            while (id != null && count < limit) {
                read.setBinding("version", entry(context, "version", id))
                val row = read.evaluate().use { rows ->
                    if (!rows.hasNext()) return@use null
                    val first = rows.next()
                    check(!rows.hasNext()) { "Duplicate stored version field" }
                    first
                } ?: return
                val at = row.getValue("at")?.stringValue()?.let(Instant::parse)
                val record = EditingRecords.decodeVersionRecord(row.getValue("record").stringValue(), at)
                check(record.id == id) { "Stored version record has a different identifier" }
                count++
                if (!visit(record)) return
                id = record.parents.firstOrNull()
            }
        }
    }

    override fun modelNames(key: ModelKey, modelIri: String, branch: String): List<ModelName>? = repository.connection.use { connection ->
        val context = modelContext(key)
        if (connection.modelDefinition(key)?.modelIri != modelIri) return null
        val id = connection.record(context, entry(context, "branch-name", branch), BRANCH_NAME) ?: return null
        val head = connection.branch(context, id)?.headVersion ?: return null
        connection.record(context, entry(context, "version", head), VERSION)?.let(EditingRecords::decodeVersionNames)
    }

    private fun RepositoryConnection.putVersion(context: IRI, definition: ModelDefinition, version: Version) {
        val subject = entry(context, "version", version.id)
        check(!hasVersion(context, version.id)) { "Version identifier already exists" }
        val byRole = graphContexts(subject, definition.graphs.keys)
        val physical = definition.graphs.entries.associate { (role, graph) -> iri(graph) to byRole.getValue(role) }
        val contexts: Array<Resource> = physical.values.toTypedArray()
        check(contexts.isNotEmpty() && contexts.size == definition.graphs.size) { "Invalid logical graph bindings" }
        check(size(*contexts) == 0L) { "Physical version graph already exists" }

        val canonical = readModelTriG(version.trig, definition.graphs.values)
        val expected = LinkedHashModel()
        for (quad in canonical) {
            val graph = checkNotNull(physical[quad.context]) { "Version RDF used an undeclared graph" }
            expected.add(quad.subject, quad.predicate, quad.`object`, graph)
        }
        // RDF4J's HTTP add(Model) uses BinaryRDF. TriG in and N-Quads out preserve RDF 1.2 terms.
        if (expected.isNotEmpty()) {
            val transport = ByteArrayOutputStream()
            val writer = Rio.createWriter(RDFFormat.TRIG, transport)
            writer.writerConfig.set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false)
            Rio.write(expected, writer)
            ByteArrayInputStream(transport.toByteArray()).use { add(it, "", RDFFormat.TRIG) }
        }
        val actual = LinkedHashModel()
        getStatements(null, null, null, false, *contexts).use { rows ->
            while (rows.hasNext()) actual.add(rows.next())
        }
        check(DatasetVerifier.isomorphic(expected, actual)) { "Stored version RDF differs from its canonical dataset" }

        putRecord(context, subject, VERSION, EditingRecords.encodeVersion(version))
        putRecord(context, subject, CANONICAL_TRIG, version.trig)
        putRecord(context, subject, DIGEST, sha256(version.trig))
        for (graph in contexts) add(subject, PHYSICAL_GRAPH, graph, context)
        // A model's first version has no publisher, but History shows when it was stored, as the Git store does (PD-24).
        add(subject, PUBLISHED_AT, VF.createLiteral(Instant.now().toString(), XSD.DATETIME), context)
        version.reviewerId?.let { actor -> putRecord(context, subject, PUBLISHED_BY, actor) }
    }

    private fun RepositoryConnection.readVersion(context: IRI, id: String): Version? {
        val subject = entry(context, "version", id)
        val values = getStatements(subject, null, null, false, context).use { rows ->
            buildMap {
                while (rows.hasNext()) {
                    val statement = rows.next()
                    if (statement.predicate in VERSION_ARTIFACT) {
                        check(put(statement.predicate, (statement.`object` as Literal).label) == null) {
                            "Duplicate stored version field"
                        }
                    }
                }
            }
        }
        if (values.isEmpty()) return null
        val trig = values.getValue(CANONICAL_TRIG)
        check(sha256(trig) == values.getValue(DIGEST)) { "Stored version RDF digest differs" }
        return EditingRecords.decodeVersion(values.getValue(VERSION), trig)
    }

    private fun RepositoryConnection.hasVersion(context: IRI, id: String): Boolean =
        hasStatement(entry(context, "version", id), VERSION, null, false, context)

    private fun RepositoryConnection.modelDefinition(key: ModelKey): ModelDefinition? {
        val context = modelContext(key)
        return record(context, context, MODEL)?.let(EditingRecords::decodeModel)
    }

    private fun RepositoryConnection.branch(context: IRI, id: String): Branch? =
        record(context, entry(context, "branch", id), BRANCH)?.let(EditingRecords::decodeBranch)

    private fun RepositoryConnection.putBranch(context: IRI, branch: Branch) {
        putRecord(context, entry(context, "branch", branch.id), BRANCH, EditingRecords.encodeBranch(branch))
        putRecord(context, entry(context, "branch-name", branch.name), BRANCH_NAME, branch.id)
    }

    private fun RepositoryConnection.record(context: IRI, subject: IRI, predicate: IRI): String? =
        getStatements(subject, predicate, null, false, context).use { rows ->
            if (!rows.hasNext()) return@use null
            val value = (rows.next().`object` as Literal).label
            check(!rows.hasNext()) { "Duplicate editing record" }
            value
        }

    private fun RepositoryConnection.putRecord(context: IRI, subject: IRI, predicate: IRI, value: String) =
        add(subject, predicate, VF.createLiteral(value), context)

    private fun mutate(
        change: RepositoryConnection.() -> Boolean,
        reconcile: RepositoryConnection.() -> Boolean?,
    ): Boolean = try {
        transaction(IsolationLevels.SERIALIZABLE, change)
    } catch (failure: RepositoryException) {
        // A remote commit can race or lose its response. Only report an outcome established by durable state.
        val outcome = try {
            transaction(IsolationLevels.SNAPSHOT_READ, reconcile)
        } catch (recoveryFailure: Exception) {
            failure.addSuppressed(recoveryFailure)
            null
        }
        outcome ?: throw failure
    }

    private fun <T> transaction(isolation: IsolationLevel, operation: RepositoryConnection.() -> T): T =
        repository.connection.use { connection ->
            connection.begin(isolation)
            val result = connection.operation()
            connection.commit()
            result
        }

    override fun close() {
        try {
            repository.shutDown()
        } finally {
            sessions?.shutDown()
        }
    }

    private companion object {
        val VF = SimpleValueFactory.getInstance()
        const val NS = "urn:linked-archi:editing:v1:"
        val MODEL = iri("${NS}modelRecord")
        val BRANCH = iri("${NS}branchRecord")
        val BRANCH_NAME = iri("${NS}branchName")
        val REVIEW_SUMMARY = iri("${NS}reviewSummary")
        val REVIEW_BRANCH = iri("${NS}reviewBranch")
        val REVIEW = iri("${NS}reviewRecord")
        val VERSION = iri("${NS}versionRecord")
        val CANONICAL_TRIG = iri("${NS}canonicalTriG")
        val DIGEST = iri("${NS}sha256")
        val PHYSICAL_GRAPH = iri("${NS}physicalGraph")
        val PUBLISHED_BY = iri("${NS}publishedBy")
        val PUBLISHED_AT = iri("${NS}publishedAt")
        val VERSION_ARTIFACT = setOf(VERSION, CANONICAL_TRIG, DIGEST)

        fun iri(value: String): IRI = VF.createIRI(value)
        fun segment(value: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(value.toByteArray())
        fun modelContext(key: ModelKey): IRI = iri("${NS}tenant/${segment(key.tenantId)}/model/${segment(key.modelId)}")
        fun entry(parent: IRI, kind: String, id: String): IRI = iri("$parent/$kind/${segment(id)}")
        fun graphContexts(version: IRI, roles: Set<String>): Map<String, IRI> = roles.associateWith { entry(version, "graph", it) }
        fun sha256(value: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray()))

        fun newSessions() = SharedHttpClientSessionManager().apply {
            setHttpClientConfig(RDF4JHttpClientConfig.newBuilder().connectTimeoutMs(5_000)
                .connectionRequestTimeoutMs(5_000).socketTimeoutMs(30_000)
                .maxConnectionsPerRoute(4).maxConnectionsTotal(8).followRedirects(false).build())
        }
    }
}
