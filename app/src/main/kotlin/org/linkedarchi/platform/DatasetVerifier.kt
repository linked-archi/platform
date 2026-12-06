package org.linkedarchi.platform

import org.eclipse.rdf4j.model.*
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.util.Models

object DatasetVerifier {
    @JvmStatic fun isomorphic(expected: Model, actual: Model): Boolean {
        if (expected.size != actual.size) return false
        if (expected == actual) return true
        val first = partition(expected); val second = partition(actual)
        if (first.ground != second.ground || first.components.size != second.components.size) return false
        val remaining = mutableMapOf<Signature, MutableList<Component>>()
        for (component in first.components) remaining.getOrPut(component.signature()) { mutableListOf() }.add(component)
        for (component in second.components) {
            val candidates = remaining[component.signature()] ?: return false
            val index = candidates.indexOfFirst { componentIsomorphic(it.statements, component.statements) }
            if (index < 0) return false
            candidates[index] = candidates.last()
            candidates.removeAt(candidates.lastIndex)
        }
        return true
    }
    private fun componentIsomorphic(first: List<Statement>, second: List<Statement>): Boolean {
        if (first.none { it.subject is TripleTerm || it.`object` is TripleTerm }) return Models.isomorphic(first, second)
        // RDF4J 6.1.0 does not recursively map blank nodes in nested triple terms.
        // Encode the whole component so source predicates cannot masquerade as encoding edges.
        return Models.isomorphic(structural(first), structural(second))
    }
    private val VF = SimpleValueFactory.getInstance()
    private val KIND = VF.createIRI("urn:linked-archi:comparison:kind")
    private val SUBJECT = VF.createIRI("urn:linked-archi:comparison:subject")
    private val PREDICATE = VF.createIRI("urn:linked-archi:comparison:predicate")
    private val OBJECT = VF.createIRI("urn:linked-archi:comparison:object")
    private val CONTEXT = VF.createIRI("urn:linked-archi:comparison:context")
    private fun structural(statements: List<Statement>): Model {
        val encoded = LinkedHashModel()
        for (statement in statements) {
            val node = VF.createBNode()
            encoded.add(node, KIND, VF.createLiteral("statement"))
            encoded.add(node, SUBJECT, encodeTerm(statement.subject, encoded))
            encoded.add(node, PREDICATE, statement.predicate)
            encoded.add(node, OBJECT, encodeTerm(statement.`object`, encoded))
            statement.context?.let { encoded.add(node, CONTEXT, it) }
        }
        return encoded
    }
    private fun encodeTerm(value: Value, encoded: Model): Value {
        if (value !is TripleTerm) return value
        val node = VF.createBNode()
        encoded.add(node, KIND, VF.createLiteral("triple-term"))
        encoded.add(node, SUBJECT, encodeTerm(value.subject, encoded))
        encoded.add(node, PREDICATE, value.predicate)
        encoded.add(node, OBJECT, encodeTerm(value.`object`, encoded))
        return node
    }
    private fun partition(model: Model): Partition {
        val ground = hashSetOf<Statement>(); val connected = mutableListOf<Statement>()
        val parents = mutableMapOf<BNode, BNode>(); val ranks = mutableMapOf<BNode, Int>()
        for (statement in model) {
            val nodes = blankNodes(statement)
            if (nodes.isEmpty()) { ground.add(statement); continue }
            connected.add(statement)
            val first = nodes.first()
            parents.putIfAbsent(first, first)
            for (node in nodes) { parents.putIfAbsent(node, node); union(parents, ranks, first, node) }
        }
        val nodeCounts = parents.keys.groupingBy { root(parents, it) }.eachCount()
        val groups = connected.groupBy { root(parents, blankNodes(it).first()) }
        return Partition(ground, groups.map { (key, statements) -> Component(statements, nodeCounts.getValue(key)) })
    }
    private fun root(parents: MutableMap<BNode, BNode>, node: BNode): BNode {
        val parent = parents.getValue(node)
        if (parent == node) return node
        return root(parents, parent).also { parents[node] = it }
    }
    private fun union(parents: MutableMap<BNode, BNode>, ranks: MutableMap<BNode, Int>, first: BNode, second: BNode) {
        val a = root(parents, first); val b = root(parents, second)
        if (a == b) return
        val ar = ranks[a] ?: 0; val br = ranks[b] ?: 0
        if (ar < br) parents[a] = b else { parents[b] = a; if (ar == br) ranks[a] = ar + 1 }
    }
    private fun blankNodes(statement: Statement): Set<BNode> = hashSetOf<BNode>().apply {
        collect(statement.subject, this); collect(statement.`object`, this); collect(statement.context, this)
    }
    private fun collect(value: Value?, nodes: MutableSet<BNode>) {
        when (value) {
            is BNode -> nodes.add(value)
            is TripleTerm -> { collect(value.subject, nodes); collect(value.`object`, nodes) }
        }
    }
    private fun hash(value: Value?): Long = when (value) {
        null -> 0
        is BNode -> 0x4bf68e42L
        is TripleTerm -> 31 * (31 * hash(value.subject) + hash(value.predicate)) + hash(value.`object`)
        else -> value.hashCode().toLong()
    }
    private data class Partition(val ground: Set<Statement>, val components: List<Component>)
    private data class Signature(val statements: Int, val nodes: Int, val sum: Long, val xor: Long)
    private data class Component(val statements: List<Statement>, val nodes: Int) {
        fun signature(): Signature {
            var sum = 0L; var xor = 0L
            for (statement in statements) {
                val value = 31 * (31 * (31 * hash(statement.subject) + hash(statement.predicate)) + hash(statement.`object`)) + hash(statement.context)
                sum += value; xor = xor xor java.lang.Long.rotateLeft(value, 17)
            }
            return Signature(statements.size, nodes, sum, xor)
        }
    }
}
