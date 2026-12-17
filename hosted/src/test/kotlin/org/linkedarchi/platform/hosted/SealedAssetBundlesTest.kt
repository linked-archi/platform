package org.linkedarchi.platform.hosted

import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class SealedAssetBundlesTest {
    @TempDir
    lateinit var temporary: Path

    private val bundles get() = temporary.resolve("bundles")
    private val onto = "@prefix ex: <https://example.org/extension/onto#> .\nex:Service a ex:Type .\n".toByteArray()
    private val shapes = "# Shapes\n".toByteArray()

    @Test
    fun `answers the index as stored and a document by the SHA-256 the index gives it`() {
        val index = seal("extension-1", "onto.ttl" to onto, "shapes/extension.TRIG" to shapes)
        val reader = SealedAssetBundles(bundles)

        assertArrayEquals(index, reader.index("extension-1"))
        val document = reader.document("extension-1", sha256(onto))!!
        assertEquals("onto.ttl", document.path)
        assertArrayEquals(onto, document.bytes)
        assertEquals("shapes/extension.TRIG", reader.document("extension-1", sha256(shapes))!!.path)
        assertNull(reader.document("extension-1", sha256("another document".toByteArray())))
        assertNull(reader.document("extension-1", "onto.ttl"))

        // The codec ignores a byte order mark before the index. The bytes answered are still the stored ones.
        val marked = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + index
        Files.write(bundles.resolve("extension-1.json"), marked)
        assertArrayEquals(marked, reader.index("extension-1"))
        assertArrayEquals(onto, reader.document("extension-1", sha256(onto))!!.bytes)

        // A second bundle in the same directory is read by its own index only.
        seal("extension-2", "other.ttl" to shapes)
        assertEquals("other.ttl", reader.document("extension-2", sha256(shapes))!!.path)
        assertNull(reader.document("extension-2", sha256(onto)))
    }

    @Test
    fun `sends no document that differs from its index or is not a plain file inside the directory`() {
        seal("extension-1", "onto.ttl" to onto, "shapes/extension.ttl" to shapes)
        val reader = SealedAssetBundles(bundles)
        val outside = Files.write(temporary.resolve("outside.ttl"), onto)

        Files.write(bundles.resolve("onto.ttl"), onto + "\n# Changed after sealing\n".toByteArray())
        refused { reader.document("extension-1", sha256(onto)) }
        Files.delete(bundles.resolve("onto.ttl"))
        refused { reader.document("extension-1", sha256(onto)) }
        // A link to a file with the pinned content is still not a file of the bundle.
        Files.createSymbolicLink(bundles.resolve("onto.ttl"), outside)
        refused { reader.document("extension-1", sha256(onto)) }
        Files.delete(bundles.resolve("onto.ttl"))
        Files.createDirectory(bundles.resolve("onto.ttl"))
        refused { reader.document("extension-1", sha256(onto)) }

        val elsewhere = Files.createDirectory(temporary.resolve("elsewhere"))
        Files.write(elsewhere.resolve("extension.ttl"), shapes)
        Files.delete(bundles.resolve("shapes/extension.ttl"))
        Files.delete(bundles.resolve("shapes"))
        Files.createSymbolicLink(bundles.resolve("shapes"), elsewhere)
        refused { reader.document("extension-1", sha256(shapes)) }

        // The index names a file above the directory, an absolute one, or one past the size limit.
        for (path in listOf("../outside.ttl", "/etc/hosts.ttl", "./outside.ttl", "shapes//outside.ttl", "a b.ttl")) {
            index("extension-3", entry(path, sha256(onto), iri = "https://example.org/extension/onto#"))
            refused { reader.document("extension-3", sha256(onto)) }
        }
        RandomAccessFile(bundles.resolve("large.ttl").toFile(), "rw").use { it.setLength(16L * 1024 * 1024 + 1) }
        index("extension-4", entry("large.ttl", sha256(onto)))
        refused { reader.document("extension-4", sha256(onto)) }
    }

    @Test
    fun `reads no index the codec would refuse`() {
        seal("extension-1", "onto.ttl" to onto)
        val reader = SealedAssetBundles(bundles)
        val valid = entry("onto.ttl", sha256(onto))

        for (content in listOf(
            "not a bundle index", "[]", "{}", "{\"documents\": []}", "{\"documents\": {}}", "{\"documents\": [$valid]} trailing",
            "{\"documents\": [${List(257) { valid }.joinToString()}]}",
            "{\"documents\": [\"onto.ttl\"]}",
            "{\"documents\": [${entry("onto.ttl", sha256(onto).uppercase())}]}",
            "{\"documents\": [${entry("onto.ttl", "abc")}]}",
            "{\"documents\": [${entry("onto.json", sha256(onto))}]}",
            "{\"documents\": [${entry("onto.ttl", sha256(onto), iri = "urn:example:onto")}]}",
            "{\"documents\": [${entry("onto.ttl", sha256(onto), iri = "https://example.org/with space")}]}",
            "{\"documents\": [{\"iri\": \"https://example.org/onto#\", \"path\": \"onto.ttl\"}]}",
            "{\"documents\": [{\"iri\": \"https://example.org/onto#\", \"path\": \"onto.ttl\", \"sha256\": 7}]}",
            "{\"documents\": [$valid, null]}",
        )) {
            Files.writeString(bundles.resolve("extension-1.json"), content)
            refused { reader.index("extension-1") }
            refused { reader.document("extension-1", sha256(onto)) }
        }
        Files.write(bundles.resolve("extension-1.json"), byteArrayOf(0x7B, 0xFF.toByte(), 0x7D))
        refused { reader.index("extension-1") }

        // The index itself is a plain file of the directory, within its size limit, named after a bundle.
        Files.delete(bundles.resolve("extension-1.json"))
        refused { reader.index("extension-1") }
        val outside = Files.writeString(temporary.resolve("outside.json"), "{\"documents\": [$valid]}")
        Files.createSymbolicLink(bundles.resolve("extension-1.json"), outside)
        refused { reader.index("extension-1") }
        RandomAccessFile(bundles.resolve("extension-5.json").toFile(), "rw").use { it.setLength(1024L * 1024 + 1) }
        refused { reader.index("extension-5") }
        for (id in listOf("", "../outside", "extension 1", "-extension", "a".repeat(129), "extension-1.json")) {
            refused { reader.index(id) }
            refused { reader.document(id, sha256(onto)) }
        }
    }

    @Test
    fun `has no bundle without a bundle directory`() {
        seal("extension-1", "onto.ttl" to onto)
        for (reader in listOf(SealedAssetBundles(null), SealedAssetBundles(temporary.resolve("absent")),
            SealedAssetBundles(bundles.resolve("extension-1.json")))) {
            refused { reader.index("extension-1") }
            refused { reader.document("extension-1", sha256(onto)) }
        }
        // The configured directory may be reached through a link, as the codec is given its real path.
        val link = Files.createSymbolicLink(temporary.resolve("link"), bundles)
        assertArrayEquals(onto, SealedAssetBundles(link).document("extension-1", sha256(onto))!!.bytes)
    }

    private fun refused(read: () -> Any?) {
        assertThrows(IOException::class.java) { read() }
    }

    private fun seal(bundleId: String, vararg documents: Pair<String, ByteArray>): ByteArray {
        for ((path, bytes) in documents) {
            val file = bundles.resolve(path)
            Files.createDirectories(file.parent)
            Files.write(file, bytes)
        }
        return index(bundleId, *documents.map { (path, bytes) -> entry(path, sha256(bytes)) }.toTypedArray())
    }

    private fun index(bundleId: String, vararg entries: String): ByteArray {
        Files.createDirectories(bundles)
        val bytes = "{\n  \"documents\": [\n    ${entries.joinToString(",\n    ")}\n  ]\n}\n".toByteArray()
        Files.write(bundles.resolve("$bundleId.json"), bytes)
        return bytes
    }

    private fun entry(path: String, sha256: String, iri: String = "https://example.org/extension/${path.substringAfterLast('/')}#") =
        "{\"iri\": \"$iri\", \"path\": \"$path\", \"sha256\": \"$sha256\"}"

    private fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}
