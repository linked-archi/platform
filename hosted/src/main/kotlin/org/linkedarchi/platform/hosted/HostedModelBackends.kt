package org.linkedarchi.platform.hosted

import java.nio.file.Path
import org.linkedarchi.platform.editing.CanonicalModelCodec
import org.linkedarchi.platform.editing.PublishedModelStore
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

@ConfigurationProperties("linked-archi.models")
internal data class HostedModelStorageSettings(
    val gitRoot: Path? = null,
    val rdf4j: Rdf4j? = null,
    val codec: Path? = null,
    val bundleDirectory: Path? = null,
) {
    data class Rdf4j(val server: String, val repository: String)
}

@Component
@EnableConfigurationProperties(HostedModelStorageSettings::class)
internal class HostedModelBackends(settings: HostedModelStorageSettings, jdbc: JdbcClient) : AutoCloseable {
    val bundleDirectory = settings.bundleDirectory

    /** The sets the database keeps, copied into that directory whenever one of them is about to be read from it. */
    val published = PublishedAssetFiles(jdbc, bundleDirectory)
    val codec = settings.codec?.let { CanonicalModelCodec(it, bundleDirectory, published::restore) }

    /** The bundles a model version can pin beside the bundled assets, read from the directory the codec reads. */
    val bundles = SealedAssetBundles(bundleDirectory)

    private val stores = buildMap {
        settings.gitRoot?.let { put("git", PublishedModelStore.git(it)) }
        settings.rdf4j?.let { put("rdf4j", PublishedModelStore.rdf4j(it.server, it.repository)) }
    }

    fun store(backend: String): PublishedModelStore? = stores[backend]

    override fun close() = stores.values.forEach(PublishedModelStore::close)
}
