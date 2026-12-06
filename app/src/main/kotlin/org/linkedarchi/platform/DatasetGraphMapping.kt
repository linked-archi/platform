package org.linkedarchi.platform

import java.util.Properties
import org.eclipse.rdf4j.model.*
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory

/** Explicit, revision-local logical context to physical graph bindings. No IRI-based role inference. */
class DatasetGraphMapping(bindings: List<Binding>) {
    @JvmRecord data class Binding(val original: Resource?, val storage: IRI, val role: String)
    private val bindings: List<Binding>
    init {
        require(bindings.size in 1..32) { "Expected 1–32 graph bindings" }
        val originals = hashSetOf<Resource?>(); val storage = hashSetOf<IRI>()
        for (binding in bindings) require(
            (binding.original == null || binding.original is IRI || binding.original is BNode) &&
            binding.role in ROLES && originals.add(binding.original) && storage.add(binding.storage)
        ) { "Invalid or duplicate graph binding" }
        this.bindings = java.util.List.copyOf(bindings)
    }
    fun bindings(): List<Binding> = bindings
    fun toStorage(canonical: Model): Model {
        val contexts = bindings.associate { it.original to it.storage }
        val graphNodes = bindings.filter { it.original is BNode }.associate { it.original!! as Value to it.storage as Value }
        val reserved = bindings.map { it.storage }.toSet()
        require(canonical.contexts() == contexts.keys) { "Dataset contexts must exactly match the explicit graph bindings" }
        val result = LinkedHashModel()
        for (statement in canonical) {
            require(!containsReserved(statement.subject, reserved) && !containsReserved(statement.predicate, reserved) &&
                !containsReserved(statement.`object`, reserved) && !containsReserved(statement.context, reserved)) {
                "Source terms collide with reserved storage graph IRIs"
            }
            result.add(replace(statement.subject, graphNodes) as Resource, statement.predicate,
                replace(statement.`object`, graphNodes), contexts[statement.context])
        }
        return result
    }
    fun toCanonical(stored: Model): Model {
        val contexts = mutableMapOf<Resource, Resource?>()
        val graphNodes = mutableMapOf<Value, Value>()
        for (binding in bindings) {
            // Fresh IDs avoid collisions with blank nodes newly allocated by the HTTP parser.
            val original = if (binding.original is BNode) VF.createBNode() else binding.original
            contexts[binding.storage] = original
            if (binding.original is BNode) graphNodes[binding.storage] = original!!
        }
        require(stored.contexts() == contexts.keys) { "Stored contexts must exactly match the explicit graph bindings" }
        val result = LinkedHashModel()
        for (statement in stored) result.add(replace(statement.subject, graphNodes) as Resource, statement.predicate,
            replace(statement.`object`, graphNodes), contexts[statement.context])
        return result
    }
    fun properties(): Properties = Properties().apply {
        setProperty("mapping.version", "2")
        setProperty("graph.count", bindings.size.toString())
        bindings.forEachIndexed { index, binding ->
            val key = "graph.$index"
            val original = binding.original
            setProperty("$key.kind", when (original) { null -> "default"; is IRI -> "iri"; else -> "blank-node" })
            setProperty("$key.original", original?.stringValue() ?: "")
            setProperty("$key.version", binding.storage.stringValue())
            setProperty("$key.role", binding.role)
        }
    }
    companion object {
        private val VF = SimpleValueFactory.getInstance()
        private val ROLES = setOf("asserted", "views", "metadata", "derived", "validation", "unclassified")
        private fun replace(value: Value, replacements: Map<Value, Value>): Value = if (value is TripleTerm)
            VF.createTripleTerm(replace(value.subject, replacements) as Resource, value.predicate, replace(value.`object`, replacements))
            else replacements[value] ?: value
        private fun containsReserved(value: Value?, reserved: Set<IRI>): Boolean = if (value is TripleTerm)
            containsReserved(value.subject, reserved) || value.predicate in reserved || containsReserved(value.`object`, reserved)
            else value in reserved
        @JvmStatic fun fromProperties(properties: Properties, ownedPrefix: String): DatasetGraphMapping {
            require(properties.getProperty("mapping.version") == "2") { "Unknown graph mapping version" }
            val count = properties.getProperty("graph.count", "0").toInt()
            require(count in 1..32) { "Invalid graph binding count" }
            return DatasetGraphMapping((0 until count).map { index ->
                val key = "graph.$index"
                val stored = properties.getProperty("$key.version", "")
                val original = properties.getProperty("$key.original", "")
                val kind = properties.getProperty("$key.kind", "")
                require(stored == ownedPrefix + index && if (kind == "default") original.isEmpty() else original.isNotBlank()) {
                    "Invalid or unowned graph mapping"
                }
                val context = when (kind) {
                    "default" -> null
                    "iri" -> VF.createIRI(original)
                    "blank-node" -> VF.createBNode(original)
                    else -> throw IllegalArgumentException("Unknown original context kind")
                }
                Binding(context, VF.createIRI(stored), properties.getProperty("$key.role", ""))
            })
        }
    }
}
