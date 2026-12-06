package org.linkedarchi.platform

import org.eclipse.rdf4j.model.Literal
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.TripleTerm
import org.eclipse.rdf4j.model.Value
import org.eclipse.rdf4j.rio.RDFFormat

/** Conservative qualified export subset; serializers must never silently flatten a dataset. */
object RdfExportCapabilities {
    class CapabilityException(private val code: String, message: String) : IllegalArgumentException(message) {
        fun code() = code
    }
    @JvmStatic fun requireLossless(model: Model, format: RDFFormat) {
        if (format !in setOf(RDFFormat.TRIG, RDFFormat.NQUADS, RDFFormat.TURTLE, RDFFormat.NTRIPLES, RDFFormat.RDFXML, RDFFormat.JSONLD))
            throw CapabilityException("RDF_FORMAT_NOT_QUALIFIED", "Choose a qualified RDF export format.")
        val dataset = format in setOf(RDFFormat.TRIG, RDFFormat.NQUADS, RDFFormat.JSONLD)
        if (!dataset && model.contexts().any { it != null })
            throw CapabilityException("RDF_GRAPH_CONTEXT_LOSS", "This format cannot retain graph contexts; choose TriG or N-Quads.")
        if (format in setOf(RDFFormat.RDFXML, RDFFormat.JSONLD) && model.any { rdf12(it.subject) || rdf12(it.`object`) })
            throw CapabilityException("RDF12_FORMAT_NOT_QUALIFIED", "RDF 1.2 terms require a qualified TriG, N-Quads, Turtle or N-Triples path.")
    }
    private fun rdf12(value: Value): Boolean = value is TripleTerm || value is Literal &&
        value.baseDirection in setOf(Literal.BaseDirection.LTR, Literal.BaseDirection.RTL)
}
