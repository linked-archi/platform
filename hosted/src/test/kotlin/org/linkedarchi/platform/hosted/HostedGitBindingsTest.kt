package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class HostedGitBindingsTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `a model gets only its dedicated repository binding`() {
        val knownHosts = Files.createFile(temporary.resolve("known_hosts"))
        val identity = Files.createFile(temporary.resolve("identity"))
        val remote = "ssh://git@git.example.org/architecture/shop.git"
        val shop = HostedGitSettings.Repository("tenant-a", "shop", remote, remote, identity)
        val settings = HostedGitSettings(temporary.resolve("outbox"), knownHosts = knownHosts, repositories = listOf(shop))
        val bindings = HostedGitBindings(settings, HostedModelStorageSettings())
        assertNotNull(bindings.find("tenant-a", "shop"))
        assertNull(bindings.find("tenant-b", "shop"))
        val alias = "ssh://publisher@GIT.EXAMPLE.ORG:22/architecture/shop"
        val second = shop.copy(tenantId = "tenant-b", workUrl = alias, publicationUrl = alias)
        assertThrows(IllegalArgumentException::class.java) {
            HostedGitBindings(settings.copy(repositories = listOf(shop, second)), HostedModelStorageSettings())
        }
    }
}
