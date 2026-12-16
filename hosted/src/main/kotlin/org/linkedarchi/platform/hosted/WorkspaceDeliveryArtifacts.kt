package org.linkedarchi.platform.hosted

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper

/** Snapshot the verified artifacts at startup so requests only read the selected bytes. */
internal class WorkspaceDeliveryArtifacts(archive: Path, expectedSha256: String, assetRoot: Path, expectedAssetSha256: String) {
    val buildSha256 = checkedDigest(expectedSha256)
    val assetSha256 = checkedDigest(expectedAssetSha256)
    private val build = openPackage(archive, buildSha256)
    private val assets = readAssets(assetRoot)
    val version: String = build.version
    val assetsManifest: Map<String, Map<String, String>>

    init {
        val files = assets.toSortedMap().mapValues { (_, bytes) -> sha256(bytes) }
        val index = buildString {
            for ((path, digest) in files) append(path).append('\t').append(digest).append('\n')
        }
        require(sha256(index.toByteArray(Charsets.UTF_8)) == assetSha256) {
            "The installed Workspace metamodel files differ from their SHA-256 pin."
        }
        assetsManifest = mapOf("files" to files)
    }

    fun buildFile(path: String): ByteArray? = build.files[path]
    fun assetFile(path: String): ByteArray? = assets[path]

    private data class WorkspacePackage(val version: String, val files: Map<String, ByteArray>)

    private companion object {
        const val PACKAGE_NAME = "@linked.archi/workspace"
        const val NPM_METADATA_LIMIT = 64 * 1024
        const val COMPRESSED_LIMIT = 32 * 1024 * 1024
        const val TAR_LIMIT = 96 * 1024 * 1024
        const val ASSETS_LIMIT = 64 * 1024 * 1024
        const val FILE_LIMIT = 16 * 1024 * 1024
        const val ENTRY_LIMIT = 8192
        val requiredFiles = listOf("la-workspace.js", "la-gram-session/index.html", "metamodel-studio/index.html")
        val shaPattern = Regex("[a-f0-9]{64}")
        val safeSegment = Regex("[A-Za-z0-9._-]+")
        val versionPattern = Regex(
            "(?:0|[1-9][0-9]*)\\.(?:0|[1-9][0-9]*)\\.(?:0|[1-9][0-9]*)" +
                "(?:-[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?(?:\\+[0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*)?",
        )
        val json = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()

        fun checkedDigest(digest: String): String {
            require(shaPattern.matches(digest)) { "A Workspace delivery pin must be a lowercase SHA-256 digest." }
            return digest
        }

        fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun safePath(path: String): Boolean =
            path.length <= 512 && path.split('/').all { safeSegment.matches(it) && it != "." && it != ".." }

        fun readFile(path: Path, limit: Int): ByteArray {
            require(Files.isRegularFile(path, NOFOLLOW_LINKS)) { "Workspace delivery artifacts must be regular files." }
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
            require(bytes.size <= limit) { "A Workspace delivery artifact exceeds its size limit." }
            return bytes
        }

        fun openPackage(path: Path, expected: String): WorkspacePackage {
            val bytes = readFile(path, COMPRESSED_LIMIT)
            require(sha256(bytes) == expected) { "The Workspace npm archive differs from its SHA-256 pin." }
            val files = linkedMapOf<String, ByteArray>()
            val entries = mutableSetOf<String>()
            var version: String? = null
            GZIPInputStream(ByteArrayInputStream(bytes)).use { gzip ->
                val bounded = LimitedTarInput(gzip)
                TarArchiveInputStream(bounded).use { tar ->
                    while (true) {
                        val entry = tar.nextEntry ?: break
                        val name = entry.name.removeSuffix("/")
                        require(entry.isCheckSumOK && safePath(name) && (name == "package" || name.startsWith("package/")) &&
                            entries.add(name) && entries.size <= ENTRY_LIMIT) {
                            "The Workspace npm archive has an invalid or duplicate entry."
                        }
                        if (entry.linkFlag == TarConstants.LF_DIR && entry.size == 0L) continue
                        require((entry.linkFlag == TarConstants.LF_NORMAL || entry.linkFlag == TarConstants.LF_OLDNORM) &&
                            !entry.isDirectory && !entry.isSparse && name.startsWith("package/") &&
                            entry.size in 0L..FILE_LIMIT.toLong()) {
                            "The Workspace npm archive contains an unsupported entry."
                        }
                        if (name == "package/package.json") {
                            require(entry.size <= NPM_METADATA_LIMIT) { "The Workspace npm metadata is too large." }
                            version = readVersion(tar.readNBytes(entry.size.toInt()))
                        } else if (name.startsWith("package/dist/")) {
                            files[name.removePrefix("package/dist/")] = tar.readNBytes(entry.size.toInt())
                        }
                    }
                    // Finish decoding to check gzip integrity and reject data after the tar terminator.
                    val padding = bounded.readAllBytes()
                    require(padding.all { it == 0.toByte() }) { "The Workspace npm archive has trailing data." }
                }
            }
            val packageVersion = requireNotNull(version) { "The npm archive lacks the Workspace package metadata." }
            // The module, and the two pages the hosted service serves for the Workspace to frame: la-gram's editing
            // session and the Metamodel Studio's (PD-21). A build without one would offer an action that cannot start.
            require(requiredFiles.all { files[it]?.isNotEmpty() == true }) {
                "The npm archive lacks the Workspace module, staged editor or Metamodel Studio page."
            }
            return WorkspacePackage(packageVersion, files)
        }

        fun readVersion(bytes: ByteArray): String {
            val pkg = json.readTree(bytes)
            require(pkg?.isObject == true && pkg.path("name").stringValue() == PACKAGE_NAME) {
                "The npm archive must contain the $PACKAGE_NAME package."
            }
            val version = pkg.path("version").stringValue().orEmpty()
            val prerelease = version.substringBefore('+').substringAfter('-', "")
            require(version.length <= 128 && versionPattern.matches(version) &&
                prerelease.split('.').none { it.length > 1 && it[0] == '0' && it.all(Char::isDigit) }) {
                "The Workspace npm package must specify an exact SemVer version."
            }
            return version
        }

        fun readAssets(root: Path): Map<String, ByteArray> {
            require(Files.isDirectory(root, NOFOLLOW_LINKS)) { "The Workspace metamodel assets directory is unavailable." }
            val files = linkedMapOf<String, ByteArray>()
            var totalBytes = 0
            Files.walk(root).use { paths ->
                paths.skip(1).forEach { path ->
                    val name = root.relativize(path).joinToString("/")
                    require(safePath(name)) { "The Workspace metamodel assets contain an invalid path." }
                    if (!Files.isDirectory(path, NOFOLLOW_LINKS)) {
                        val bytes = readFile(path, FILE_LIMIT)
                        totalBytes += bytes.size
                        require(totalBytes <= ASSETS_LIMIT && files.size < ENTRY_LIMIT) {
                            "The Workspace metamodel assets exceed their size or file-count limit."
                        }
                        files[name] = bytes
                    }
                }
            }
            require(files.isNotEmpty()) { "The Workspace metamodel assets directory is empty." }
            return files
        }
    }

    // Bound the entire expanded TAR stream, including metadata consumed internally by the archive reader.
    private class LimitedTarInput(private val source: InputStream) : InputStream() {
        private var remaining = TAR_LIMIT

        override fun read(): Int {
            checkLimit()
            return source.read().also { if (it >= 0) remaining-- }
        }

        override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            checkLimit()
            return source.read(bytes, offset, minOf(length, remaining)).also { if (it > 0) remaining -= it }
        }

        private fun checkLimit() {
            if (remaining == 0) throw IOException("The expanded Workspace npm archive is too large.")
        }
    }
}
