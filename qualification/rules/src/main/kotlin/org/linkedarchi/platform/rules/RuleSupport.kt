package org.linkedarchi.platform.rules

import org.eclipse.rdf4j.model.*
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.XSD
import org.eclipse.rdf4j.query.*
import org.eclipse.rdf4j.query.algebra.*
import org.eclipse.rdf4j.query.algebra.helpers.AbstractQueryModelVisitor
import org.eclipse.rdf4j.query.parser.*
import org.eclipse.rdf4j.repository.RepositoryConnection

/** Qualification-only preflight and explicit target selection. */
object RuleSupport {
    const val SH = "http://www.w3.org/ns/shacl#"
    @JvmField val VF = SimpleValueFactory.getInstance()
    @JvmStatic fun sh(name: String): IRI = VF.createIRI(SH + name)
    /**
     * The built-ins RDF4J 6.1's algebra keeps as a [FunctionCall], all deterministic. The derivation rules name a
     * derivation `{ns}relationship/{digest}`, the first 20 hex characters of a SHA-256 (Linked.Archi DD-41), and
     * build its key with CONCAT, so they call `SHA256` and `SUBSTR` (`fn:substring`); `SHA1` is the earlier rules'.
     * The ArchiMate 4.0 element shapes take the two bounds of a multiplicity apart with `STRBEFORE` and `STRAFTER`
     * (`fn:substring-before`, `fn:substring-after`) and compare them with `xsd:integer`, SPARQL 1.1's cast: all
     * three are SPARQL's own, not extensions.
     */
    private val ALLOWED_FUNCTIONS = setOf("SHA1", "SHA256",
        "http://www.w3.org/2005/xpath-functions#concat", "http://www.w3.org/2005/xpath-functions#substring",
        "http://www.w3.org/2005/xpath-functions#substring-before", "http://www.w3.org/2005/xpath-functions#substring-after",
        "http://www.w3.org/2001/XMLSchema#integer")
    class CapabilityError(@JvmField val code: String) : IllegalArgumentException(code)
    @JvmStatic fun require(value: Boolean, code: String) { if (!value) throw CapabilityError(code) }
    @JvmStatic fun one(model: Model, subject: Resource, predicate: IRI): Value {
        val values = model.filter(subject, predicate, null).objects()
        require(values.size == 1, "RULE_CARDINALITY")
        return values.first()
    }
    @JvmStatic fun deactivated(model: Model, node: Resource): Boolean {
        val values = model.filter(node, sh("deactivated"), null).objects()
        require(values.size <= 1, "RULE_CARDINALITY")
        if (values.isEmpty()) return false
        val value = values.first()
        require(value is Literal && value.datatype == XSD.BOOLEAN, "RULE_DEACTIVATED_TYPE")
        return (value as Literal).booleanValue()
    }
    @JvmStatic fun prefixes(model: Model, constraint: Resource): String {
        val seen = sortedMapOf<String, String>()
        for (prefixNode in model.filter(constraint, sh("prefixes"), null).objects()) {
            require(prefixNode is Resource, "RULE_PREFIX_DECLARATION")
            for (declaration in model.filter(prefixNode as Resource, sh("declare"), null).objects()) {
                require(declaration is Resource, "RULE_PREFIX_DECLARATION")
                val prefix = one(model, declaration as Resource, sh("prefix")).stringValue()
                val namespace = one(model, declaration, sh("namespace")).stringValue()
                require(prefix.matches(Regex("[A-Za-z_][A-Za-z0-9_-]*|")), "RULE_PREFIX_DECLARATION")
                require(!Regex("[<>\\s]").containsMatchIn(namespace), "RULE_PREFIX_DECLARATION")
                require(seen.putIfAbsent(prefix, namespace) == null || seen[prefix] == namespace, "RULE_PREFIX_CONFLICT")
            }
        }
        return seen.entries.joinToString("") { (prefix, namespace) -> "PREFIX $prefix: <$namespace>\n" }
    }
    @JvmStatic fun query(text: String, construct: Boolean): ParsedQuery {
        require(!Regex("<<(?!\\s*\\()").containsMatchIn(text), "LEGACY_RDF_STAR_NOT_QUALIFIED")
        val query = QueryParserUtil.parseQuery(QueryLanguage.SPARQL, text, null)
        require(if (construct) query is ParsedGraphQuery && query !is ParsedDescribeQuery else query is ParsedTupleQuery, "RULE_QUERY_FORM")
        require(query.dataset == null, "RULE_DATASET_OVERRIDE")
        query.tupleExpr.visit(object : AbstractQueryModelVisitor<RuntimeException>() {
            override fun meet(node: Service) { throw CapabilityError("RULE_SERVICE_FORBIDDEN") }
            override fun meet(node: FunctionCall) {
                require(node.uri in ALLOWED_FUNCTIONS, "RULE_EXTENSION_FUNCTION:${node.uri}")
                super.meet(node)
            }
            override fun meet(node: StatementPattern) {
                require(node.contextVar == null, "RULE_NAMED_GRAPH_NOT_QUALIFIED"); super.meet(node)
            }
            override fun meetNode(node: QueryModelNode) {
                require(node.javaClass.simpleName !in setOf("BNodeGenerator", "Now", "UUID", "StrUUID"), "RULE_NONDETERMINISTIC_TERM")
                super.meetNode(node)
            }
        })
        return query
    }
    @JvmStatic fun targets(connection: RepositoryConnection, shapes: Model, shape: Resource): Set<Resource> {
        val result = linkedSetOf<Resource>()
        for (statement in shapes.filter(shape, null, null)) {
            val predicate = statement.predicate; val target = statement.`object`
            if (predicate == sh("targetNode")) {
                require(target is Resource, "RULE_TARGET_LITERAL_NOT_QUALIFIED"); result.add(target as Resource)
            } else if (predicate in setOf(sh("targetClass"), sh("targetSubjectsOf"), sh("targetObjectsOf"))) {
                require(target is IRI, "RULE_TARGET_TYPE")
                val pattern = when (predicate) {
                    sh("targetClass") -> "?this a/<http://www.w3.org/2000/01/rdf-schema#subClassOf>* ?target"
                    sh("targetSubjectsOf") -> "?this ?target ?value"
                    else -> "?value ?target ?this"
                }
                val query = connection.prepareTupleQuery("SELECT DISTINCT ?this WHERE { $pattern }")
                query.setBinding("target", target); query.maxExecutionTime = 3
                query.evaluate().use { rows ->
                    while (rows.hasNext()) {
                        val focus = rows.next().getValue("this")
                        require(focus is Resource, "RULE_TARGET_LITERAL_NOT_QUALIFIED"); result.add(focus as Resource)
                        require(result.size <= 1000, "RULE_TARGET_LIMIT")
                    }
                }
            }
        }
        require(result.size <= 1000, "RULE_TARGET_LIMIT")
        return result
    }
}
