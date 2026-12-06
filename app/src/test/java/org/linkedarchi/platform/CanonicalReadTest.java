package org.linkedarchi.platform;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Set;
import org.eclipse.rdf4j.model.TripleTerm;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CanonicalReadTest {
    @TempDir Path temporary;

    private Path canonical(String text) throws Exception {
        Path file = temporary.resolve("synthetic.trig");
        Files.writeString(file, text);
        return file;
    }

    private String graph(String statements) {
        return "<https://example.org/graph> { " + statements + " }";
    }

    private String statement(String subject) {
        return "<https://example.org/" + subject + "> <https://example.org/property> \"value\" . ";
    }

    @Test void statementLimitIsInclusive() throws Exception {
        Path file = canonical(graph(statement("first") + statement("second")));
        assertEquals(2, RdfStore.readCanonical(file, Files.size(file), 2).size());
    }

    @Test void defaultReaderAcceptsMoreThanPreviousPrototypeStatementLimit() throws Exception {
        Path file = temporary.resolve("generated-large.trig");
        int statements = 200_001;
        try (var output = Files.newBufferedWriter(file)) {
            output.write("@prefix example: <https://example.org/> .\nexample:graph {\n");
            for (int index = 0; index < statements; index++) {
                output.write("example:element" + index + " example:property \"synthetic\" .\n");
            }
            output.write("}\n");
        }
        assertEquals(statements, RdfStore.readCanonical(file).size());
    }

    @Test void distinctStatementAboveLimitFailsExplicitly() throws Exception {
        Path file = canonical(graph(statement("first") + statement("second") + statement("third")));
        var failure = assertThrows(RdfStore.CanonicalReadException.class,
                () -> RdfStore.readCanonical(file, Files.size(file), 2));
        String message = failure.getMessage().toLowerCase(Locale.ROOT);
        assertTrue(message.contains("statement"));
        assertTrue(message.contains("limit"));
    }

    @Test void repeatedStatementAtLimitDoesNotExceedDistinctStatementBudget() throws Exception {
        Path file = canonical(graph(statement("first") + statement("second") + statement("first")));
        assertEquals(2, RdfStore.readCanonical(file, Files.size(file), 2).size());
    }

    @Test void matchingTriplesInDifferentGraphsRemainDistinctStatements() throws Exception {
        Path file = canonical(graph(statement("first"))
                + "<https://example.org/other-graph> { " + statement("first") + " }");
        assertEquals(2, RdfStore.readCanonical(file, Files.size(file), 2).size());
        assertThrows(RdfStore.CanonicalReadException.class,
                () -> RdfStore.readCanonical(file, Files.size(file), 1));
    }

    @Test void byteLimitIsInclusiveAndRejectsOneByteLessThanRequired() throws Exception {
        String text = graph("<https://example.org/first> <https://example.org/property> \"café\" .");
        Path file = canonical(text);
        long byteCount = text.getBytes(StandardCharsets.UTF_8).length;
        assertTrue(byteCount > text.length());
        assertEquals(1, RdfStore.readCanonical(file, byteCount, 2).size());
        var failure = assertThrows(RdfStore.CanonicalReadException.class,
                () -> RdfStore.readCanonical(file, byteCount - 1, 2));
        String message = failure.getMessage().toLowerCase(Locale.ROOT);
        assertTrue(message.contains("limit"));
        assertTrue(message.contains("byte") || message.contains("mib") || message.contains("size"));
    }

    @Test void malformedRdfHasSafeActionableMessageWithoutSourceTokens() throws Exception {
        String syntheticToken = "synthetic-confidential-label";
        Path file = canonical(graph("<https://example.org/first> <https://example.org/property> "
                + syntheticToken + " ."));
        var failure = assertThrows(RdfStore.CanonicalReadException.class,
                () -> RdfStore.readCanonical(file, Files.size(file), 2));
        String message = failure.getMessage().toLowerCase(Locale.ROOT);
        assertTrue(message.contains("parse") || message.contains("read"));
        assertFalse(message.contains(syntheticToken));
        assertFalse(message.contains(file.toString()));
        assertFalse(message.contains("https://example.org/first"));
    }

    @Test void canonicalReadPreservesNamedGraphsAndRdf12TripleTerms() throws Exception {
        Path file = canonical("""
                @prefix rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#> .
                <https://example.org/graph/semantic> {
                  <https://example.org/relationship> rdf:reifies
                    <<( <https://example.org/source> <https://example.org/related> <https://example.org/target> )>> .
                  <https://example.org/source> <https://example.org/label> "Source"@en .
                }
                <https://example.org/graph/views> {
                  <https://example.org/view> <https://example.org/contains> <https://example.org/source> .
                }
                """);
        var model = RdfStore.readCanonical(file);
        var values = SimpleValueFactory.getInstance();
        var semantic = values.createIRI("https://example.org/graph/semantic");
        var views = values.createIRI("https://example.org/graph/views");
        assertEquals(3, model.size());
        assertEquals(Set.of(semantic, views), model.contexts());
        var reified = model.filter(values.createIRI("https://example.org/relationship"), RDF.REIFIES, null,
                semantic).objects();
        assertEquals(1, reified.size());
        assertInstanceOf(TripleTerm.class, reified.iterator().next());
        assertEquals(values.createTripleTerm(values.createIRI("https://example.org/source"),
                values.createIRI("https://example.org/related"), values.createIRI("https://example.org/target")),
                reified.iterator().next());
        assertEquals(1, model.filter(null, null, null, views).size());
    }
}
