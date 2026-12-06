package org.linkedarchi.platform;

import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InputFormatTest {
    @TempDir Path temporary;
    Path source(String text) throws Exception {
        Path file = temporary.resolve("input"); Files.writeString(file, text); return file;
    }
    @Test void formatAndMediaTypeMustAgreeWithoutBreakingOldXmlClients() throws Exception {
        assertEquals(InputFormat.ARCHIMATE, InputFormat.fromRequest("application/xml; charset=utf-8", null));
        assertEquals(InputFormat.BPMN, InputFormat.fromRequest("text/xml", "bpmn"));
        assertEquals(InputFormat.PLANTUML, InputFormat.fromRequest("text/plain", "plantuml"));
        assertThrows(Uploads.InvalidUpload.class, () -> InputFormat.fromRequest("text/plain", null));
        assertThrows(Uploads.InvalidUpload.class, () -> InputFormat.fromRequest("application/xml", "plantuml"));
        assertThrows(Uploads.InvalidUpload.class, () -> InputFormat.fromRequest("text/turtle", "turtle"));
    }
    @Test void bpmnPreflightRequiresNamespaceAndRejectsDtdAndExternalImports() throws Exception {
        String valid = "<definitions xmlns=\"http://www.omg.org/spec/BPMN/20100524/MODEL\" id=\"sample\"><process id=\"p\"/></definitions>";
        assertEquals("bpmn:sample", Uploads.inspect(source(valid), InputFormat.BPMN, "test.bpmn").identifier());
        assertThrows(Uploads.InvalidUpload.class, () -> Uploads.inspect(source(valid), InputFormat.ARCHIMATE, "test.xml"));
        assertThrows(Uploads.InvalidUpload.class, () -> Uploads.inspect(source("<!DOCTYPE definitions>" + valid), InputFormat.BPMN, "test.bpmn"));
        assertThrows(Uploads.InvalidUpload.class, () -> Uploads.inspect(source(valid.replace("<process id=\"p\"/>", "<import location=\"https://example.org/other\"/>")), InputFormat.BPMN, "test.bpmn"));
    }
    @Test void plantUmlIsSingleStandaloneDiagramAndKeepsDeclaredIdentity() throws Exception {
        String valid = "'!la-model: example-model\n@startuml\nclass A\nclass B\nA --> B\n@enduml\n";
        var info = Uploads.inspect(source(valid), InputFormat.PLANTUML, "example.puml");
        assertEquals("declared:example-model", info.identifier());
        var job = Job.create(Files.createDirectory(temporary.resolve(UUID.randomUUID().toString())), "example.puml", info, InputFormat.PLANTUML);
        assertEquals("example-model", job.get("modelId"));
        assertEquals("source.puml", job.artifact("source").getFileName().toString());
        assertEquals(InputFormat.PLANTUML, Job.load(job.directory).format());
        assertThrows(Uploads.InvalidUpload.class, () -> Uploads.inspect(source(valid + valid), InputFormat.PLANTUML, "two.puml"));
        assertThrows(Uploads.InvalidUpload.class, () -> Uploads.inspect(source(valid.replace("class A", "!includeurl https://example.org/model")), InputFormat.PLANTUML, "external.puml"));
        assertThrows(Uploads.InvalidUpload.class, () -> Uploads.inspect(source("not a diagram"), InputFormat.PLANTUML, "bad.puml"));
    }
    @Test void legacyJobsStillUseXmlArtifactAndNewJobsKeepFormatAcrossReloads() throws Exception {
        var job = Job.create(Files.createDirectory(temporary.resolve(UUID.randomUUID().toString())), "old.xml", new Uploads.SourceInfo("sample", 1, 0, 0));
        job.change(p -> p.remove("inputFormat"));
        assertEquals(InputFormat.ARCHIMATE, Job.load(job.directory).format());
        assertEquals("source.xml", job.artifact("source").getFileName().toString());
    }
}
