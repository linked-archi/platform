package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class WorkspaceDeliveryArtifactsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `load the independently pinned release and metamodel bytes`() {
        val archive = archive()
        val assetRoot = Files.createDirectory(root.resolve("assets"))
        val first = Files.writeString(assetRoot.resolve("z.ttl"), "z")
        val second = Files.writeString(Files.createDirectory(assetRoot.resolve("core")).resolve("a.ttl"), "a")
        val manifest = sortedMapOf("z.ttl" to digest(Files.readAllBytes(first)), "core/a.ttl" to digest(Files.readAllBytes(second)))
        val expected = digest(manifest.entries.joinToString("") { (name, hash) -> "$name\t$hash\n" }.toByteArray())
        val delivery = WorkspaceDeliveryArtifacts(archive, digest(Files.readAllBytes(archive)), assetRoot, expected)

        assertEquals("0.0.0", delivery.version)
        assertEquals(expected, delivery.assetSha256)
        assertEquals(mapOf("files" to manifest), delivery.assetsManifest)
        assertArrayEquals("export {}".toByteArray(), delivery.buildFile("la-workspace.js"))
        assertArrayEquals("<!doctype html><title>Studio</title>".toByteArray(), delivery.buildFile("metamodel-studio/index.html"))
        assertNull(delivery.buildFile("package.json"))
        assertNull(delivery.buildFile("README.md"))
        assertNull(delivery.assetFile("la-workspace.js"))
        Files.writeString(archive, "changed")
        Files.writeString(second, "changed")
        assertArrayEquals("export {}".toByteArray(), delivery.buildFile("la-workspace.js"))
        assertArrayEquals("a".toByteArray(), delivery.assetFile("core/a.ttl"))
    }

    @Test
    fun `refuse a mismatched archive before reading its package data`() {
        val archive = Files.writeString(root.resolve("invalid.tgz"), "unusable archive")
        val failure = assertThrows(IllegalArgumentException::class.java) {
            WorkspaceDeliveryArtifacts(archive, "0".repeat(64), root, "0".repeat(64))
        }
        assertTrue(failure.message.orEmpty().contains("archive differs"))
    }

    @Test
    fun `refuse metamodel bytes outside the selected pin`() {
        val archive = archive()
        val assets = Files.createDirectory(root.resolve("assets"))
        Files.writeString(assets.resolve("model.ttl"), "different")
        val failure = assertThrows(IllegalArgumentException::class.java) {
            WorkspaceDeliveryArtifacts(archive, digest(Files.readAllBytes(archive)), assets, "0".repeat(64))
        }
        assertTrue(failure.message.orEmpty().contains("metamodel files differ"))
    }

    @Test
    fun `refuse linked entries in a pinned package`() {
        val archive = archive { tar ->
            val link = TarArchiveEntry("package/dist/linked.js", TarConstants.LF_SYMLINK)
            link.linkName = "la-workspace.js"
            tar.putArchiveEntry(link)
            tar.closeArchiveEntry()
        }
        val failure = assertThrows(IllegalArgumentException::class.java) {
            WorkspaceDeliveryArtifacts(archive, digest(Files.readAllBytes(archive)), root, "0".repeat(64))
        }
        assertTrue(failure.message.orEmpty().contains("unsupported entry"))
    }

    @Test
    fun `refuse a build without a page the Workspace frames`() {
        for (page in listOf("la-gram-session/index.html", "metamodel-studio/index.html")) {
            val archive = archive(without = "package/dist/$page")
            val failure = assertThrows(IllegalArgumentException::class.java) {
                WorkspaceDeliveryArtifacts(archive, digest(Files.readAllBytes(archive)), root, "0".repeat(64))
            }
            assertTrue(failure.message.orEmpty().contains("lacks the Workspace module, staged editor or Metamodel Studio page"), page)
        }
    }

    @Test
    fun `expect the Workspace package identity and exact version`() {
        for ((name, version) in listOf("@linked.archi/another" to "0.1.0", "@linked.archi/workspace" to "0.1.0-alpha.01")) {
            val archive = archive(name, version)
            assertThrows(IllegalArgumentException::class.java) {
                WorkspaceDeliveryArtifacts(archive, digest(Files.readAllBytes(archive)), root, "0".repeat(64))
            }
        }
    }

    private fun archive(name: String = "@linked.archi/workspace", version: String = "0.0.0", without: String? = null,
                        extra: (TarArchiveOutputStream) -> Unit = {}): Path {
        val archive = root.resolve("workspace.tgz")
        val entries = mapOf(
            "package/package.json" to """{"name":"$name","version":"$version"}""",
            "package/README.md" to "workspace",
            "package/dist/la-workspace.js" to "export {}",
            "package/dist/la-gram-session/index.html" to "<!doctype html>",
            "package/dist/metamodel-studio/index.html" to "<!doctype html><title>Studio</title>",
        )
        TarArchiveOutputStream(GZIPOutputStream(Files.newOutputStream(archive))).use { tar ->
            for ((entry, text) in entries) if (entry != without) write(tar, entry, text)
            extra(tar)
        }
        return archive
    }

    private fun write(tar: TarArchiveOutputStream, name: String, text: String) {
        val bytes = text.toByteArray()
        tar.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() })
        tar.write(bytes)
        tar.closeArchiveEntry()
    }

    private fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
