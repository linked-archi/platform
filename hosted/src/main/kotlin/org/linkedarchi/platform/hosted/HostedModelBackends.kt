package org.linkedarchi.platform.hosted

import java.nio.file.Path
import org.linkedarchi.platform.editing.CanonicalModelCodec
import org.linkedarchi.platform.editing.PublishedModelStore
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/**
 * [newModels] names the store for the models that administrators add, `git` or `rdf4j`. An installation with one
 * store does not need it, and with both the default is `git`. [codecMemory] is the memory limit of one run of the model
 * codec, in MB. The default holds what the codec can check in the time that a run has (PD-29).
 */
@ConfigurationProperties("linked-archi.models")
internal data class HostedModelStorageSettings(
    val gitRoot: Path? = null,
    val rdf4j: Rdf4j? = null,
    val codec: Path? = null,
    val bundleDirectory: Path? = null,
    val newModels: String? = null,
    val codecMemory: Int = 1024,
) {
    init {
        require(codecMemory >= MIN_CODEC_MEMORY) {
            "Set linked-archi.models.codec-memory to $MIN_CODEC_MEMORY or more: the model codec cannot read a small model with less."
        }
    }

    data class Rdf4j(val server: String, val repository: String)

    private companion object {
        /** Smallest memory limit, in MB, with which the codec checked the sample model of the starter. */
        const val MIN_CODEC_MEMORY = 256
    }
}

@Component
@EnableConfigurationProperties(HostedModelStorageSettings::class)
internal class HostedModelBackends(settings: HostedModelStorageSettings, jdbc: JdbcClient) : AutoCloseable {
    val bundleDirectory = settings.bundleDirectory

    /** The sets the database keeps, copied into that directory whenever one of them is about to be read from it. */
    val published = PublishedAssetFiles(jdbc, bundleDirectory)
    val codec = settings.codec?.let { CanonicalModelCodec(it, bundleDirectory, settings.codecMemory, prepare = published::restore) }

    /** The bundles a model version can pin beside the bundled assets, read from the directory the codec reads. */
    val bundles = SealedAssetBundles(bundleDirectory)

    private val stores = buildMap {
        settings.gitRoot?.let { put("git", PublishedModelStore.git(it)) }
        settings.rdf4j?.let { put("rdf4j", PublishedModelStore.rdf4j(it.server, it.repository)) }
    }

    /** The store that takes new models, or `null` when the installation has none. */
    val newModels: String? = settings.newModels?.also {
        require(it in stores) { "linked-archi.models.new-models names the store '$it', which this installation does not configure." }
    } ?: listOf("git", "rdf4j").firstOrNull(stores::containsKey)

    fun store(backend: String): PublishedModelStore? = stores[backend]

    override fun close() = stores.values.forEach(PublishedModelStore::close)
}
