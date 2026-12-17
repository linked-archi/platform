package org.linkedarchi.platform

import java.util.ArrayDeque
import java.util.Locale
import java.util.TreeMap
import java.util.TreeSet
import org.eclipse.rdf4j.model.*
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.eclipse.rdf4j.model.vocabulary.SKOS

object ModelViews {
    const val MAX_NODES = 500
    const val MAX_EDGES = 1_500
    private const val CORE = "https://meta.linked.archi/core#"
    private const val ARCHIMATE = "https://meta.linked.archi/archimate3/onto#"
    private val ELEMENT = iri(CORE + "Element")
    private val RELATIONSHIP = iri(CORE + "QualifiedRelationship")
    private val SOURCE = iri(CORE + "source")
    private val TARGET = iri(CORE + "target")
    private val CAPABILITY = iri(ARCHIMATE + "Capability")
    private val COMPOSITION = iri(ARCHIMATE + "Composition")
    private val AGGREGATION = iri(ARCHIMATE + "Aggregation")
    private val IDENTIFIER = iri("http://purl.org/dc/terms/identifier")
    private val DESCRIPTION = iri("http://purl.org/dc/terms/description")
    private data class Edge(val id: String, val source: String, val target: String, val json: Map<String, Any>)
    private data class Index(val nodes: Map<String, Map<String, Any>>, val edges: List<Edge>, val warnings: List<String>)
    private data class Text(val value: String, val truncated: Boolean)

    @JvmStatic fun search(model: Model, query: String?): Map<String, Any> {
        val needle = query?.trim()?.lowercase(Locale.ROOT) ?: ""
        require(needle.isNotEmpty() && needle.length <= 256) { "Invalid search query" }
        val matches = index(model, false).nodes.values.filter { n ->
            val text = "${n["label"]} ${n["id"]} ${n["sourceId"]} ${n["type"]}".lowercase(Locale.ROOT)
            needle.split(Regex("\\s+")).all { it in text }
        }.sortedWith(compareBy<Map<String, Any>> { !it["label"].toString().equals(needle, ignoreCase = true) }
            .thenBy(String.CASE_INSENSITIVE_ORDER) { it["label"].toString() }.thenBy { it["id"].toString() })
        return mapOf("nodes" to matches.take(25), "total" to matches.size, "limit" to 25)
    }
    @JvmStatic @JvmOverloads fun graph(model: Model, root: String? = null, depth: Int = 1): Map<String, Any> {
        require(depth in 1..3) { "Graph depth must be between 1 and 3" }
        val index = index(model, false)
        require(root == null || root in index.nodes) { "Graph root is not an element of this import" }
        val selected = if (root == null) overview(index) else neighbourhood(index, root, depth)
        val result = projection(index, selected)
        result["scope"] = if (root == null) mapOf("kind" to "model") else mapOf("kind" to "neighbourhood", "root" to root, "depth" to depth)
        if (root == null && index.nodes.size > MAX_NODES) {
            @Suppress("UNCHECKED_CAST")
            val warnings = result["warnings"] as MutableList<String>
            warnings.add("Overview prioritises connected neighbourhoods, starting with the most connected element. It is a sample, not the complete model.")
        }
        return result
    }
    // Keep connected context when capped. Order all nodes so totals remain truthful.
    private fun overview(index: Index): Set<String> {
        if (index.nodes.size <= MAX_NODES) return index.nodes.keys
        val neighbours = adjacency(index.nodes.keys)
        for (edge in index.edges) { neighbours.getValue(edge.source).add(edge.target); neighbours.getValue(edge.target).add(edge.source) }
        val order = compareByDescending<String> { neighbours.getValue(it).size }.thenBy { it }
        val ranked = index.nodes.keys.sortedWith(order)
        val visited = hashSetOf<String>(); val selected = linkedSetOf<String>()
        for (seed in ranked) {
            if (!visited.add(seed)) continue
            val queue = ArrayDeque<String>(); queue.add(seed)
            while (queue.isNotEmpty()) {
                val node = queue.removeFirst(); selected.add(node)
                for (next in neighbours.getValue(node).sortedWith(order)) if (visited.add(next)) queue.addLast(next)
            }
        }
        return selected
    }
    @JvmStatic fun capabilities(model: Model): Map<String, Any> {
        val index = index(model, true)
        val result = projection(index, index.nodes.keys)
        val displayed = index.nodes.keys.take(MAX_NODES); val included = displayed.toHashSet()
        val edges = index.edges.filter { it.source in included && it.target in included }.take(MAX_EDGES)
        val parents = adjacency(displayed); val children = adjacency(displayed)
        for (edge in edges) { parents.getValue(edge.target).add(edge.source); children.getValue(edge.source).add(edge.target) }
        result["roots"] = displayed.filter { parents.getValue(it).isEmpty() }
        result["cycles"] = Components(children).cycles()
        result["multipleParents"] = displayed.filter { parents.getValue(it).size > 1 }.map { mapOf("id" to it, "parents" to parents.getValue(it).toList()) }
        result["diagnosticsScope"] = "displayed"
        result["emptyMessage"] = if (index.nodes.isEmpty()) "This import contains no explicitly typed ArchiMate 3.2 capabilities." else ""
        return result
    }
    private fun index(model: Model, capabilitiesOnly: Boolean): Index {
        val nodes = TreeMap<String, Map<String, Any>>(); val warnings = mutableListOf<String>()
        var unnamed = 0
        for (subject in model.filter(null, RDF.TYPE, if (capabilitiesOnly) CAPABILITY else ELEMENT).subjects()) {
            if (subject !is IRI) { unnamed++; continue }
            nodes[subject.stringValue()] = details(model, subject)
        }
        val edges = mutableListOf<Edge>(); var excluded = 0
        for (subject in model.filter(null, RDF.TYPE, RELATIONSHIP).subjects()) {
            val hierarchy = model.contains(subject, RDF.TYPE, COMPOSITION) || model.contains(subject, RDF.TYPE, AGGREGATION)
            if (capabilitiesOnly && !hierarchy) continue
            val source = endpoint(model, subject, SOURCE); val target = endpoint(model, subject, TARGET)
            if (subject !is IRI || source == null || target == null) { excluded++; continue }
            if (source.stringValue() !in nodes || target.stringValue() !in nodes) { if (!capabilitiesOnly) excluded++; continue }
            val json = details(model, subject)
            json["source"] = source.stringValue(); json["target"] = target.stringValue()
            edges.add(Edge(subject.stringValue(), source.stringValue(), target.stringValue(), json))
        }
        edges.sortBy { it.id }
        if (unnamed > 0) warnings.add("$unnamed elements without an IRI were excluded from this view.")
        if (excluded > 0) warnings.add("$excluded qualified relationships were excluded: an IRI, unique endpoints, or displayed element types are missing.")
        return Index(nodes, edges, warnings)
    }
    private fun neighbourhood(index: Index, root: String, depth: Int): Set<String> {
        val neighbours = adjacency(index.nodes.keys)
        for (edge in index.edges) { neighbours.getValue(edge.source).add(edge.target); neighbours.getValue(edge.target).add(edge.source) }
        val selected = linkedSetOf(root); var frontier: Set<String> = setOf(root)
        repeat(depth) {
            val next = TreeSet<String>()
            for (node in frontier) for (neighbour in neighbours.getValue(node)) if (neighbour !in selected) next.add(neighbour)
            selected.addAll(next); frontier = next
        }
        return selected
    }
    private fun projection(index: Index, selected: Set<String>): MutableMap<String, Any> {
        val displayed = selected.take(MAX_NODES); val included = displayed.toHashSet()
        val matching = index.edges.filter { it.source in selected && it.target in selected }
        val edges = matching.filter { it.source in included && it.target in included }.take(MAX_EDGES).map { it.json }
        val nodes = displayed.map { index.nodes.getValue(it) }
        val truncated = selected.size > nodes.size || matching.size > edges.size
        val warnings = index.warnings.toMutableList()
        if (truncated) warnings.add("Display limits reached; not all matching elements and relationships are shown.")
        if (nodes.any { it["detailsTruncated"] == true } || edges.any { it["detailsTruncated"] == true })
            warnings.add("Some labels, identifiers, documentation or type lists were shortened for display.")
        return linkedMapOf("nodes" to nodes, "edges" to edges, "totals" to mapOf("nodes" to selected.size, "edges" to matching.size),
            "modelTotals" to mapOf("nodes" to index.nodes.size, "edges" to index.edges.size), "limits" to mapOf("nodes" to MAX_NODES, "edges" to MAX_EDGES),
            "truncated" to truncated, "warnings" to warnings)
    }
    private fun details(model: Model, subject: IRI): MutableMap<String, Any> {
        val allTypes = model.filter(subject, RDF.TYPE, null).objects().filterIsInstance<IRI>().map { it.stringValue() }.sorted()
        val type = allTypes.firstOrNull { it.startsWith(ARCHIMATE) } ?: allTypes.firstOrNull { !it.startsWith(CORE) } ?: allTypes.firstOrNull() ?: ""
        // The identifier its source gave a concept is its dcterms:identifier; a model converted earlier holds it as a skos:notation.
        val sourceId = preferred(model, subject, IDENTIFIER, SKOS.NOTATION)
        var label = preferred(model, subject, SKOS.PREF_LABEL, RDFS.LABEL)
        if (label.isBlank()) label = if (sourceId.isBlank()) subject.localName else sourceId
        if (label.isBlank()) label = subject.stringValue()
        val safeLabel = bounded(label, 256); val safeIdentifier = bounded(sourceId, 512)
        val documentation = bounded(preferred(model, subject, SKOS.DEFINITION, DESCRIPTION, RDFS.COMMENT), 4096)
        return linkedMapOf("id" to subject.stringValue(), "label" to safeLabel.value, "type" to type, "types" to allTypes.take(64),
            "sourceId" to safeIdentifier.value, "documentation" to documentation.value,
            "detailsTruncated" to (safeLabel.truncated || safeIdentifier.truncated || documentation.truncated || allTypes.size > 64))
    }
    private fun preferred(model: Model, subject: IRI, vararg predicates: IRI): String {
        data class Candidate(val literal: Literal, val predicateOrder: Int)
        val candidates = predicates.flatMapIndexed { position, predicate ->
            model.filter(subject, predicate, null).objects().filterIsInstance<Literal>().filter { it.label.isNotBlank() }.map { Candidate(it, position) }
        }
        return candidates.sortedWith(compareBy<Candidate> { languageOrder(it.literal) }.thenBy { it.predicateOrder }
            .thenBy { it.literal.language.orElse("") }.thenBy { it.literal.label }).firstOrNull()?.literal?.label ?: ""
    }
    private fun languageOrder(literal: Literal): Int {
        val language = literal.language.orElse("")
        return when { language.equals("en", ignoreCase = true) -> 0; language.startsWith("en-", ignoreCase = true) -> 1; language.isEmpty() -> 2; else -> 3 }
    }
    private fun bounded(value: String, limit: Int): Text = if (value.codePointCount(0, value.length) <= limit) Text(value, false)
        else Text(value.substring(0, value.offsetByCodePoints(0, limit)) + "…", true)
    private fun endpoint(model: Model, subject: Resource, predicate: IRI): IRI? = model.filter(subject, predicate, null).objects().singleOrNull() as? IRI
    private fun adjacency(nodes: Iterable<String>): Map<String, MutableSet<String>> = TreeMap<String, MutableSet<String>>().apply { for (node in nodes) put(node, TreeSet()) }
    private fun iri(value: String): IRI = SimpleValueFactory.getInstance().createIRI(value)
    private class Components(private val children: Map<String, Set<String>>) {
        private val indexes = mutableMapOf<String, Int>(); private val lowlinks = mutableMapOf<String, Int>()
        private val stack = ArrayDeque<String>(); private val stacked = hashSetOf<String>()
        private val cycles = mutableListOf<List<String>>()
        fun cycles(): List<List<String>> {
            for (node in children.keys) if (node !in indexes) visit(node)
            cycles.sortBy { it.first() }
            return cycles
        }
        private fun visit(node: String) {
            val index = indexes.size; indexes[node] = index; lowlinks[node] = index
            stack.push(node); stacked.add(node)
            for (child in children.getValue(node)) {
                if (child !in indexes) { visit(child); lowlinks[node] = minOf(lowlinks.getValue(node), lowlinks.getValue(child)) }
                else if (child in stacked) lowlinks[node] = minOf(lowlinks.getValue(node), indexes.getValue(child))
            }
            if (lowlinks[node] == indexes[node]) {
                val component = mutableListOf<String>()
                do { val member = stack.pop(); stacked.remove(member); component.add(member) } while (member != node)
                component.sort()
                if (component.size > 1 || node in children.getValue(node)) cycles.add(component)
            }
        }
    }
}
