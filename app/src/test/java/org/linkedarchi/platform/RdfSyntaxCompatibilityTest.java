package org.linkedarchi.platform;

import static org.junit.jupiter.api.Assertions.*;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.util.stream.Stream;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.vocabulary.XSD;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.RDFParseException;
import org.eclipse.rdf4j.rio.Rio;
import org.eclipse.rdf4j.rio.turtle.TurtleWriterSettings;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** Six ordinary RDF input/export paths; dataset and RDF 1.2 probes are separate. */
class RdfSyntaxCompatibilityTest {
    static Stream<Arguments> syntaxes() {
        return Stream.of(Arguments.of("trig", RDFFormat.TRIG), Arguments.of("nq", RDFFormat.NQUADS),
                Arguments.of("ttl", RDFFormat.TURTLE), Arguments.of("nt", RDFFormat.NTRIPLES),
                Arguments.of("rdf", RDFFormat.RDFXML), Arguments.of("jsonld", RDFFormat.JSONLD));
    }

    @ParameterizedTest @MethodSource("syntaxes")
    void graphTermsSurviveCanonicalTrig(String extension, RDFFormat format) throws Exception {
        Model model;
        try (var input = getClass().getResourceAsStream("/compatibility/graph." + extension)) {
            assertNotNull(input);
            model = Rio.parse(input, "urn:example:base:", format);
        }
        assertEquals(4, model.size());
        var vf = SimpleValueFactory.getInstance();
        assertTrue(model.contains(vf.createIRI("urn:example:item"), vf.createIRI("urn:example:amount"),
                vf.createLiteral("01.20", XSD.DECIMAL)));
        assertTrue(model.contains(vf.createIRI("urn:example:item"), vf.createIRI("urn:example:label"),
                vf.createLiteral("Café", "fr")));
        var node = model.filter(vf.createIRI("urn:example:item"), vf.createIRI("urn:example:detail"), null)
                .objects().iterator().next();
        assertTrue(node.isBNode());
        assertTrue(model.contains((org.eclipse.rdf4j.model.Resource) node, vf.createIRI("urn:example:value"), vf.createLiteral("")));
        var output = new ByteArrayOutputStream();
        var writer = Rio.createWriter(RDFFormat.TRIG, output);
        writer.getWriterConfig().set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false);
        Rio.write(model, writer);
        Model canonical = Rio.parse(new ByteArrayInputStream(output.toByteArray()), "", RDFFormat.TRIG);
        assertTrue(DatasetVerifier.isomorphic(model, canonical));
        var mapping = new DatasetGraphMapping(java.util.List.of(new DatasetGraphMapping.Binding(null,
                vf.createIRI("urn:example:storage:0"), "asserted")));
        Model stored = mapping.toStorage(canonical);
        output.reset();
        writer = Rio.createWriter(RDFFormat.TRIG, output);
        writer.getWriterConfig().set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false);
        Rio.write(stored, writer);
        Model restored = mapping.toCanonical(Rio.parse(new ByteArrayInputStream(output.toByteArray()), "", RDFFormat.TRIG));
        RdfExportCapabilities.requireLossless(restored, format);
        output.reset();
        writer = Rio.createWriter(format, output);
        writer.getWriterConfig().set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false);
        Rio.write(restored, writer);
        assertTrue(DatasetVerifier.isomorphic(model,
                Rio.parse(new ByteArrayInputStream(output.toByteArray()), "", format)), format.toString());
    }

    @ParameterizedTest @MethodSource("syntaxes")
    void malformedDocumentsFail(String extension, RDFFormat format) {
        assertThrows(RDFParseException.class,
                () -> Rio.parse(new StringReader("this is not RDF ["), "urn:example:base:", format));
    }
}
