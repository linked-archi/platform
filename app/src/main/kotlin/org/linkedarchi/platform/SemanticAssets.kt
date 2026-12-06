package org.linkedarchi.platform

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
import java.util.Properties

/** Resolve the live pointer once and retain the exact validation inputs with the import. */
object SemanticAssets {
    @JvmStatic @Throws(IOException::class)
    fun capture(current: Path, importDirectory: Path, format: InputFormat) {
        val bundle = current.toRealPath()
        val hashes = Properties()
        Files.newInputStream(bundle.resolve("files.properties")).use { hashes.load(it) }
        val selected = (format.shapes() + format.ontologies()).distinct().sorted()
        val destination = importDirectory.resolve("semantic-assets")
        Files.createDirectory(destination)
        val retained = linkedMapOf<String, String>()
        for (name in selected) {
            val expected = hashes.getProperty(name) ?: throw IOException("Semantic bundle is missing a required asset")
            val source = bundle.resolve(name).toRealPath()
            if (!source.startsWith(bundle)) throw IOException("Semantic asset is outside its bundle")
            val target = destination.resolve(name)
            Files.createDirectories(target.parent)
            Files.copy(source, target, StandardCopyOption.COPY_ATTRIBUTES)
            val actual = Files.newInputStream(target).use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
                HexFormat.of().formatHex(digest.digest())
            }
            if (actual != expected) throw IOException("Semantic asset changed after publication")
            retained[name] = actual
        }
        Files.copy(bundle.resolve("manifest.json"), importDirectory.resolve("semantic-source.json"))
        Files.writeString(importDirectory.resolve("semantic-manifest.json"), Json.encode(mapOf(
            "schemaVersion" to "linked-archi.import-semantic-assets/v1", "bundleSha256" to bundle.fileName.toString(),
            "files" to retained, "sourceManifest" to "semantic-source.json")))
    }
}
