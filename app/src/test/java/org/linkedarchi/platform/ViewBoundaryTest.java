package org.linkedarchi.platform;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ViewBoundaryTest {
    @TempDir Path temporary;

    private Job job() throws IOException {
        return Job.create(Files.createDirectory(temporary.resolve(UUID.randomUUID().toString())),
                "model.xml", new Uploads.SourceInfo("model", 5, 4, 1));
    }

    private Properties manifest(Job job) {
        Properties properties = new Properties();
        properties.setProperty("importId", job.id());
        properties.setProperty("modelId", job.get("modelId"));
        properties.setProperty("graph.count", "3");
        for (int index = 0; index < 3; index++) {
            properties.setProperty("graph." + index + ".version",
                    "https://model.localhost/imports/" + job.id() + "/graphs/" + index);
        }
        properties.setProperty("graph.0.original", "https://model.example/graph/semantic");
        properties.setProperty("graph.1.original", "https://model.example/graph/view");
        properties.setProperty("graph.2.original", "https://model.example/graph/semantic/extension");
        return properties;
    }

    @Test void onlyManifestOwnedSemanticContextsAreSelected() throws Exception {
        Job job = job();
        Job.atomicProperties(job.directory.resolve("graph-manifest.properties"), manifest(job));
        var contexts = RdfStore.semanticContexts(job);
        assertEquals(2, contexts.length);
        assertTrue(contexts[0].stringValue().endsWith("/graphs/0"));
        assertTrue(contexts[1].stringValue().endsWith("/graphs/2"));
    }

    @Test void alteredManifestCannotSelectAnotherImportOrUnscopedData() throws Exception {
        Job job = job();
        for (var change : Map.of("importId", "other", "modelId", "other",
                "graph.0.version", "https://model.localhost/imports/other/graphs/0",
                "graph.count", "0", "graph.0.original", "").entrySet()) {
            Properties properties = manifest(job);
            properties.setProperty(change.getKey(), change.getValue());
            Job.atomicProperties(job.directory.resolve("graph-manifest.properties"), properties);
            assertThrows(IOException.class, () -> RdfStore.semanticContexts(job), change.getKey());
        }
    }

    @Test void absentSemanticGraphsNeverFallBackToWholeRepository() throws Exception {
        Job job = job();
        Properties properties = manifest(job);
        properties.setProperty("graph.0.original", "https://model.example/graph/model");
        properties.setProperty("graph.2.original", "https://model.example/graph/semantic-extra");
        Job.atomicProperties(job.directory.resolve("graph-manifest.properties"), properties);
        assertThrows(IOException.class, () -> RdfStore.semanticContexts(job));
    }

    @Test void newImportsPersistExplicitRolesAndKeepLegacyGraphFields() throws Exception {
        Job job = job();
        var vf = org.eclipse.rdf4j.model.impl.SimpleValueFactory.getInstance();
        var canonical = new org.eclipse.rdf4j.model.impl.LinkedHashModel();
        canonical.add(vf.createIRI("urn:item"), vf.createIRI("urn:label"), vf.createLiteral("item"),
                vf.createIRI("https://model.example/graph/semantic"));
        var prepared = RdfStore.prepare(job, canonical);
        Properties properties = new Properties();
        try (var input = Files.newInputStream(job.directory.resolve("graph-manifest.properties"))) { properties.load(input); }
        assertEquals("2", properties.getProperty("mapping.version"));
        assertEquals("asserted", properties.getProperty("graph.0.role"));
        assertEquals("iri", properties.getProperty("graph.0.kind"));
        assertEquals("https://model.example/graph/semantic", properties.getProperty("graph.0.original"));
        assertTrue(DatasetVerifier.isomorphic(prepared.expected(), RdfStore.readCanonical(prepared.payload())));
        // Readers follow the persisted role even when the original graph has no conventional suffix.
        properties.setProperty("graph.0.original", "urn:arbitrary:source-graph");
        Job.atomicProperties(job.directory.resolve("graph-manifest.properties"), properties);
        assertArrayEquals(prepared.contexts(), RdfStore.semanticContexts(job));
        properties.setProperty("graph.0.role", "metadata");
        Job.atomicProperties(job.directory.resolve("graph-manifest.properties"), properties);
        assertThrows(IOException.class, () -> RdfStore.semanticContexts(job));
    }

    @Test void malformedVersionedManifestNeverFallsBackToSuffixGuessing() throws Exception {
        Job job = job();
        for (String version : new String[]{"2", "999"}) {
            Properties properties = manifest(job);
            properties.setProperty("mapping.version", version);
            Job.atomicProperties(job.directory.resolve("graph-manifest.properties"), properties);
            assertThrows(IOException.class, () -> RdfStore.semanticContexts(job));
        }
    }

    @Test void graphParametersAreDecodedWithoutAcceptingQueryOrGraphSelectors() throws Exception {
        assertEquals(Map.of("root", "https://example.org/node#one", "depth", "2"),
                LocalPlatformApp.viewParameters("root=https%3A%2F%2Fexample.org%2Fnode%23one&depth=2", "graph"));
        assertEquals(Map.of(), LocalPlatformApp.viewParameters(null, "graph"));
        for (String query : new String[]{"endpoint=http%3A%2F%2Fother", "graph=urn%3Aother",
                "query=SELECT", "root=", "root=not-an-iri", "root=one&root=two", "depth=2", "root=one&depth=4",
                "root=one&depth=0", "root=one&depth=two", "root=one&depth=1&depth=2", "root=%ZZ"}) {
            var failure = assertThrows(Uploads.InvalidUpload.class,
                    () -> LocalPlatformApp.viewParameters(query, "graph"), query);
            assertEquals(400, failure.status);
        }
        assertThrows(Uploads.InvalidUpload.class,
                () -> LocalPlatformApp.viewParameters("root=urn%3Aone", "capabilities"));
    }
}
