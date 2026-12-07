package org.linkedarchi.platform.editing

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class PublishedModelStoreTest {
    @Test
    fun `version manifests keep explicit asset pins and support legacy records`(@TempDir root: Path) {
        val key = ModelKey("tenant", "model")
        val namespace = "https://example.test/architecture/"
        val defaultAssets = AssetBundle("definition-assets", "0".repeat(64))
        val versionAssets = AssetBundle("version-assets", "1".repeat(64))
        val definition = ModelDefinition("${namespace}model", defaultAssets, graphRoles.associateWith { "${namespace}graph/$it" })
        val trig = "<${definition.graphs.getValue("model")}> { <${definition.modelIri}> <urn:kind> <urn:Model> . }\n"
        val seed = Version("legacy-version", emptyList(), trig)
        val next = Version("pinned-version", listOf(seed.id), trig, assetBundle = versionAssets)
        val main = Branch("main-branch", "main", seed.id)
        GitEditingStore(root).use { store ->
            assertTrue(store.provision(key, definition, main, seed))
            assertTrue(store.publish(key, main.id, seed.id, next))
            assertNull(store.version(key, seed.id)?.assetBundle)
            assertEquals(versionAssets, store.version(key, next.id)?.assetBundle)
        }

        PublishedModelStore.git(root).use { store ->
            assertEquals(defaultAssets.json(), store.version(key.tenantId, key.modelId, seed.id)?.manifest?.get("assetBundle"))
            val version = checkNotNull(store.version(key.tenantId, key.modelId, next.id))
            assertEquals(versionAssets.json(), version.manifest["assetBundle"])
            assertEquals(definition.graphs.map { (role, graph) -> mapOf("role" to role, "iri" to graph) }, version.manifest["graphs"])
            assertEquals(versionAssets.json(), store.storageManifest(key.tenantId, key.modelId, next.id)?.get("assetBundle"))
            assertNull(store.version(key.tenantId, key.modelId, "bad/version"))
            assertNull(store.storageManifest(key.tenantId, key.modelId, "bad/version"))
        }
    }
}
