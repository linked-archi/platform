package org.linkedarchi.platform

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SemanticAssetsTest {
    @TempDir lateinit var directory: Path
    private fun bundle(name: String, text: String): Path {
        val bundle = Files.createDirectory(directory.resolve(name))
        val hashes = Properties()
        for (name in InputFormat.ARCHIMATE.shapes() + InputFormat.ARCHIMATE.ontologies()) {
            val file = bundle.resolve(name)
            Files.createDirectories(file.parent); Files.writeString(file, text)
            hashes.setProperty(name, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file))))
        }
        Files.newOutputStream(bundle.resolve("files.properties")).use { hashes.store(it, "test") }
        Files.writeString(bundle.resolve("manifest.json"), "{\"synthetic\":true}")
        return bundle
    }
    @Test fun refreshOnlyChangesNewImports() {
        val old = bundle("old", "old classification")
        val fresh = bundle("fresh", "updated classification")
        val current = Files.createSymbolicLink(directory.resolve("current"), old)
        val first = Files.createDirectory(directory.resolve("first"))
        SemanticAssets.capture(current, first, InputFormat.ARCHIMATE)
        Files.delete(current); Files.createSymbolicLink(current, fresh)
        val second = Files.createDirectory(directory.resolve("second"))
        SemanticAssets.capture(current, second, InputFormat.ARCHIMATE)
        assertEquals("old classification", Files.readString(first.resolve("semantic-assets/core/core-onto.ttl")))
        assertEquals("updated classification", Files.readString(second.resolve("semantic-assets/core/core-onto.ttl")))
        assertTrue(Files.readString(first.resolve("semantic-manifest.json")).contains("\"bundleSha256\":\"old\""))
        assertTrue(Files.isRegularFile(first.resolve("semantic-source.json")))
    }
    @Test fun corruptedBundleIsRejectedBeforeQueueing() {
        val source = bundle("bundle", "original")
        Files.writeString(source.resolve("core/core-onto.ttl"), "changed after staging")
        assertThrows(IOException::class.java) {
            SemanticAssets.capture(source, Files.createDirectory(directory.resolve("import")), InputFormat.ARCHIMATE)
        }
    }
}
