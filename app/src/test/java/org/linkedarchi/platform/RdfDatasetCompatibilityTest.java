package org.linkedarchi.platform;

import static org.junit.jupiter.api.Assertions.*;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.stream.Stream;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.eclipse.rdf4j.rio.turtle.TurtleWriterSettings;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class RdfDatasetCompatibilityTest {
    private static final String PREFIX = "https://example.org/storage/revision/";
    private static final SimpleValueFactory VF = SimpleValueFactory.getInstance();

    private Model fixture(String name) throws Exception {
        try (var input = getClass().getResourceAsStream("/compatibility/" + name + ".trig")) {
            assertNotNull(input);
            return Rio.parse(input, "", RDFFormat.TRIG);
        }
    }

    private DatasetGraphMapping mapping(Model model) {
        var bindings = new ArrayList<DatasetGraphMapping.Binding>();
        int index = 0;
        for (Resource context : model.contexts()) {
            bindings.add(new DatasetGraphMapping.Binding(context, VF.createIRI(PREFIX + index++),
                    context == null ? "asserted" : "unclassified"));
        }
        return new DatasetGraphMapping(bindings);
    }

    private Model roundtrip(Model model, RDFFormat format) throws Exception {
        RdfExportCapabilities.requireLossless(model, format);
        var bytes = new ByteArrayOutputStream();
        var writer = Rio.createWriter(format, bytes);
        writer.getWriterConfig().set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false);
        Rio.write(model, writer);
        Model actual = Rio.parse(new ByteArrayInputStream(bytes.toByteArray()), "", format);
        return actual;
    }

    static Stream<Arguments> datasets() {
        return Stream.of(Arguments.of("dataset", RDFFormat.TRIG), Arguments.of("dataset", RDFFormat.NQUADS),
                Arguments.of("dataset", RDFFormat.JSONLD), Arguments.of("rdf12", RDFFormat.TRIG),
                Arguments.of("rdf12", RDFFormat.NQUADS));
    }

    @ParameterizedTest @MethodSource("datasets")
    void datasetContextsAndTermsSurvive(String name, RDFFormat format) throws Exception {
        Model original = fixture(name);
        assertEquals(3, original.contexts().size());
        assertTrue(original.contexts().contains(null));
        assertTrue(original.contexts().stream().anyMatch(context -> context != null && context.isBNode()));
        assertTrue(DatasetVerifier.isomorphic(original, roundtrip(original, format)), format.toString());
    }

    static Stream<RDFFormat> rdf12GraphFormats() {
        return Stream.of(RDFFormat.TRIG, RDFFormat.NQUADS, RDFFormat.TURTLE, RDFFormat.NTRIPLES);
    }

    @ParameterizedTest @MethodSource("rdf12GraphFormats")
    void rdf12DefaultGraphSurvives(RDFFormat format) throws Exception {
        Model graph = new LinkedHashModel();
        for (var statement : fixture("rdf12")) {
            graph.add(statement.getSubject(), statement.getPredicate(), statement.getObject());
        }
        assertTrue(DatasetVerifier.isomorphic(graph, roundtrip(graph, format)));
    }

    @ParameterizedTest @MethodSource("datasets")
    void mappedDatasetRestoresAfterManifestAndWireRoundtrip(String name, RDFFormat format) throws Exception {
        Model original = fixture(name);
        var mapping = mapping(original);
        Model stored = mapping.toStorage(original);
        assertTrue(stored.contexts().stream().allMatch(context -> context != null && context.isIRI()));
        Properties persisted = new Properties();
        var bytes = new ByteArrayOutputStream();
        mapping.properties().store(bytes, "synthetic fixture");
        persisted.load(new ByteArrayInputStream(bytes.toByteArray()));
        var reloaded = DatasetGraphMapping.fromProperties(persisted, PREFIX);
        assertTrue(DatasetVerifier.isomorphic(original, reloaded.toCanonical(roundtrip(stored, format))));
    }

    @Test void singleGraphFormatsRejectContextLossBeforeWriting() throws Exception {
        for (var format : List.of(RDFFormat.TURTLE, RDFFormat.NTRIPLES, RDFFormat.RDFXML)) {
            var failure = assertThrows(RdfExportCapabilities.CapabilityException.class,
                    () -> RdfExportCapabilities.requireLossless(fixture("dataset"), format));
            assertEquals("RDF_GRAPH_CONTEXT_LOSS", failure.code());
        }
    }

    @Test void unqualifiedRdf12AndBinaryFormatsFailExplicitly() throws Exception {
        for (var format : List.of(RDFFormat.RDFXML, RDFFormat.JSONLD)) {
            var failure = assertThrows(RdfExportCapabilities.CapabilityException.class,
                    () -> RdfExportCapabilities.requireLossless(fixture("rdf12").filter(null, null, null, (Resource) null), format));
            assertEquals("RDF12_FORMAT_NOT_QUALIFIED", failure.code());
        }
        assertEquals("RDF_FORMAT_NOT_QUALIFIED", assertThrows(RdfExportCapabilities.CapabilityException.class,
                () -> RdfExportCapabilities.requireLossless(fixture("rdf12"), RDFFormat.BINARY)).code());
    }

    @Test void mappingsRejectMissingExtraDuplicateAndForeignBindings() throws Exception {
        Model original = fixture("dataset");
        var mapping = mapping(original);
        var entries = new ArrayList<>(mapping.bindings());
        entries.add(entries.getFirst());
        assertThrows(IllegalArgumentException.class, () -> new DatasetGraphMapping(entries));
        var partial = new DatasetGraphMapping(mapping.bindings().subList(0, 1));
        assertThrows(IllegalArgumentException.class, () -> partial.toStorage(original));
        Model stored = mapping.toStorage(original);
        stored.add(VF.createIRI("urn:foreign:s"), VF.createIRI("urn:foreign:p"), VF.createLiteral("outside"), VF.createIRI("urn:foreign:g"));
        assertThrows(IllegalArgumentException.class, () -> mapping.toCanonical(stored));
        Properties foreign = mapping.properties();
        foreign.setProperty("graph.0.version", "https://example.org/other-revision/0");
        assertThrows(IllegalArgumentException.class, () -> DatasetGraphMapping.fromProperties(foreign, PREFIX));
        Properties props = mapping.properties();
        props.remove("graph.0.role");
        final var missingRole = props;
        assertThrows(IllegalArgumentException.class, () -> DatasetGraphMapping.fromProperties(missingRole, PREFIX));
    }

    @Test void storageIriCollisionInsideTripleTermIsRejected() throws Exception {
        Model original = fixture("rdf12");
        var mapping = mapping(original);
        original.add(VF.createIRI("urn:claim"), VF.createIRI("urn:predicate"),
                VF.createTripleTerm(VF.createIRI(PREFIX + "0"), VF.createIRI("urn:predicate"), VF.createLiteral("collision")));
        assertThrows(IllegalArgumentException.class, () -> mapping.toStorage(original));
    }

    @Test void verifierRejectsNestedTermWithSwappedBlankNodeLinks() throws Exception {
        Model original = fixture("rdf12");
        Model split = new LinkedHashModel(original);
        var claim = VF.createIRI("https://example.org/compatibility/nested");
        var statement = original.filter(claim, null, null).iterator().next();
        var outer = (org.eclipse.rdf4j.model.TripleTerm) statement.getObject();
        var inner = (org.eclipse.rdf4j.model.TripleTerm) outer.getObject();
        split.remove(statement);
        split.add(claim, statement.getPredicate(), VF.createTripleTerm(outer.getSubject(), outer.getPredicate(),
                VF.createTripleTerm((Resource) inner.getObject(), inner.getPredicate(), inner.getSubject())), statement.getContext());
        assertFalse(DatasetVerifier.isomorphic(original, split));
    }

    @Test void verifierDetectsSplitIdentityOfBlankGraphNode() throws Exception {
        Model original = fixture("dataset");
        Model split = new LinkedHashModel();
        for (var statement : original) {
            Resource context = statement.getContext();
            split.add(statement.getSubject(), statement.getPredicate(), statement.getObject(),
                    context != null && context.isBNode() ? VF.createBNode("different-graph-node") : context);
        }
        assertFalse(DatasetVerifier.isomorphic(original, split));
    }
}
