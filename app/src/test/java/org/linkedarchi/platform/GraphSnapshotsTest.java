package org.linkedarchi.platform;
import static org.junit.jupiter.api.Assertions.*;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
class GraphSnapshotsTest {
    @TempDir Path root;
    @Test void publishesBothArtifactsTogetherAndRejectsIncompletePair() throws Exception {
        Path staging = Files.createDirectory(root.resolve("pending")), destination = root.resolve("snapshot");
        Files.writeString(staging.resolve("graph.json"), "{}");
        assertThrows(java.io.IOException.class, () -> GraphSnapshots.publish(staging, destination));
        assertFalse(Files.exists(destination));
        Files.writeString(staging.resolve("details.json"), "{}");
        GraphSnapshots.publish(staging, destination);
        assertTrue(Files.isRegularFile(destination.resolve("graph.json")));
        assertTrue(Files.isRegularFile(destination.resolve("details.json")));
        assertFalse(Files.exists(staging));
    }
    @Test void projectorFailureDoesNotChangeTheReadyImportOrCanonicalRdf() throws Exception {
        Path directory = Files.createDirectory(root.resolve(java.util.UUID.randomUUID().toString()));
        Job job = Job.create(directory, "fixture.xml", new Uploads.SourceInfo("fixture", 1, 0, 0));
        Files.writeString(job.artifact("rdf"), "retained canonical bytes");
        job.status("ready", "Imported");
        try (var snapshots = new GraphSnapshots("/bin/false")) {
            snapshots.ensure(job);
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (snapshots.status(job).get("status").equals("pending") && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals("failed", snapshots.status(job).get("status"));
            assertEquals("ready", Job.load(directory).get("status"));
            assertEquals("retained canonical bytes", Files.readString(job.artifact("rdf")));
            assertFalse(GraphSnapshots.ready(job));
        }
    }
    @Test void searchParametersAreStrictAndDecoded() throws Exception {
        assertEquals("A & B", LocalPlatformApp.viewParameters("q=A+%26+B", "search").get("q"));
        for (String query : new String[]{"q=a&q=b", "root=urn:a", "q=", "q=" + "x".repeat(257)}) {
            assertThrows(Uploads.InvalidUpload.class, () -> LocalPlatformApp.viewParameters(query, "search"));
        }
    }
}
