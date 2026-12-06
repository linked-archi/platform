package org.linkedarchi.platform.rules

import org.linkedarchi.platform.rules.RuleSupport.SH
import org.linkedarchi.platform.rules.RuleSupport.VF
import org.linkedarchi.platform.rules.RuleSupport.sh
import org.linkedarchi.platform.rules.RuleSupport.require
import org.linkedarchi.platform.rules.RuleSupport.deactivated
import org.linkedarchi.platform.rules.RuleSupport.prefixes
import org.linkedarchi.platform.rules.RuleSupport.query
import org.linkedarchi.platform.rules.RuleSupport.targets
import org.eclipse.rdf4j.model.*
import org.eclipse.rdf4j.model.impl.LinkedHashModel
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.model.vocabulary.RDF4J
import org.eclipse.rdf4j.repository.RepositoryException
import org.eclipse.rdf4j.repository.sail.SailRepository
import org.eclipse.rdf4j.sail.memory.MemoryStore
import org.eclipse.rdf4j.common.exception.ValidationException
import org.eclipse.rdf4j.sail.shacl.ShaclSail

/** Qualification wrapper: explicit subset, target coverage, and separate verdicts. */
object QualifiedValidation {
    @JvmRecord data class Result(val verdict: String, val targetedShapes: Int, val focusNodes: Int, val report: Model)
    @JvmStatic fun validate(data: Model, shapes: Model): Result {
        require(data.contexts().all { it == null }, "VALIDATION_INPUT_SCOPE")
        val supported = ShaclSail.getSupportedShaclPredicates().toSet()
        val selectors = setOf(sh("targetNode"), sh("targetClass"), sh("targetSubjectsOf"), sh("targetObjectsOf"))
        for (statement in shapes) {
            val predicate = statement.predicate
            if (predicate.namespace == SH) {
                require(predicate in supported, "VALIDATION_FEATURE_NOT_QUALIFIED")
                require(!predicate.localName.startsWith("target") || predicate in selectors, "VALIDATION_TARGET_NOT_QUALIFIED")
            }
        }
        for (select in shapes.filter(null, sh("select"), null)) query(prefixes(shapes, select.subject) + select.`object`.stringValue(), false)
        var targetedShapes = 0
        val focus = hashSetOf<Resource>()
        val probe = SailRepository(MemoryStore()); probe.init()
        try {
            probe.connection.use { connection ->
                connection.add(data)
                val declared = selectors.flatMap { shapes.filter(null, it, null).subjects() }.toSet()
                for (shape in declared) {
                    if (deactivated(shapes, shape)) continue
                    val selected = targets(connection, shapes, shape)
                    if (selected.isNotEmpty()) { targetedShapes++; focus.addAll(selected) }
                }
            }
        } finally { probe.shutDown() }
        // Validate syntax/shapes even without target coverage; malformed rules are errors.
        val sail = ShaclSail(MemoryStore())
        sail.setRdfsSubClassReasoning(true); sail.setParallelValidation(false); sail.setValidationResultsLimitTotal(1000)
        val repository = SailRepository(sail); repository.init()
        try {
            repository.connection.use { connection ->
                // Explicit targetNode constraints require shapes and data in one transaction.
                connection.begin(ShaclSail.TransactionSettings.ValidationApproach.Bulk)
                connection.add(shapes, RDF4J.SHACL_SHAPE_GRAPH); connection.add(data)
                try {
                    connection.commit()
                    val report = LinkedHashModel(); val id = VF.createBNode()
                    report.add(id, RDF.TYPE, sh("ValidationReport")); report.add(id, sh("conforms"), VF.createLiteral(true))
                    return Result(if (focus.isEmpty()) "no-targets" else "conforms", targetedShapes, focus.size, report)
                } catch (failure: RepositoryException) {
                    val validation = failure.cause
                    if (validation is ValidationException) {
                        val report = validation.validationReportAsModel()
                        if (connection.isActive) connection.rollback()
                        return Result("nonconforms", targetedShapes, focus.size, report)
                    }
                    throw failure
                }
            }
        } finally { repository.shutDown() }
    }
}
