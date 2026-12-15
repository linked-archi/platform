package org.linkedarchi.platform.hosted

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.time.Instant
import java.time.OffsetDateTime
import java.util.HexFormat
import java.util.concurrent.Semaphore
import org.linkedarchi.platform.Json
import org.linkedarchi.platform.editing.EditingFailure
import org.linkedarchi.platform.editing.InspectedAssetBundle
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate

internal class AssetBundleFailure(val status: Int, val code: String, message: String) : RuntimeException(message)

/** A document of a set as it is submitted: its IRI, the file name its author's tool gave it, and its Turtle. */
internal class SubmittedAssetDocument(val iri: String, val name: String, val content: ByteArray)

data class PublishedAssetDocument(val iri: String, val path: String, val sha256: String)

/** [metamodels] is the JSON array the database keeps: the IRI, name and language version of each metamodel of the set. */
data class PublishedAssetBundle(val id: String, val sha256: String, val namespace: String,
                                val documents: List<PublishedAssetDocument>, val metamodels: String, val publishedAt: Instant)

/** A document answered at its address, with the SHA-256 that names its bytes. */
internal class ServedAssetDocument(val sha256: String, val content: ByteArray)

/**
 * The files of published sets in the directory the model codec reads. The database is their record: a bundle
 * the directory lacks is written from it before the codec, or a route, reads it. The codec checks every file
 * against the index each time, so a copy is never trusted for more than being there.
 */
internal class PublishedAssetFiles(private val jdbc: JdbcClient, private val directory: Path?) {
    /** Puts the files of [bundleId] in place when the database has the bundle and the directory lacks part of it. */
    fun restore(bundleId: String) {
        if (directory == null || !publishedBundleId.matches(bundleId)) return
        val root = directory.toRealPath()
        val paths = jdbc.sql("SELECT path FROM hosted_asset_bundle_documents WHERE bundle_id = :id").param("id", bundleId)
            .query(String::class.java).list().filterNotNull()
        if (paths.isEmpty() || (listOf("$bundleId.json") + paths).all { Files.isRegularFile(root.resolve(it), NOFOLLOW_LINKS) }) return
        val index = jdbc.sql("SELECT index_bytes FROM hosted_asset_bundles WHERE bundle_id = :id").param("id", bundleId)
            .query(ByteArray::class.java).single()
        val documents = jdbc.sql("""
            SELECT e.path, e.sha256, d.content FROM hosted_asset_bundle_documents e
              JOIN hosted_asset_documents d ON d.sha256 = e.sha256 WHERE e.bundle_id = :id
        """.trimIndent()).param("id", bundleId)
            .query { row, _ -> StoredDocument(row.getString(1), row.getString(2), row.getBytes(3)) }.list()
        write(root, bundleId, index, documents)
    }

    class StoredDocument(val path: String, val sha256: String, val content: ByteArray)

    companion object {
        /** Writes a bundle as the codec reads it: the documents in a folder of their own, then the index that names them. */
        fun write(root: Path, bundleId: String, index: ByteArray, documents: List<StoredDocument>) {
            val folder = root.resolve(bundleId)
            // Two readers may put the same bundle in place at once: both write the same bytes.
            try { Files.createDirectory(folder) } catch (_: FileAlreadyExistsException) {}
            if (!Files.isDirectory(folder, NOFOLLOW_LINKS)) throw IOException("The folder of a metamodel bundle is not a directory.")
            for (document in documents) {
                if (sha256(document.content) != document.sha256) throw IOException("A stored metamodel document differs from its SHA-256.")
                val target = root.resolve(document.path)
                if (target.parent != folder) throw IOException("A stored metamodel document is outside its bundle.")
                place(target, document.content)
            }
            // Last: a reader that finds the index finds the documents it lists.
            place(root.resolve("$bundleId.json"), index)
        }

        private fun place(target: Path, bytes: ByteArray) {
            val temporary = Files.createTempFile(target.parent, ".${target.fileName}.", ".tmp")
            try {
                Files.write(temporary, bytes)
                Files.move(temporary, target, ATOMIC_MOVE, REPLACE_EXISTING)
            } finally { Files.deleteIfExists(temporary) }
        }
    }
}

/** The identifier of a published bundle: the SHA-256 of its entries. An operator's own bundle has another form of name. */
internal val publishedBundleId = Regex("[a-f0-9]{64}")

internal fun sha256(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

/**
 * Metamodel sets a workspace publishes (PD-16). The platform stores what an authoring tool generated and answers
 * each document at its IRI: it accepts a set only under its own address, and only when the kernel reads it. A
 * set, once published, is not changed. Publishing changes no model: a version pins a bundle by its own change.
 */
@Service
internal class PublishedAssetBundles(
    private val jdbc: JdbcClient,
    private val workspaces: WorkspaceRegistry,
    private val backends: HostedModelBackends,
    transactions: PlatformTransactionManager,
    @Value("\${linked-archi.web.public-origin:}") origin: String,
) {
    private val logger = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactions)
    private val origin = origin.trim().takeIf { it.isNotEmpty() }?.also {
        require(publicOrigin.matches(it)) { "The public origin is a scheme and host, such as https://platform.example.org." }
    }
    // A publication holds its documents in memory and runs the codec once.
    private val publications = Semaphore(1)

    /** Whether this installation publishes sets: it knows its address, and has the codec and the directory it reads. */
    val offered: Boolean get() = origin != null && backends.codec != null && backends.bundleDirectory != null

    /** The address the sets of a workspace are under, when its identifiers can be part of one. */
    fun namespace(tenantId: String, workspaceId: String): String? =
        origin?.takeIf { segment.matches(tenantId) && segment.matches(workspaceId) }?.let { "$it/meta/$tenantId/$workspaceId/" }

    /** Whether a member with [role] publishes sets for this workspace on this installation. */
    fun publishes(tenantId: String, workspaceId: String, role: String): Boolean =
        offered && role == "administrator" && namespace(tenantId, workspaceId) != null

    /** Refuses an account that is not an administrator of the workspace: asked before a set is read from a request. */
    fun requirePublisher(tenantId: String, workspaceId: String, principal: HostedPrincipal) = authorize(tenantId, workspaceId, principal)

    /** The sets of a workspace, for its members, in the order they were published. */
    fun list(tenantId: String, workspaceId: String, principal: HostedPrincipal): Pair<WorkspaceMembership, List<PublishedAssetBundle>> {
        val membership = workspaces.find(tenantId, workspaceId, principal) ?: missing()
        val ids = jdbc.sql("""
            SELECT bundle_id FROM hosted_asset_bundles WHERE tenant_id = :tenantId AND workspace_id = :workspaceId
             ORDER BY published_at, bundle_id
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId).query(String::class.java).list().filterNotNull()
        return membership to ids.map { checkNotNull(read(it)) }
    }

    /**
     * The pin of the set [bundleId] when this workspace published it and the installation offers its sets: a
     * model of the workspace may then adopt it. A set of another workspace, or none, is null.
     */
    fun pin(tenantId: String, workspaceId: String, bundleId: String): String? =
        if (!offered || !publishedBundleId.matches(bundleId)) null else jdbc.sql("""
            SELECT sha256 FROM hosted_asset_bundles
             WHERE bundle_id = :id AND tenant_id = :tenantId AND workspace_id = :workspaceId
        """.trimIndent()).param("id", bundleId).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .query(String::class.java).optional().orElse(null)

    /**
     * The index of a set of this workspace as the database keeps it, for its members: the pin covers these
     * bytes. A tool reads them to open a model on the set before any version pins it.
     */
    fun index(tenantId: String, workspaceId: String, principal: HostedPrincipal, bundleId: String): ByteArray {
        workspaces.find(tenantId, workspaceId, principal) ?: missing()
        if (!publishedBundleId.matches(bundleId)) missing()
        return jdbc.sql("""
            SELECT index_bytes FROM hosted_asset_bundles
             WHERE bundle_id = :id AND tenant_id = :tenantId AND workspace_id = :workspaceId
        """.trimIndent()).param("id", bundleId).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .query(ByteArray::class.java).optional().orElse(null) ?: missing()
    }

    /** One document of such a set, named by the SHA-256 its index gives it. */
    fun document(tenantId: String, workspaceId: String, principal: HostedPrincipal, bundleId: String, sha256: String): ByteArray {
        workspaces.find(tenantId, workspaceId, principal) ?: missing()
        if (!publishedBundleId.matches(bundleId) || !publishedBundleId.matches(sha256)) missing()
        // Two documents of a set may have the same bytes: either row answers them.
        return jdbc.sql("""
            SELECT d.content FROM hosted_asset_bundles b
              JOIN hosted_asset_bundle_documents e ON e.bundle_id = b.bundle_id
              JOIN hosted_asset_documents d ON d.sha256 = e.sha256
             WHERE b.bundle_id = :id AND b.tenant_id = :tenantId AND b.workspace_id = :workspaceId AND e.sha256 = :sha256
             LIMIT 1
        """.trimIndent()).param("id", bundleId).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .param("sha256", sha256).query(ByteArray::class.java).optional().orElse(null) ?: missing()
    }

    /** Publishes a set, or answers the bundle when this workspace has published the same set already. */
    internal fun publish(tenantId: String, workspaceId: String, principal: HostedPrincipal,
                         submitted: List<SubmittedAssetDocument>): Pair<PublishedAssetBundle, Boolean> {
        authorize(tenantId, workspaceId, principal)
        val codec = backends.codec
        val root = namespace(tenantId, workspaceId)
        if (!offered || codec == null || root == null)
            throw AssetBundleFailure(503, "unavailable", "This installation does not publish metamodel sets for this workspace.")
        val set = describe(root, submitted)
        if (!publications.tryAcquire()) throw AssetBundleFailure(503, "unavailable", "Another set is being published. Retry shortly.")
        try {
            existing(set, tenantId, workspaceId)?.let { return it to false }
            // The kernel is the contract of a generated set: the codec loads it, away from the directory in use.
            val inspected = staged { stage ->
                PublishedAssetFiles.write(stage, set.id, set.index, set.documents)
                try { codec.inspect(set.id, stage) }
                catch (failure: EditingFailure) { throw AssetBundleFailure(422, "invalid_asset_bundle", failure.message ?: "The set could not be loaded.") }
            }
            val published = try {
                transaction.execute { store(tenantId, workspaceId, principal, set, inspected) }
            } catch (_: DuplicateKeyException) {
                // Published meanwhile: the same set by another request, or another set under the same address.
                existing(set, tenantId, workspaceId)?.let { return it to false } ?: taken(set.namespace)
            }
            try { backends.published.restore(set.id) }
            catch (failure: IOException) { logger.warn("Published metamodel set was not copied ({})", failure.javaClass.simpleName) }
            return checkNotNull(published) to true
        } catch (failure: IOException) {
            logger.warn("Metamodel set publication failed ({})", failure.javaClass.simpleName)
            throw AssetBundleFailure(503, "unavailable", "The metamodel set could not be checked. Retry later.")
        } finally { publications.release() }
    }

    /** The document published at [url], for anyone who asks. */
    internal fun served(url: String): ServedAssetDocument? = jdbc.sql("""
        SELECT e.sha256, d.content FROM hosted_asset_bundle_documents e
          JOIN hosted_asset_documents d ON d.sha256 = e.sha256 WHERE e.url = :url
    """.trimIndent()).param("url", url).query { row, _ -> ServedAssetDocument(row.getString(1), row.getBytes(2)) }
        .optional().orElse(null)

    /** The address a request for [path] on this installation stands for, or null without a public origin. */
    internal fun address(path: String): String? = origin?.let { it + path }

    private fun authorize(tenantId: String, workspaceId: String, principal: HostedPrincipal, lock: Boolean = false) {
        val role = jdbc.sql("""
            SELECT m.role FROM workspaces w
              JOIN workspace_memberships m ON m.tenant_id = w.tenant_id AND m.workspace_id = w.id
             WHERE w.tenant_id = :tenantId AND w.id = :workspaceId AND m.issuer = :issuer AND m.subject = :subject
        """.trimIndent() + if (lock) " FOR SHARE OF m, w" else "")
            .param("tenantId", tenantId).param("workspaceId", workspaceId)
            .param("issuer", principal.issuer).param("subject", principal.subject)
            .query(String::class.java).optional().orElse(null) ?: missing()
        if (role != "administrator")
            throw AssetBundleFailure(403, "forbidden", "Publishing a metamodel set requires an administrator of the workspace.")
    }

    /** Checks the submitted documents and their addresses, and names the bundle by its entries. */
    private fun describe(root: String, submitted: List<SubmittedAssetDocument>): SubmittedSet {
        if (submitted.isEmpty() || submitted.size > MAX_DOCUMENTS) invalid("A set has 1 to $MAX_DOCUMENTS documents.")
        if (submitted.sumOf { it.content.size.toLong() } > MAX_SET_BYTES) invalid("A set is at most 8 MiB.")
        var namespace: String? = null
        val entries = submitted.map { document ->
            if (!documentName.matches(document.name)) invalid("Name each document as a Turtle file, such as service-onto.ttl.")
            if (document.content.isEmpty() || document.content.size > MAX_DOCUMENT_BYTES) invalid("A document is 1 byte to 4 MiB of Turtle.")
            try { UTF_8.newDecoder().decode(ByteBuffer.wrap(document.content)) }
            catch (_: CharacterCodingException) { invalid("A document is not UTF-8.") }
            val address = document.iri.takeIf { it.length <= MAX_IRI && it.startsWith(root) }
                ?.let { documentAddress.matchEntire(it.substring(root.length)) }
                ?: outside(root)
            val (extension, version, name) = address.destructured
            val base = "$root$extension/$version/"
            if (namespace != null && namespace != base) outside(root)
            namespace = base
            Entry(document.iri, "$base$name", document.name, sha256(document.content), document.content)
        }
        if (entries.map { it.url }.toSet().size != entries.size) invalid("Two documents of the set have the same address.")
        if (entries.map { it.name.lowercase() }.toSet().size != entries.size) invalid("Two documents of the set have the same file name.")
        val id = sha256(entries.map { "${it.iri}\t${it.name}\t${it.sha256}\n" }.sorted().joinToString("").toByteArray(UTF_8))
        val listed = entries.sortedBy { it.iri }.map { PublishedAssetDocument(it.iri, "$id/${it.name}", it.sha256) }
        val index = (Json.encode(mapOf("documents" to listed.map {
            linkedMapOf("iri" to it.iri, "path" to it.path, "sha256" to it.sha256)
        })) + "\n").toByteArray(UTF_8)
        return SubmittedSet(id, checkNotNull(namespace), index, entries.associateBy({ it.iri }, { it.url }), listed,
            entries.map { PublishedAssetFiles.StoredDocument("$id/${it.name}", it.sha256, it.content) })
    }

    /** This set, when the workspace has published it. Another set under its address refuses the publication. */
    private fun existing(set: SubmittedSet, tenantId: String, workspaceId: String): PublishedAssetBundle? {
        val owner = jdbc.sql("SELECT bundle_id, tenant_id, workspace_id FROM hosted_asset_bundles WHERE namespace = :namespace")
            .param("namespace", set.namespace)
            .query { row, _ -> Triple(row.getString(1), row.getString(2), row.getString(3)) }.optional().orElse(null) ?: return null
        if (owner != Triple(set.id, tenantId, workspaceId)) taken(set.namespace)
        return read(set.id)
    }

    private fun store(tenantId: String, workspaceId: String, principal: HostedPrincipal, set: SubmittedSet,
                      inspected: InspectedAssetBundle): PublishedAssetBundle {
        // The role is read again with the write: a revocation made while the codec ran refuses it.
        authorize(tenantId, workspaceId, principal, lock = true)
        for (document in set.documents) jdbc.sql("""
            INSERT INTO hosted_asset_documents (sha256, content) VALUES (:sha256, :content) ON CONFLICT (sha256) DO NOTHING
        """.trimIndent()).param("sha256", document.sha256).param("content", document.content).update()
        jdbc.sql("""
            INSERT INTO hosted_asset_bundles (bundle_id, tenant_id, workspace_id, sha256, namespace, index_bytes, metamodels,
                                              publisher_issuer, publisher_subject)
            VALUES (:id, :tenantId, :workspaceId, :sha256, :namespace, :index, CAST(:metamodels AS jsonb), :issuer, :subject)
        """.trimIndent()).param("id", set.id).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .param("sha256", inspected.sha256).param("namespace", set.namespace).param("index", set.index)
            .param("metamodels", Json.encode(inspected.metamodels.map {
                linkedMapOf("iri" to it.iri, "name" to it.name, "version" to it.version)
            })).param("issuer", principal.issuer).param("subject", principal.subject).update()
        for (document in set.listed) jdbc.sql("""
            INSERT INTO hosted_asset_bundle_documents (bundle_id, url, iri, path, sha256) VALUES (:id, :url, :iri, :path, :sha256)
        """.trimIndent()).param("id", set.id).param("url", set.urls.getValue(document.iri)).param("iri", document.iri)
            .param("path", document.path).param("sha256", document.sha256).update()
        jdbc.sql("""
            INSERT INTO audit_events (tenant_id, workspace_id, actor_issuer, actor_subject, action, outcome, details)
            VALUES (:tenantId, :workspaceId, :issuer, :subject, 'workspace.asset-bundle.publish', 'succeeded', CAST(:details AS jsonb))
        """.trimIndent()).param("tenantId", tenantId).param("workspaceId", workspaceId)
            .param("issuer", principal.issuer).param("subject", principal.subject)
            // The record names the bundled set the kernel loaded the set beside: a set's own pin does not cover it.
            .param("details", Json.encode(linkedMapOf("bundle" to set.id, "sha256" to inspected.sha256, "namespace" to set.namespace,
                "bundledAssetsSha256" to inspected.bundledAssets)))
            .update()
        return checkNotNull(read(set.id))
    }

    private fun read(bundleId: String): PublishedAssetBundle? {
        val documents = jdbc.sql("SELECT iri, path, sha256 FROM hosted_asset_bundle_documents WHERE bundle_id = :id ORDER BY iri")
            .param("id", bundleId)
            .query { row, _ -> PublishedAssetDocument(row.getString(1), row.getString(2), row.getString(3)) }.list()
        return jdbc.sql("SELECT sha256, namespace, CAST(metamodels AS text), published_at FROM hosted_asset_bundles WHERE bundle_id = :id")
            .param("id", bundleId)
            .query { row, _ ->
                PublishedAssetBundle(bundleId, row.getString(1), row.getString(2), documents, row.getString(3),
                    instant(row.getObject(4, OffsetDateTime::class.java)))
            }.optional().orElse(null)
    }

    private fun <T> staged(work: (Path) -> T): T {
        val directory = Files.createTempDirectory("linked-archi-assets-")
        try { return work(directory) }
        finally { Files.walk(directory).use { it.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) } }
    }

    private class Entry(val iri: String, val url: String, val name: String, val sha256: String, val content: ByteArray)

    private class SubmittedSet(val id: String, val namespace: String, val index: ByteArray, val urls: Map<String, String>,
                               val listed: List<PublishedAssetDocument>, val documents: List<PublishedAssetFiles.StoredDocument>)

    private companion object {
        const val MAX_DOCUMENTS = 64
        const val MAX_DOCUMENT_BYTES = 4 * 1024 * 1024
        const val MAX_SET_BYTES = 8L * 1024 * 1024
        const val MAX_IRI = 2048
        val publicOrigin = Regex("https?://[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(?::[0-9]{1,5})?")
        val segment = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,127}")
        val documentName = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,123}\\.ttl")
        /**
         * `<extension>/<version>/<document>` after the address of the workspace, with an optional fragment of the
         * characters an IRI allows there.
         */
        val documentAddress = Regex("([a-z0-9][a-z0-9-]{0,62})/([A-Za-z0-9][A-Za-z0-9._-]{0,31})/([A-Za-z0-9][A-Za-z0-9._-]{0,127})" +
            "(?:#[^\\s\\p{Cntrl}#<>\"{}|\\\\^`]*)?")

        fun missing(): Nothing = throw AssetBundleFailure(404, "not_found", "The requested resource was not found.")
        fun invalid(message: String): Nothing = throw AssetBundleFailure(422, "invalid_asset_bundle", message)
        fun outside(root: String): Nothing =
            invalid("Every document of a set is under one address of the form ${root}<extension>/<version>/<document>.")
        fun taken(namespace: String): Nothing =
            throw AssetBundleFailure(409, "asset_namespace_taken", "Another set is published under $namespace. Publish this one under a new version.")
    }
}
