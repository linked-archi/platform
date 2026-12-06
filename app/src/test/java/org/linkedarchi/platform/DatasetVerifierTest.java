package org.linkedarchi.platform;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringReader;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.junit.jupiter.api.Test;

class DatasetVerifierTest {
    private static final SimpleValueFactory values = SimpleValueFactory.getInstance();

    @Test void matchingDatasetsNeedNoBlankNodeMapping() {
        Model model = new LinkedHashModel();
        model.add(values.createIRI("https://example.org/subject"), values.createIRI("https://example.org/predicate"),
                values.createLiteral("value"), values.createIRI("https://example.org/graph"));
        assertTrue(DatasetVerifier.isomorphic(model, model));
    }

    @Test void renamedBlankNodesRemainIsomorphicAcrossNamedGraphs() {
        Model first = linked("first", "second");
        Model second = linked("renamed-first", "renamed-second");
        assertTrue(DatasetVerifier.isomorphic(first, second));
        assertTrue(DatasetVerifier.isomorphic(second, first));
    }

    @Test void groundStatementsMustMatchExactly() {
        Model first = linked("first", "second");
        Model second = linked("renamed-first", "renamed-second");
        second.add(values.createIRI("https://example.org/ground"), values.createIRI("https://example.org/predicate"),
                values.createLiteral("different"), values.createIRI("https://example.org/graph"));
        assertFalse(DatasetVerifier.isomorphic(first, second));
    }

    @Test void matchingComponentFingerprintsCannotMaskDifferentBlankNodeLinks() {
        var predicate = values.createIRI("https://example.org/predicate");
        var graph = values.createIRI("https://example.org/graph");
        var first = values.createBNode("first");
        var second = values.createBNode("second");
        Model expected = new LinkedHashModel();
        expected.add(first, predicate, second, graph);
        expected.add(second, predicate, first, graph);
        Model actual = new LinkedHashModel();
        actual.add(first, predicate, second, graph);
        actual.add(second, predicate, second, graph);
        assertFalse(DatasetVerifier.isomorphic(expected, actual));
    }

    @Test void repeatedIndependentComponentsMatchWithoutGlobalSearch() {
        var predicate = values.createIRI("https://example.org/predicate");
        var graph = values.createIRI("https://example.org/graph");
        Model expected = new LinkedHashModel();
        Model actual = new LinkedHashModel();
        for (int index = 0; index < 5_000; index++) {
            var anchor = values.createIRI("https://example.org/anchor/" + index);
            expected.add(anchor, predicate, values.createBNode("expected-" + index), graph);
            actual.add(anchor, predicate, values.createBNode("actual-" + index), graph);
        }
        assertTrue(DatasetVerifier.isomorphic(expected, actual));
        actual.remove(values.createIRI("https://example.org/anchor/2500"), predicate,
                values.createBNode("actual-2500"), graph);
        actual.add(values.createIRI("https://example.org/other"), predicate,
                values.createBNode("actual-2500"), graph);
        assertFalse(DatasetVerifier.isomorphic(expected, actual));
    }

    @Test void blankNodesInsideRdf12TripleTermsRemainConnected() throws Exception {
        String first = """
                <https://example.org/graph> {
                  <https://example.org/assertion> <https://example.org/reifies>
                    <<( _:first <https://example.org/predicate> _:second )>> .
                  _:second <https://example.org/label> "target" .
                }
                """;
        String second = first.replace("_:first", "_:renamed-first").replace("_:second", "_:renamed-second");
        Model expected = Rio.parse(new StringReader(first), "", RDFFormat.TRIG);
        Model actual = Rio.parse(new StringReader(second), "", RDFFormat.TRIG);
        assertTrue(DatasetVerifier.isomorphic(expected, actual));
        actual.remove(actual.filter(null, values.createIRI("https://example.org/label"), null).iterator().next());
        assertFalse(DatasetVerifier.isomorphic(expected, actual));
    }

    private static Model linked(String firstId, String secondId) {
        var predicate = values.createIRI("https://example.org/predicate");
        var graph = values.createIRI("https://example.org/graph");
        var otherGraph = values.createIRI("https://example.org/other-graph");
        var first = values.createBNode(firstId);
        var second = values.createBNode(secondId);
        Model model = new LinkedHashModel();
        model.add(values.createIRI("https://example.org/anchor"), predicate, first, graph);
        model.add(first, predicate, second, otherGraph);
        model.add(second, predicate, values.createLiteral("value"), graph);
        model.add(values.createIRI("https://example.org/ground"), predicate, values.createLiteral("value"), graph);
        return model;
    }
}
