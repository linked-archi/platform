package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.GZIPOutputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream

/**
 * A Workspace archive and a metamodel folder in [folder], with no more in them than the service checks for. A test that
 * asks for the Workspace page starts the service with [settings]. The archive's module is empty, so the page opens nothing.
 */
internal class SyntheticWorkspaceBuild(private val folder: Path) {
    private val archive = archive()
    private val assets = Files.createDirectory(folder.resolve("assets"))
    val archiveSha256 = digest(Files.readAllBytes(archive))
    val assetsSha256: String

    init {
        val ontology = Files.writeString(assets.resolve("core.ttl"), "@prefix arch: <https://example.org/arch#> .")
        assetsSha256 = digest("core.ttl\t${digest(Files.readAllBytes(ontology))}\n".toByteArray())
    }

    /** The properties that make the service serve this build and open [model] of [tenant] when the address names no model. */
    fun settings(tenant: String, model: String): Array<String> = arrayOf(
        "--linked-archi.workspace-delivery.archive=$archive",
        "--linked-archi.workspace-delivery.sha256=$archiveSha256",
        "--linked-archi.workspace-delivery.metamodel-assets=$assets",
        "--linked-archi.workspace-delivery.metamodel-sha256=$assetsSha256",
        "--linked-archi.workspace-delivery.tenant-id=$tenant",
        "--linked-archi.workspace-delivery.model-id=$model",
    )

    private fun archive(): Path {
        val archive = folder.resolve("workspace.tgz")
        val entries = mapOf(
            "package/package.json" to """{"name":"@linked.archi/workspace","version":"$VERSION"}""",
            "package/dist/la-workspace.js" to "export {}",
            "package/dist/third-party-licences.txt" to LICENCES,
            "package/dist/la-gram-session/index.html" to "<!doctype html>",
            "package/dist/metamodel-studio/index.html" to "<!doctype html>",
        )
        TarArchiveOutputStream(GZIPOutputStream(Files.newOutputStream(archive))).use { tar ->
            for ((name, text) in entries) {
                val bytes = text.toByteArray()
                tar.putArchiveEntry(TarArchiveEntry(name).apply { size = bytes.size.toLong() })
                tar.write(bytes)
                tar.closeArchiveEntry()
            }
        }
        return archive
    }

    private fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    companion object {
        const val VERSION = "0.2.0-test"
        const val LICENCES = "Copyright © 2026 Zoë Example"
    }
}
