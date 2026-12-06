package org.linkedarchi.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.eclipse.rdf4j.rio.RDFFormat;
import org.eclipse.rdf4j.rio.Rio;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Real serializers emit synthetic responses consumed by scripts/verify-contracts.py. */
class ApiContractTest {
    @TempDir Path temporary;

    @Test void emitCurrentApiResponses() throws Exception {
        Path directory = Files.createDirectory(temporary.resolve(UUID.randomUUID().toString()));
        Job job = Job.create(directory, "synthetic.xml", new Uploads.SourceInfo("synthetic", 2, 1, 0));
        emit("Import", job.json());
        emit("Formats", InputFormat.catalog());
        try (var reader = new java.io.StringReader("""
                @prefix core: <https://meta.linked.archi/core#> .
                @prefix arch: <https://meta.linked.archi/archimate3/onto#> .
                @prefix rdfs: <http://www.w3.org/2000/01/rdf-schema#> .
                <urn:example:a> a core:Element, arch:Capability ; rdfs:label "Example capability" .
                <urn:example:b> a core:Element, arch:Capability ; rdfs:label "Child capability" .
                <urn:example:r> a core:QualifiedRelationship, arch:Composition ;
                    core:source <urn:example:a> ; core:target <urn:example:b> .
                """)) {
            var model = Rio.parse(reader, "", RDFFormat.TURTLE);
            for (String kind : new String[]{"Graph", "Capabilities", "Search"}) {
                Map<String, Object> result = new LinkedHashMap<>(switch (kind) {
                    case "Graph" -> ModelViews.graph(model, null, 1);
                    case "Capabilities" -> ModelViews.capabilities(model);
                    default -> ModelViews.search(model, "capability");
                });
                assertEquals(2, ((java.util.List<?>) result.get("nodes")).size());
                if (!kind.equals("Search")) assertEquals(1, ((java.util.List<?>) result.get("edges")).size());
                result.put("importId", job.id()); result.put("filename", "synthetic.xml");
                result.put("modelId", "synthetic"); result.put("validation", job.json().get("validation"));
                emit(kind, result);
            }
        }
    }

    private static void emit(String name, Object value) throws Exception {
        Path out = Path.of("build/contract-fixtures");
        Files.createDirectories(out);
        Files.writeString(out.resolve(name + ".json"), Json.encode(value));
    }
}
