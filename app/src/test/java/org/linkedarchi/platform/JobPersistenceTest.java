package org.linkedarchi.platform;

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JobPersistenceTest {
    @TempDir Path temporary;

    @Test void metadataSurvivesReloadAndOnlyFinalArtifactsAreLinked() throws Exception {
        Path directory = Files.createDirectory(temporary.resolve(UUID.randomUUID().toString()));
        Files.writeString(directory.resolve("source.xml"), "source");
        Files.writeString(directory.resolve("model.trig.pending"), "partial");
        var job = Job.create(directory, "quotes\" and unicode-ä.xml", new Uploads.SourceInfo("x", 5, 4, 1));
        job.status("converting", "Converting.");
        var reloaded = Job.load(directory);
        assertEquals(job.id(), reloaded.id());
        assertEquals("converting", reloaded.get("status"));
        assertEquals("quotes\" and unicode-ä.xml", reloaded.get("filename"));
        assertEquals("5", reloaded.get("input.elements"));
        var links = (Map<?, ?>) reloaded.json().get("links");
        assertTrue(links.containsKey("source"));
        assertFalse(links.containsKey("rdf"));
    }

    @Test void conformingExitWithoutReportKeepsArtifactAbsent() throws Exception {
        Path absent = temporary.resolve("report.pending");
        Path destination = temporary.resolve("report.ttl");
        ImportService.acceptValidationReport(absent, destination, 0);
        assertFalse(Files.exists(destination));
        assertThrows(IOException.class, () -> ImportService.acceptValidationReport(absent, destination, 1));
        assertThrows(IOException.class, () -> ImportService.acceptValidationReport(absent, destination, 2));
    }

    @Test void reportMustAgreeWithExitAndIsPublishedAtomically() throws Exception {
        Path pending = temporary.resolve("report.pending");
        Path destination = temporary.resolve("report.ttl");
        Files.writeString(pending, "[] <http://www.w3.org/ns/shacl#conforms> false .");
        assertThrows(IOException.class, () -> ImportService.acceptValidationReport(pending, destination, 0));
        assertFalse(Files.exists(destination));
        ImportService.acceptValidationReport(pending, destination, 1);
        assertTrue(Files.isRegularFile(destination));
        assertFalse(Files.exists(pending));
    }
}
