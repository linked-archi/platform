package org.linkedarchi.platform.editing

import java.io.ByteArrayInputStream
import org.eclipse.rdf4j.model.IRI
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.OWL
import org.eclipse.rdf4j.model.vocabulary.RDF
import org.eclipse.rdf4j.model.vocabulary.RDFS
import org.eclipse.rdf4j.model.vocabulary.SKOS
import org.eclipse.rdf4j.rio.RDFFormat
import org.eclipse.rdf4j.rio.RDFParseException
import org.eclipse.rdf4j.rio.Rio

/** A revision of a published metamodel set: the address the revisions of its set share, and its number among them. */
data class SetRevision(val address: String, val number: Int)

/** A document of a metamodel set: the address it is answered at (its IRI without the fragment), its file name and its Turtle. */
class SetDocument(val address: String, val name: String, val content: ByteArray)

/**
 * What the statements of a model can name in a metamodel set, and the version IRIs its documents declare (PD-16).
 *
 * [terms] are the IRIs under the set's address that a document types as a class, a property, a viewpoint or a SKOS
 * concept, or that a form names as a field's path, each with its kinds. A later revision of the set keeps every one
 * of them with its kinds: removing or renaming a type, a field or a concept a model may use is a breaking change,
 * made under another language version. [versions] maps the address of each document that declares a version IRI to
 * that IRI's address, which is under the document's own.
 */
class SetTerms private constructor(val terms: Map<String, Set<String>>, val versions: Map<String, String>) {
    /** The first term of [earlier] this set no longer has, or has as another kind, as a sentence; null when it keeps them all. */
    fun missingFrom(earlier: SetTerms): String? {
        for ((iri, kinds) in earlier.terms.toSortedMap()) {
            val now = terms[iri] ?: return "It no longer defines the ${kinds.sorted().joinToString(" and ")} $iri."
            if (!now.containsAll(kinds)) return "It no longer defines $iri as a ${(kinds - now).sorted().joinToString(" and ")}."
        }
        return null
    }

    companion object {
        private const val ARCH_VIEWPOINT = "https://meta.linked.archi/core#Viewpoint"
        private val SH_PATH = SimpleValueFactory.getInstance().createIRI("http://www.w3.org/ns/shacl#path")
        private val kinds: Map<String, String> = mapOf(
            OWL.CLASS.stringValue() to "type", RDFS.CLASS.stringValue() to "type",
            OWL.OBJECTPROPERTY.stringValue() to "field", OWL.DATATYPEPROPERTY.stringValue() to "field",
            OWL.ANNOTATIONPROPERTY.stringValue() to "field", RDF.PROPERTY.stringValue() to "field",
            ARCH_VIEWPOINT to "viewpoint",
            // The concepts of a taxonomy or of a viewpoint catalogue, which a model may name like a type (PD-16).
            SKOS.CONCEPT.stringValue() to "concept",
        )
        private val versionSegment = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")

        /** Reads [documents], all under [namespace]. A document that is not Turtle, or a version IRI that is not under its document's address, is refused. */
        fun read(namespace: String, documents: List<SetDocument>): SetTerms {
            val terms = sortedMapOf<String, MutableSet<String>>()
            val versions = linkedMapOf<String, String>()
            for (document in documents) {
                val statements = try {
                    Rio.parse(ByteArrayInputStream(document.content), document.address, RDFFormat.TURTLE)
                } catch (_: RDFParseException) {
                    throw invalid("The document ${document.name} is not valid Turtle.")
                }
                for (statement in statements) {
                    val value = statement.`object`
                    // A form names its field by its path alone: a set may describe a field it declares no property for.
                    if (statement.predicate == SH_PATH && value is IRI && value.stringValue().startsWith(namespace))
                        terms.getOrPut(value.stringValue(), ::sortedSetOf).add("field")
                    val subject = statement.subject as? IRI ?: continue
                    if (statement.predicate == RDF.TYPE && value is IRI && subject.stringValue().startsWith(namespace))
                        kinds[value.stringValue()]?.let { terms.getOrPut(subject.stringValue(), ::sortedSetOf).add(it) }
                    if (statement.predicate == OWL.VERSIONIRI && address(subject.stringValue()) == document.address) {
                        val version = (value as? IRI)?.stringValue()?.let(::address)
                        val segment = version?.takeIf { it.startsWith(document.address + "/") }?.substring(document.address.length + 1)
                        if (version == null || segment == null || !versionSegment.matches(segment))
                            throw invalid("The document ${document.name} declares a version IRI that is not under its own address, " +
                                "${document.address}/<version>.")
                        val previous = versions.put(document.address, version)
                        if (previous != null && previous != version)
                            throw invalid("The document ${document.name} declares more than one version IRI.")
                    }
                }
            }
            return SetTerms(terms.mapValues { it.value.toSet() }, versions)
        }

        /** The address an IRI is answered at: the IRI without its fragment. */
        fun address(iri: String): String = iri.substringBefore('#')

        private fun invalid(message: String) = EditingFailure(422, "invalid_asset_bundle", message)
    }
}
