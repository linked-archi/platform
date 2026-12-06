package org.linkedarchi.platform.rules

import org.linkedarchi.platform.rules.RuleSupport.CapabilityError
import org.linkedarchi.platform.rules.RuleSupport.SH
import org.linkedarchi.platform.rules.RuleSupport.sh
import org.linkedarchi.platform.rules.RuleSupport.require
import org.linkedarchi.platform.rules.RuleSupport.one
import org.linkedarchi.platform.rules.RuleSupport.deactivated
import org.linkedarchi.platform.rules.RuleSupport.prefixes
import org.linkedarchi.platform.rules.RuleSupport.query
import org.linkedarchi.platform.rules.RuleSupport.targets
import java.math.BigDecimal
import java.util.concurrent.TimeUnit
import org.eclipse.rdf4j.model.*
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore

/** Experimental isolated bounded SHACL SPARQL-rule subset. Not an HTTP service. */
object BoundedRules {
    @JvmRecord data class Rule(val shape: Resource, val id: Resource, val shapeOrder: BigDecimal, val ruleOrder: BigDecimal, val query: String)
    @JvmRecord data class Result(val derived: Model, val iterations: Int, val evaluations: Int, val converged: Boolean)
    private val SUPPORTED = setOf("rule", "construct", "prefixes", "declare", "prefix", "namespace", "targetNode", "targetClass",
        "targetSubjectsOf", "targetObjectsOf", "order", "deactivated", "sparql", "select", "message")
    @JvmStatic fun compile(pack: Model): List<Rule> {
        for (statement in pack) if (statement.predicate.namespace == SH) require(statement.predicate.localName in SUPPORTED, "RULE_FEATURE_NOT_QUALIFIED")
        val rules = mutableListOf<Rule>()
        for (link in pack.filter(null, sh("rule"), null)) {
            val shape = link.subject
            require(link.`object` is Resource, "RULE_NODE_TYPE")
            val rule = link.`object` as Resource
            require(pack.contains(rule, RDF.TYPE, sh("SPARQLRule")), "RULE_KIND_NOT_QUALIFIED")
            if (deactivated(pack, shape) || deactivated(pack, rule)) continue
            require(pack.filter(shape, null, null).any { it.predicate in setOf(sh("targetNode"), sh("targetClass"), sh("targetSubjectsOf"), sh("targetObjectsOf")) }, "RULE_TARGET_REQUIRED")
            val construct = one(pack, rule, sh("construct"))
            require(construct is Literal, "RULE_CONSTRUCT_LITERAL")
            val text = prefixes(pack, rule) + construct.stringValue()
            query(text, true)
            rules.add(Rule(shape, rule, order(pack, shape), order(pack, rule), text))
        }
        require(rules.isNotEmpty(), "RULE_NO_ACTIVE_RULES")
        return rules.sortedWith(compareBy<Rule> { it.shapeOrder }.thenBy { it.ruleOrder }.thenBy { it.shape.stringValue() }.thenBy { it.id.stringValue() })
    }
    private fun order(pack: Model, node: Resource): BigDecimal {
        val orders = pack.filter(node, sh("order"), null).objects()
        require(orders.size <= 1, "RULE_ORDER_CARDINALITY")
        if (orders.isEmpty()) return BigDecimal.ZERO
        val value = orders.first(); require(value is Literal, "RULE_ORDER_TYPE")
        return try { (value as Literal).decimalValue() } catch (error: RuntimeException) { throw CapabilityError("RULE_ORDER_TYPE") }
    }
    @JvmStatic fun run(input: Model, pack: Model, maxIterations: Int, maxGenerated: Int, fixpoint: Boolean): Result {
        require(maxIterations in 1..32 && maxGenerated in 1..100_000, "RULE_INVALID_LIMIT")
        require(input.size <= 100_000 && input.contexts().all { it == null }, "RULE_INPUT_SCOPE")
        val rules = compile(pack) // Preflight all rules before execution.
        val originalNodes = hashSetOf<BNode>()
        for (statement in input) { collect(statement.subject, originalNodes); collect(statement.`object`, originalNodes) }
        val derived = LinkedHashModel()
        val repository = SailRepository(MemoryStore()); repository.init()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        var evaluations = 0
        try {
            repository.connection.use { connection ->
                connection.add(input)
                for (iteration in 1..maxIterations) {
                    val before = derived.size
                    var start = 0
                    while (start < rules.size) {
                        var end = start + 1; val first = rules[start]
                        while (end < rules.size && rules[end].shapeOrder.compareTo(first.shapeOrder) == 0 && rules[end].ruleOrder.compareTo(first.ruleOrder) == 0) end++
                        // Equal-order rules see the same data; lower explicit orders complete first.
                        val batch = LinkedHashModel()
                        for (rule in rules.subList(start, end)) {
                            require(System.nanoTime() < deadline, "RULE_TIME_LIMIT")
                            for (focus in targets(connection, pack, rule.shape)) {
                                require(System.nanoTime() < deadline, "RULE_TIME_LIMIT")
                                require(++evaluations <= 10_000, "RULE_EVALUATION_LIMIT")
                                val query = connection.prepareGraphQuery(rule.query)
                                query.setBinding("this", focus); query.maxExecutionTime = 3
                                var rows = 0
                                query.evaluate().use { statements ->
                                    while (statements.hasNext()) {
                                        require(++rows <= 100_000 && System.nanoTime() < deadline, "RULE_RESULT_LIMIT")
                                        val statement = statements.next()
                                        require(statement.context == null, "RULE_OUTPUT_SCOPE")
                                        require(statement.subject is IRI || statement.subject is BNode, "RULE_TRIPLE_SUBJECT_NOT_QUALIFIED")
                                        val generatedNodes = hashSetOf<BNode>()
                                        collect(statement.subject, generatedNodes); collect(statement.`object`, generatedNodes)
                                        require(originalNodes.containsAll(generatedNodes), "RULE_NEW_BLANK_NODE")
                                        if (!input.contains(statement) && !derived.contains(statement)) batch.add(statement)
                                        require(derived.size + batch.size <= maxGenerated, "RULE_GENERATED_LIMIT")
                                    }
                                }
                            }
                        }
                        connection.add(batch); derived.addAll(batch); start = end
                    }
                    val stable = derived.size == before
                    if (stable || !fixpoint) return Result(LinkedHashModel(derived), iteration, evaluations, stable)
                }
                throw CapabilityError("RULE_ITERATION_LIMIT") // No partial result is published.
            }
        } finally { repository.shutDown() }
    }
    private fun collect(value: Value, nodes: MutableSet<BNode>) {
        when (value) { is BNode -> nodes.add(value); is TripleTerm -> { collect(value.subject, nodes); collect(value.`object`, nodes) } }
    }
}
