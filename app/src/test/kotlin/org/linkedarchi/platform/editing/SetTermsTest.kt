package org.linkedarchi.platform.editing

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class SetTermsTest {
    private val namespace = "https://example.test/meta/acme/architecture/operations/1.0.0/"
    private val prefixes = """
        @prefix owl: <http://www.w3.org/2002/07/owl#> .
        @prefix skos: <http://www.w3.org/2004/02/skos/core#> .
        @prefix sh: <http://www.w3.org/ns/shacl#> .
        @prefix arch: <https://meta.linked.archi/core#> .
        @prefix ops: <${namespace}onto#> .
        @prefix opstax: <${namespace}tax#> .
        @prefix opsvp: <${namespace}viewpoints#> .
    """.trimIndent()

    /** A set of the extension's ontology, form, taxonomy and viewpoints, with [taxonomy] as its taxonomy's statements. */
    private fun set(taxonomy: String) = SetTerms.read(namespace, listOf(
        document("onto", "ops:SupportedApplication a owl:Class ."),
        document("shapes", "<${namespace}shapes#SupportedApplicationShape> sh:property [ sh:path ops:supportTier ] ."),
        document("tax", taxonomy),
        document("viewpoints", "opsvp:Support a arch:Viewpoint . opsvp:Operations a skos:Concept ."),
    ))

    private fun document(name: String, turtle: String) =
        SetDocument("$namespace$name", "service-operations-$name.ttl", "$prefixes\n$turtle\n".toByteArray())

    private val classified = "opstax:SupportedElements a skos:Concept ; skos:narrower ops:SupportedApplication ."

    @Test
    fun `a set keeps the concepts of its taxonomy and of its viewpoint catalogue as terms (PD-16)`() {
        val terms = set(classified).terms
        assertEquals(setOf("concept"), terms["${namespace}tax#SupportedElements"])
        assertEquals(setOf("concept"), terms["${namespace}viewpoints#Operations"])
        assertEquals(setOf("type"), terms["${namespace}onto#SupportedApplication"])
        assertEquals(setOf("field"), terms["${namespace}onto#supportTier"])
        assertEquals(setOf("viewpoint"), terms["${namespace}viewpoints#Support"])
    }

    @Test
    fun `a later set that drops a concept, or defines it as another kind, does not keep what the earlier defines`() {
        val earlier = set(classified)
        assertNull(set("$classified opstax:Hosted a skos:Concept .").missingFrom(earlier))
        assertEquals("It no longer defines the concept ${namespace}tax#SupportedElements.", set("").missingFrom(earlier))
        assertEquals("It no longer defines ${namespace}tax#SupportedElements as a concept.",
            set("opstax:SupportedElements a owl:Class .").missingFrom(earlier))
    }
}
