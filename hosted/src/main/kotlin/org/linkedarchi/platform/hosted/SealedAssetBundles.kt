package org.linkedarchi.platform.hosted

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** One document of a sealed bundle, as the index names and pins it. */
internal class SealedAssetDocument(val path: String, val bytes: ByteArray)

/**
 * Reads the sealed metamodel bundles the model codec validates against, under the codec's rules: an index named
 * after the bundle beside the documents it lists, each a plain file inside the bundle directory. The pin of a
 * model version covers the index bytes, so the index is answered as stored and a document only while it has the
 * SHA-256 the index gives it. A bundle that is missing or broken raises [IOException].
 */
internal class SealedAssetBundles(private val directory: Path?) {
    /** The index as stored, when it is one the codec would read. */
    fun index(bundleId: String): ByteArray = read(root(), indexName(bundleId), INDEX_BYTES).also(::entries)

    /** The document the index of [bundleId] lists with this SHA-256, or null when it lists none. */
    fun document(bundleId: String, sha256: String): SealedAssetDocument? {
        val root = root()
        val entry = entries(read(root, indexName(bundleId), INDEX_BYTES)).firstOrNull { it.sha256 == sha256 } ?: return null
        val bytes = read(root, entry.path, DOCUMENT_BYTES)
        if (digest(bytes) != entry.sha256) throw IOException("A sealed metamodel document differs from its index.")
        return SealedAssetDocument(entry.path, bytes)
    }

    private fun root(): Path {
        val configured = directory ?: throw IOException("No sealed metamodel bundle directory is configured.")
        return configured.toRealPath().also {
            if (!Files.isDirectory(it, NOFOLLOW_LINKS)) throw IOException("The sealed metamodel bundle directory is unavailable.")
        }
    }

    private class Entry(val path: String, val sha256: String)

    private companion object {
        const val INDEX_BYTES = 1024 * 1024
        const val DOCUMENT_BYTES = 16 * 1024 * 1024
        const val DOCUMENT_LIMIT = 256
        val bundleId = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        val safeSegment = Regex("[A-Za-z0-9._-]+")
        val documentIri = Regex("https?://\\S+")
        val documentPath = Regex(".*\\.(?:ttl|trig|nt|nq)", RegexOption.IGNORE_CASE)
        val sha256 = Regex("[a-f0-9]{64}")
        val json: JsonMapper = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()

        fun indexName(id: String): String {
            if (!bundleId.matches(id)) throw IOException("Invalid metamodel bundle identifier.")
            return "$id.json"
        }

        fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        /** Every parent is a directory and the file a regular file, none of them a link, as the codec reads them. */
        fun read(root: Path, relative: String, limit: Int): ByteArray {
            val segments = relative.split('/')
            if (!segments.all { safeSegment.matches(it) && it != "." && it != ".." })
                throw IOException("The metamodel bundle contains an unsafe file path.")
            var path = root
            for (segment in segments.dropLast(1)) {
                path = path.resolve(segment)
                if (!Files.isDirectory(path, NOFOLLOW_LINKS)) throw IOException("Metamodel assets must be inside the sealed bundle directory.")
            }
            path = path.resolve(segments.last())
            if (!Files.isRegularFile(path, NOFOLLOW_LINKS) || Files.size(path) > limit)
                throw IOException("A metamodel asset is not a regular file or is too large.")
            val bytes = Files.newInputStream(path, NOFOLLOW_LINKS).use { it.readNBytes(limit + 1) }
            if (bytes.size > limit) throw IOException("A metamodel asset is too large.")
            return bytes
        }

        fun entries(index: ByteArray): List<Entry> {
            // The codec decodes the index as strict UTF-8 and ignores a byte order mark.
            val text = UTF_8.newDecoder().decode(ByteBuffer.wrap(index)).toString().removePrefix("﻿")
            val manifest = try { json.readTree(text) } catch (failure: Exception) {
                throw IOException("The sealed metamodel bundle index is not valid JSON.", failure)
            }
            val documents = manifest.takeIf { it.isObject }?.get("documents")
            if (documents == null || !documents.isArray || documents.isEmpty || documents.size() > DOCUMENT_LIMIT)
                throw IOException("The sealed metamodel bundle must list its documents.")
            return documents.values().map { entry ->
                val iri = entry.string("iri")
                val path = entry.string("path")
                val pin = entry.string("sha256")
                if (iri == null || path == null || pin == null || !documentIri.matches(iri) || !documentPath.matches(path) ||
                    !sha256.matches(pin)) throw IOException("A sealed metamodel document entry is invalid.")
                Entry(path, pin)
            }
        }

        fun JsonNode.string(name: String): String? = get(name)?.takeIf { it.isString }?.stringValue()
    }
}
