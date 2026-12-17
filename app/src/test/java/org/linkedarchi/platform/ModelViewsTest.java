package org.linkedarchi.platform;

import static org.junit.jupiter.api.Assertions.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Statement;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.model.vocabulary.RDFS;
import org.eclipse.rdf4j.model.vocabulary.SKOS;
import org.junit.jupiter.api.Test;

class ModelViewsTest {
    private static final String CORE = "https://meta.linked.archi/core#";
    private static final String ARCHIMATE = "https://meta.linked.archi/archimate3/onto#";
    private static final String BASE = "https://example.test/model/";
    private final SimpleValueFactory values = SimpleValueFactory.getInstance();

    @Test void searchFindsEntitiesBeyondTheOverviewAndBoundsResults() {
        Model model = new LinkedHashModel();
        for (int i = 0; i < 700; i++) element(model, "entity-" + i, "ApplicationComponent");
        var result = ModelViews.search(model, "entity-699");
        assertEquals(1, result.get("total"));
        assertEquals(BASE + "entity-699", rows(result, "nodes").getFirst().get("id"));
        assertEquals(25, rows(ModelViews.search(model, "applicationcomponent"), "nodes").size());
        assertThrows(IllegalArgumentException.class, () -> ModelViews.search(model, " "));
        assertDoesNotThrow(() -> ModelViews.search(model, "' } UNION { ?s ?p ?o }"));
        var rooted = ModelViews.graph(model, BASE + "entity-699", 1);
        assertEquals(BASE + "entity-699", rows(rooted, "nodes").getFirst().get("id"));
    }

    @Test void graphContainsOnlyArchitectureElementsAndPreservesQualifiedEdgeIdentity() {
        Model model = new LinkedHashModel();
        IRI application = element(model, "application", "ApplicationComponent");
        IRI service = element(model, "service", "ApplicationService");
        relationship(model, "forward", application, service, "Serving");
        relationship(model, "parallel", application, service, "Serving");
        relationship(model, "reverse", service, application, "Serving");
        relationship(model, "self", application, application, "Association");
        model.add(application, iri(ARCHIMATE + "serves"), service);
        model.add(iri(BASE + "view"), RDF.TYPE, iri(CORE + "View"));
        model.add(iri(BASE + "presentation-node"), RDF.TYPE, iri("https://meta.linked.archi/core/visual#Node"));
        model.add(iri(BASE + "conversion"), RDF.TYPE, iri("http://www.w3.org/ns/prov#Activity"));

        Map<String, Object> graph = ModelViews.graph(model);
        assertEquals(Map.of("nodes", 2, "edges", 4), graph.get("totals"));
        assertEquals(Set.of(application.stringValue(), service.stringValue()), ids(rows(graph, "nodes")));
        assertEquals(BASE + "application", byId(rows(graph, "edges"), "forward").get("source"));
        assertEquals(BASE + "service", byId(rows(graph, "edges"), "reverse").get("source"));
        assertEquals(BASE + "application", byId(rows(graph, "edges"), "self").get("target"));
        assertEquals(false, graph.get("truncated"));
    }

    @Test void duplicateContextStatementsDoNotDuplicateNodesOrRelationships() {
        Model model = new LinkedHashModel();
        IRI first = element(model, "first", "Capability");
        IRI second = element(model, "second", "Capability");
        relationship(model, "contains", first, second, "Composition");
        for (Statement statement : new ArrayList<>(model)) {
            model.add(statement.getSubject(), statement.getPredicate(), statement.getObject(), iri(BASE + "other-graph"));
        }
        assertEquals(Map.of("nodes", 2, "edges", 1), ModelViews.graph(model).get("totals"));
    }

    @Test void malformedRelationshipsAreReportedInsteadOfInventingAnEndpoint() {
        Model model = new LinkedHashModel();
        IRI first = element(model, "first", "Capability");
        IRI second = element(model, "second", "Capability");
        IRI malformed = relationship(model, "ambiguous", first, second, "Composition");
        model.add(malformed, iri(CORE + "source"), second);
        relationship(model, "unknown", first, iri(BASE + "missing"), "Composition");
        model.add(iri(BASE + "no-endpoints"), RDF.TYPE, iri(CORE + "QualifiedRelationship"));
        Map<String, Object> graph = ModelViews.graph(model);
        assertEquals(List.of(), graph.get("edges"));
        assertTrue(graph.get("warnings").toString().contains("3 qualified relationships were excluded"));
    }

    @Test void labelsTypesAndDocumentationAreDeterministicAndPreferEnglish() {
        Model model = new LinkedHashModel();
        IRI node = element(model, "stable-source", "Capability");
        model.add(node, SKOS.PREF_LABEL, values.createLiteral("French", "fr"));
        model.add(node, SKOS.PREF_LABEL, values.createLiteral("Regional", "en-GB"));
        model.add(node, SKOS.PREF_LABEL, values.createLiteral("English", "en"));
        model.add(node, SKOS.PREF_LABEL, values.createLiteral("Other English", "en"));
        model.add(node, SKOS.DEFINITION, values.createLiteral("Description", "en"));
        model.add(node, RDF.TYPE, iri(CORE + "ModelConcept"));
        Map<String, Object> details = rows(ModelViews.graph(model), "nodes").getFirst();
        assertEquals("English", details.get("label"));
        assertEquals("stable-source", details.get("sourceId"));
        assertEquals(ARCHIMATE + "Capability", details.get("type"));
        assertEquals("Description", details.get("documentation"));
        List<Statement> reversed = new ArrayList<>(model);
        Collections.reverse(reversed);
        assertEquals(Json.encode(ModelViews.graph(model)), Json.encode(ModelViews.graph(new LinkedHashModel(reversed))));
    }

    @Test void sourceIdentifierIsTheIdentifierGivenThenTheNotation() {
        Model model = new LinkedHashModel();
        IRI identifier = iri("http://purl.org/dc/terms/identifier");
        // A notation alone, as a model converted earlier holds its source's identifier.
        element(model, "earlier", "Capability");
        // Both: the identifier the source gave, beside a code composed for it.
        IRI both = element(model, "CODE-2", "Capability");
        model.add(both, identifier, values.createLiteral("id-2"));
        // An identifier alone.
        IRI given = iri(BASE + "given");
        model.add(given, RDF.TYPE, iri(CORE + "Element"));
        model.add(given, RDF.TYPE, iri(ARCHIMATE + "Capability"));
        model.add(given, identifier, values.createLiteral("id-3"));
        List<Map<String, Object>> nodes = rows(ModelViews.graph(model), "nodes");
        assertEquals("earlier", byId(nodes, "earlier").get("sourceId"));
        assertEquals("id-2", byId(nodes, "CODE-2").get("sourceId"));
        assertEquals("id-3", byId(nodes, "given").get("sourceId"));
        // With no name, a concept is labelled by that identifier.
        assertEquals("id-2", byId(nodes, "CODE-2").get("label"));
        assertEquals("id-3", byId(nodes, "given").get("label"));
        List<Statement> reversed = new ArrayList<>(model);
        Collections.reverse(reversed);
        assertEquals(Json.encode(ModelViews.graph(model)), Json.encode(ModelViews.graph(new LinkedHashModel(reversed))));
    }

    @Test void absentLabelsFallBackToSourceIdentifierThenIriWithoutInterpretingMarkup() {
        Model model = new LinkedHashModel();
        IRI node = element(model, "source-identifier", "Capability");
        IRI unlabelled = iri(BASE + "unlabelled");
        model.add(unlabelled, RDF.TYPE, iri(CORE + "Element"));
        assertEquals("source-identifier", byId(rows(ModelViews.graph(model), "nodes"), "source-identifier").get("label"));
        assertEquals("unlabelled", byId(rows(ModelViews.graph(model), "nodes"), "unlabelled").get("label"));
        model.add(node, RDFS.LABEL, values.createLiteral("<script>alert('model label')</script>"));
        String json = Json.encode(ModelViews.graph(model));
        assertFalse(json.contains("<script>"));
        assertTrue(json.contains("\\u003cscript>"));
    }

    @Test void veryLongDetailsHaveExplicitUnicodeSafeTruncation() {
        Model model = new LinkedHashModel();
        IRI node = element(model, "node", "Capability");
        model.add(node, SKOS.PREF_LABEL, values.createLiteral("😀".repeat(300)));
        model.add(node, SKOS.DEFINITION, values.createLiteral("x".repeat(5_000)));
        Map<String, Object> graph = ModelViews.graph(model);
        Map<String, Object> details = rows(graph, "nodes").getFirst();
        String label = (String) details.get("label");
        assertEquals(257, label.codePointCount(0, label.length()));
        assertEquals(4_097, ((String) details.get("documentation")).length());
        assertEquals(true, details.get("detailsTruncated"));
        assertTrue(graph.get("warnings").toString().contains("shortened"));
    }

    @Test void rootExpansionIncludesIncomingAndOutgoingNeighboursButPreservesDirection() {
        Model model = new LinkedHashModel();
        IRI first = element(model, "first", "Capability");
        IRI middle = element(model, "middle", "Capability");
        IRI last = element(model, "last", "Capability");
        element(model, "isolated", "Capability");
        relationship(model, "one", first, middle, "Composition");
        relationship(model, "two", middle, last, "Composition");
        Map<String, Object> graph = ModelViews.graph(model, last.stringValue(), 1);
        assertEquals(Set.of(middle.stringValue(), last.stringValue()), ids(rows(graph, "nodes")));
        assertEquals(middle.stringValue(), rows(graph, "edges").getFirst().get("source"));
        assertEquals(Map.of("nodes", 2, "edges", 1), graph.get("totals"));
        assertEquals(Map.of("nodes", 4, "edges", 2), graph.get("modelTotals"));
        assertEquals(false, graph.get("truncated"));
        assertEquals(3, rows(ModelViews.graph(model, last.stringValue(), 2), "nodes").size());
        assertThrows(IllegalArgumentException.class, () -> ModelViews.graph(model, BASE + "outside", 1));
        assertThrows(IllegalArgumentException.class, () -> ModelViews.graph(model, last.stringValue(), 4));
        assertThrows(IllegalArgumentException.class, () -> ModelViews.graph(model, last.stringValue(), 0));
    }

    @Test void nodeAndEdgeLimitsReportActualTotalsAndNeverLeaveDanglingEdges() {
        Model model = new LinkedHashModel();
        List<IRI> elements = new ArrayList<>();
        for (int number = 0; number < 510; number++) elements.add(element(model, "node-" + number, "Capability"));
        for (int number = 0; number < 1_510; number++) {
            relationship(model, "edge-" + number, elements.get(0), elements.get(1), "Composition");
        }
        relationship(model, "last-edge", elements.getFirst(), elements.getLast(), "Composition");
        Map<String, Object> graph = ModelViews.graph(model);
        assertEquals(500, rows(graph, "nodes").size());
        assertEquals(1_500, rows(graph, "edges").size());
        assertEquals(Map.of("nodes", 510, "edges", 1_511), graph.get("totals"));
        assertEquals(true, graph.get("truncated"));
        Set<String> displayed = ids(rows(graph, "nodes"));
        for (Map<String, Object> edge : rows(graph, "edges")) {
            assertTrue(displayed.contains(edge.get("source")));
            assertTrue(displayed.contains(edge.get("target")));
        }
    }

    @Test void cappedOverviewRetainsConnectedContextBeyondTheIriPrefix() {
        Model model = new LinkedHashModel();
        for (int number = 0; number < 510; number++) element(model, "isolated-" + number, "Capability");
        IRI hub = element(model, "zz-hub", "ApplicationComponent");
        for (int number = 0; number < 30; number++) {
            IRI child = element(model, "zz-child-" + number, "ApplicationService");
            relationship(model, "relationship-" + number, hub, child, "Serving");
        }
        Map<String, Object> graph = ModelViews.graph(model);
        assertEquals(hub.stringValue(), rows(graph, "nodes").getFirst().get("id"));
        assertEquals(500, rows(graph, "nodes").size());
        assertEquals(30, rows(graph, "edges").size());
        assertEquals(Map.of("nodes", 541, "edges", 30), graph.get("totals"));
        assertTrue(graph.get("warnings").toString().contains("sample"));
        List<org.eclipse.rdf4j.model.Statement> reversed = new ArrayList<>(model);
        java.util.Collections.reverse(reversed);
        assertEquals(Json.encode(graph), Json.encode(ModelViews.graph(new LinkedHashModel(reversed))));
    }

    @Test void rootIsRetainedWhenItsNeighbourhoodExceedsNodeLimit() {
        Model model = new LinkedHashModel();
        IRI root = element(model, "zz-root", "Capability");
        for (int number = 0; number < 510; number++) {
            IRI child = element(model, "node-" + number, "Capability");
            relationship(model, "edge-" + number, root, child, "Composition");
        }
        Map<String, Object> graph = ModelViews.graph(model, root.stringValue(), 1);
        assertEquals(root.stringValue(), rows(graph, "nodes").getFirst().get("id"));
        assertEquals(500, rows(graph, "nodes").size());
        assertEquals(true, graph.get("truncated"));
    }

    @Test void capabilityMapUsesOnlyExplicitCapabilitiesAndHierarchyRelationships() {
        Model model = new LinkedHashModel();
        IRI parent = element(model, "parent", "Capability");
        IRI child = element(model, "child", "Capability");
        IRI isolated = element(model, "isolated", "Capability");
        IRI nonCapability = element(model, "looks-like-capability", "BusinessFunction");
        relationship(model, "composition", parent, child, "Composition");
        relationship(model, "aggregation", parent, child, "Aggregation");
        relationship(model, "association", parent, isolated, "Association");
        relationship(model, "other-type", parent, nonCapability, "Composition");
        model.add(isolated, iri(ARCHIMATE + "composes"), child);
        Map<String, Object> capabilities = ModelViews.capabilities(model);
        assertEquals(Map.of("nodes", 3, "edges", 2), capabilities.get("totals"));
        assertEquals(Set.of(parent.stringValue(), isolated.stringValue()), Set.copyOf(strings(capabilities, "roots")));
        assertEquals(List.of(), capabilities.get("multipleParents"));
        assertEquals(Set.of(ARCHIMATE + "Composition", ARCHIMATE + "Aggregation"), rows(capabilities, "edges").stream()
                .map(edge -> (String) edge.get("type")).collect(Collectors.toSet()));
    }

    @Test void explicitCapabilityDoesNotRequireInferredCoreTypeOrGuessSubclassMembership() {
        Model model = new LinkedHashModel();
        IRI explicit = iri(BASE + "explicit");
        model.add(explicit, RDF.TYPE, iri(ARCHIMATE + "Capability"));
        IRI custom = element(model, "custom", "CustomCapability");
        model.add(iri(ARCHIMATE + "CustomCapability"), RDFS.SUBCLASSOF, iri(ARCHIMATE + "Capability"));
        assertEquals(Set.of(explicit.stringValue()), ids(rows(ModelViews.capabilities(model), "nodes")));
        assertEquals(Set.of(custom.stringValue()), ids(rows(ModelViews.graph(model), "nodes")));
    }

    @Test void capabilityCyclesMultipleParentsAndDisconnectedNodesProduceFiniteDiagnostics() {
        Model model = new LinkedHashModel();
        IRI first = element(model, "first", "Capability");
        IRI second = element(model, "second", "Capability");
        IRI parent = element(model, "parent", "Capability");
        IRI self = element(model, "self", "Capability");
        IRI isolated = element(model, "isolated", "Capability");
        relationship(model, "cycle-one", first, second, "Composition");
        relationship(model, "cycle-two", second, first, "Aggregation");
        relationship(model, "extra-parent", parent, second, "Composition");
        relationship(model, "self-loop", self, self, "Composition");
        Map<String, Object> capabilities = ModelViews.capabilities(model);
        assertEquals(List.of(List.of(first.stringValue(), second.stringValue()), List.of(self.stringValue())), capabilities.get("cycles"));
        assertEquals(List.of(Map.of("id", second.stringValue(), "parents", List.of(first.stringValue(), parent.stringValue()))),
                capabilities.get("multipleParents"));
        assertEquals(List.of(isolated.stringValue(), parent.stringValue()), capabilities.get("roots"));
        assertEquals("displayed", capabilities.get("diagnosticsScope"));
        assertFalse(Json.encode(capabilities).contains("maturity"));
    }

    @Test void emptyModelsExplainMissingCapabilitiesWithoutInventedMetrics() {
        Map<String, Object> capabilities = ModelViews.capabilities(new LinkedHashModel());
        assertEquals(List.of(), capabilities.get("nodes"));
        assertEquals(List.of(), capabilities.get("edges"));
        assertEquals(List.of(), capabilities.get("roots"));
        assertEquals(List.of(), capabilities.get("cycles"));
        assertEquals(List.of(), capabilities.get("multipleParents"));
        assertTrue(capabilities.get("emptyMessage").toString().contains("no explicitly typed"));
        assertEquals(Map.of("nodes", 0, "edges", 0), capabilities.get("totals"));
    }

    private IRI element(Model model, String identifier, String type) {
        IRI node = iri(BASE + identifier);
        model.add(node, RDF.TYPE, iri(CORE + "Element"));
        model.add(node, RDF.TYPE, iri(ARCHIMATE + type));
        model.add(node, SKOS.NOTATION, values.createLiteral(identifier));
        return node;
    }

    private IRI relationship(Model model, String identifier, IRI source, IRI target, String type) {
        IRI relationship = iri(BASE + identifier);
        model.add(relationship, RDF.TYPE, iri(CORE + "QualifiedRelationship"));
        model.add(relationship, RDF.TYPE, iri(ARCHIMATE + type));
        model.add(relationship, iri(CORE + "source"), source);
        model.add(relationship, iri(CORE + "target"), target);
        return relationship;
    }

    private IRI iri(String value) { return values.createIRI(value); }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> rows(Map<String, Object> result, String key) {
        return (List<Map<String, Object>>) result.get(key);
    }

    @SuppressWarnings("unchecked")
    private List<String> strings(Map<String, Object> result, String key) { return (List<String>) result.get(key); }

    private Set<String> ids(List<Map<String, Object>> rows) {
        return rows.stream().map(row -> (String) row.get("id")).collect(Collectors.toSet());
    }

    private Map<String, Object> byId(List<Map<String, Object>> rows, String suffix) {
        return rows.stream().filter(row -> row.get("id").equals(BASE + suffix)).findFirst().orElseThrow();
    }
}
