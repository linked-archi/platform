import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.eclipse.rdf4j.model.IRI;
import org.eclipse.rdf4j.model.Model;
import org.eclipse.rdf4j.model.Resource;
import org.eclipse.rdf4j.model.TripleTerm;
import org.eclipse.rdf4j.model.impl.LinkedHashModel;
import org.eclipse.rdf4j.model.impl.SimpleValueFactory;
import org.eclipse.rdf4j.model.util.Models;
import org.eclipse.rdf4j.model.vocabulary.RDF;
import org.eclipse.rdf4j.model.vocabulary.SKOS;
import org.eclipse.rdf4j.repository.RepositoryConnection;
import org.eclipse.rdf4j.repository.sail.SailRepository;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.eclipse.rdf4j.rio.turtle.TurtleWriterSettings;
import org.eclipse.rdf4j.sail.memory.MemoryStore;
import tools.jackson.databind.ObjectMapper;

public class VerifyDataset {
    private static final String CORE = "https://meta.linked.archi/core#";
    private static final String ARCHIMATE = "https://meta.linked.archi/archimate3/onto#";
    private static final String MODEL = "https://model.example.org/workspaces/demo/archimate/commerce";
    /** The arch:Model itself, {@code {ns}model} since Linked.Archi DD-41. MODEL is its namespace, less the final "/". */
    private static final String MODEL_RESOURCE = MODEL + "/model";

    public static void main(String[] arguments) throws Exception {
        require(arguments.length == 2, "Expected dataset path and JSON output path");
        Model dataset;
        try (InputStream input = Files.newInputStream(Path.of(arguments[0]))) {
            dataset = Rio.parse(input, "", RDFFormat.TRIG);
        }

        Set<Resource> elements = dataset.filter(null, RDF.TYPE, iri(CORE + "Element")).subjects();
        Set<Resource> relationships = dataset.filter(null, RDF.TYPE, iri(CORE + "QualifiedRelationship")).subjects();
        Set<Resource> capabilities = dataset.filter(null, RDF.TYPE, iri(ARCHIMATE + "Capability")).subjects();
        Set<String> graphs = dataset.contexts().stream().map(Resource::stringValue).collect(Collectors.toSet());
        require(elements.size() == 5, "Expected five architecture elements");
        require(relationships.size() == 4, "Expected four qualified relationships");
        require(capabilities.size() == 4, "Expected four capabilities");
        require(graphs.equals(Set.of(MODEL + "/graph/semantic", MODEL + "/graph/model",
                MODEL + "/graph/views", MODEL + "/graph/provenance")), "Named graphs changed");
        require(dataset.filter(null, RDF.TYPE, iri(CORE + "View")).subjects().size() == 1,
                "Expected one semantic view resource");

        List<Map<String, Object>> nodes = new ArrayList<>();
        for (Resource element : elements) {
            require(dataset.contains(element, iri(CORE + "inModel"), iri(MODEL_RESOURCE)), "Missing model membership");
            nodes.add(Map.of("id", element.stringValue(),
                    "label", Models.objectLiteral(dataset.filter(element, SKOS.PREF_LABEL, null))
                            .orElseThrow().getLabel(),
                    "types", dataset.filter(element, RDF.TYPE, null).objects().stream()
                            .map(value -> value.stringValue()).sorted().toList()));
        }

        List<Map<String, Object>> edges = new ArrayList<>();
        List<Map<String, Object>> hierarchy = new ArrayList<>();
        for (Resource relationship : relationships) {
            Resource source = Models.objectResource(dataset.filter(relationship, iri(CORE + "source"), null))
                    .orElseThrow();
            Resource target = Models.objectResource(dataset.filter(relationship, iri(CORE + "target"), null))
                    .orElseThrow();
            require(elements.contains(source) && elements.contains(target), "Missing relationship endpoint");
            IRI relationshipType = dataset.filter(relationship, RDF.TYPE, null).objects().stream()
                    .filter(value -> value instanceof IRI && value.stringValue().startsWith(ARCHIMATE))
                    .map(value -> (IRI) value).findFirst().orElseThrow();
            Map<String, Object> edge = Map.of("id", relationship.stringValue(), "source", source.stringValue(),
                    "target", target.stringValue(), "type", relationshipType.stringValue());
            edges.add(edge);
            if (capabilities.contains(source) && capabilities.contains(target)
                    && Set.of(ARCHIMATE + "Composition", ARCHIMATE + "Aggregation")
                            .contains(relationshipType.stringValue())) {
                hierarchy.add(edge);
            }

            Set<org.eclipse.rdf4j.model.Value> reifications = dataset.filter(relationship,
                    iri(RDF.NAMESPACE + "reifies"), null).objects();
            require(reifications.size() == 1, "Expected one RDF 1.2 reification per relationship");
            var reification = reifications.iterator().next();
            require(reification instanceof TripleTerm, "Expected an RDF 1.2 triple term");
            TripleTerm triple = (TripleTerm) reification;
            require(triple.getSubject().equals(source) && triple.getObject().equals(target),
                    "Reified endpoints differ from qualified endpoints");
            require(dataset.contains(source, triple.getPredicate(), target), "Missing direct relationship triple");
        }

        require(hierarchy.size() == 4, "Expected four capability hierarchy edges");
        require(hierarchy.stream().filter(edge -> edge.get("target").equals(MODEL + "/element/customer-data"))
                .map(edge -> edge.get("source")).collect(Collectors.toSet())
                .equals(Set.of(MODEL + "/element/billing", MODEL + "/element/fulfilment")),
                "Shared capability must retain Billing and Order fulfilment as distinct parents");
        Path roundTrip = Path.of(arguments[1]).resolveSibling("round-trip.trig");
        try (OutputStream output = Files.newOutputStream(roundTrip)) {
            var writer = Rio.createWriter(RDFFormat.TRIG, output);
            writer.getWriterConfig().set(TurtleWriterSettings.ABBREVIATE_NUMBERS, false);
            Rio.write(dataset, writer);
        }
        try (InputStream input = Files.newInputStream(roundTrip)) {
            Model reparsed = Rio.parse(input, "", RDFFormat.TRIG);
            require(Models.isomorphic(dataset, reparsed),
                    "TriG round trip differs: " + dataset.size() + " -> " + reparsed.size()
                            + "; missing " + dataset.stream().filter(statement -> !reparsed.contains(statement))
                                    .limit(5).toList()
                            + "; added " + reparsed.stream().filter(statement -> !dataset.contains(statement))
                                    .limit(5).toList());
        }

        verifyMemoryStore(dataset, capabilities, relationships);

        Map<String, Object> projection = new LinkedHashMap<>();
        projection.put("fixtureOnly", true);
        projection.put("nodes", nodes);
        projection.put("edges", edges);
        projection.put("capabilityIds", capabilities.stream().map(Resource::stringValue).sorted().toList());
        projection.put("capabilityHierarchy", hierarchy);
        new ObjectMapper().writeValue(Path.of(arguments[1]).toFile(), projection);
        System.out.println("Verified 5 elements, 4 relationships, 4 capabilities, shared parents, 4 named graphs and RDF 1.2 round trip.");
    }

    // Embedded, in-memory evidence only: this does not exercise NativeStore, HTTP or persistence.
    private static void verifyMemoryStore(Model dataset, Set<Resource> capabilities,
            Set<Resource> relationships) {
        var repository = new SailRepository(new MemoryStore());
        repository.init();
        try (var connection = repository.getConnection()) {
            connection.begin();
            connection.add(dataset);
            connection.commit();
            require(Models.isomorphic(dataset, statements(connection)),
                    "MemoryStore load changed statements, triple terms or graph contexts");

            IRI semanticGraph = iri(MODEL + "/graph/semantic");
            var capabilityQuery = connection.prepareTupleQuery("""
                    SELECT ?capability WHERE {
                        GRAPH ?graph { ?capability a <%s> }
                    }
                    """.formatted(ARCHIMATE + "Capability"));
            capabilityQuery.setBinding("graph", semanticGraph);
            Set<Resource> queriedCapabilities = new HashSet<>();
            try (var rows = capabilityQuery.evaluate()) {
                while (rows.hasNext()) {
                    queriedCapabilities.add((Resource) rows.next().getValue("capability"));
                }
            }
            require(queriedCapabilities.equals(capabilities),
                    "Graph-scoped SPARQL query did not return the fixture's four capabilities");
            capabilityQuery.setBinding("graph", iri(MODEL + "/graph/model"));
            try (var rows = capabilityQuery.evaluate()) {
                require(!rows.hasNext(), "Capability query leaked results from another named graph");
            }

            var relationshipQuery = connection.prepareTupleQuery("""
                    PREFIX arch: <%s>
                    PREFIX rdf: <%s>
                    SELECT ?relationship ?term ?source ?predicate ?target ?qualifiedSource ?qualifiedTarget WHERE {
                        GRAPH ?graph {
                            ?relationship a arch:QualifiedRelationship ;
                                arch:source ?qualifiedSource ; arch:target ?qualifiedTarget ;
                                rdf:reifies ?term .
                            FILTER(isTRIPLE(?term))
                            BIND(SUBJECT(?term) AS ?source)
                            BIND(PREDICATE(?term) AS ?predicate)
                            BIND(OBJECT(?term) AS ?target)
                            ?source ?predicate ?target .
                        }
                    }
                    """.formatted(CORE, RDF.NAMESPACE));
            relationshipQuery.setBinding("graph", semanticGraph);
            Set<Resource> queriedRelationships = new HashSet<>();
            try (var rows = relationshipQuery.evaluate()) {
                while (rows.hasNext()) {
                    var row = rows.next();
                    Resource relationship = (Resource) row.getValue("relationship");
                    require(queriedRelationships.add(relationship), "Duplicate relationship query result");
                    require(row.getValue("term") instanceof TripleTerm,
                            "SPARQL did not preserve an RDF 1.2 triple term");
                    require(row.getValue("source").equals(row.getValue("qualifiedSource"))
                            && row.getValue("target").equals(row.getValue("qualifiedTarget")),
                            "SPARQL triple-term endpoints differ from qualified endpoints");
                    String predicate = dataset.contains(relationship, RDF.TYPE,
                            iri(ARCHIMATE + "Composition"), semanticGraph) ? "composedOf" : "aggregates";
                    require(iri(ARCHIMATE + predicate).equals(row.getValue("predicate")),
                            "SPARQL triple-term predicate differs from the fixture relationship type");
                }
            }
            require(queriedRelationships.equals(relationships),
                    "Graph-scoped SPARQL triple-term query did not return all four relationships");

            IRI marker = iri(MODEL + "/element/rollback-check");
            IRI billing = iri(MODEL + "/element/billing");
            IRI capability = iri(ARCHIMATE + "Capability");
            connection.begin();
            connection.prepareUpdate("""
                    INSERT DATA { GRAPH <%s> { <%s> a <%s> } } ;
                    DELETE DATA { GRAPH <%s> { <%s> a <%s> } }
                    """.formatted(semanticGraph, marker, capability, semanticGraph, billing, capability)).execute();
            require(connection.hasStatement(marker, RDF.TYPE, capability, false, semanticGraph)
                    && !connection.hasStatement(billing, RDF.TYPE, capability, false, semanticGraph),
                    "SPARQL insert/delete did not take effect inside the transaction");
            connection.rollback();
            require(Models.isomorphic(dataset, statements(connection)),
                    "Rollback did not restore the complete fixture dataset");
        } finally {
            repository.shutDown();
        }
        System.out.println("Verified RDF4J MemoryStore statement/context fidelity, graph-scoped SPARQL capabilities "
                + "and RDF 1.2 triple-term functions, and SPARQL insert/delete rollback (in memory only).");
    }

    private static Model statements(RepositoryConnection connection) {
        Model model = new LinkedHashModel();
        try (var statements = connection.getStatements(null, null, null, false)) {
            while (statements.hasNext()) {
                model.add(statements.next());
            }
        }
        return model;
    }

    private static IRI iri(String value) {
        return SimpleValueFactory.getInstance().createIRI(value);
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
