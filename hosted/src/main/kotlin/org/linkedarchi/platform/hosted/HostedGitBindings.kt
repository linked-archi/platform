package org.linkedarchi.platform.hosted

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import org.linkedarchi.platform.editing.HostedGitBinding
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.stereotype.Component

@ConfigurationProperties("linked-archi.git")
internal data class HostedGitSettings(
    val outboxRoot: Path? = null,
    val modelFile: String = "model.trig",
    val knownHosts: Path? = null,
    val repositories: List<Repository> = emptyList(),
) {
    data class Repository(
        val tenantId: String,
        val modelId: String,
        val workUrl: String,
        val publicationUrl: String,
        val identityFile: Path,
        /** The service identity may write the working repository: delivery starts each branch's working ref. */
        val startWorkingRefs: Boolean = false,
    )
}

@Component
@EnableConfigurationProperties(HostedGitSettings::class)
internal class HostedGitBindings(settings: HostedGitSettings, storage: HostedModelStorageSettings) {
    private val byModel = buildMap {
        if (settings.repositories.isEmpty()) return@buildMap
        val configuredRoot = requireNotNull(settings.outboxRoot) { "A Git outbox is required for hosted Git bindings." }
        val knownHosts = requireNotNull(settings.knownHosts) { "Pinned SSH host keys are required for hosted Git bindings." }
        val outboxRoot = Files.createDirectories(configuredRoot).toRealPath()
        storage.gitRoot?.let { Files.createDirectories(it).toRealPath() }?.let { privateRoot ->
            require(!outboxRoot.startsWith(privateRoot) && !privateRoot.startsWith(outboxRoot)) {
                "The hosted Git outbox must be separate from private model storage."
            }
        }
        val repositories = mutableSetOf<Triple<String, Int, String>>()
        for (binding in settings.repositories) {
            require(id.matches(binding.tenantId) && id.matches(binding.modelId)) { "Invalid hosted Git model binding." }
            val model = binding.tenantId to binding.modelId
            val remotes = setOf(repositoryIdentity(binding.workUrl), repositoryIdentity(binding.publicationUrl))
            require(model !in this && remotes.all(repositories::add)) {
                "Each hosted model must use a dedicated Git repository binding."
            }
            put(model, HostedGitBinding(binding.workUrl, binding.publicationUrl, binding.identityFile,
                knownHosts, outboxRoot, settings.modelFile, binding.startWorkingRefs))
        }
    }

    fun find(tenant: String, model: String): HostedGitBinding? = byModel[tenant to model]

    private companion object {
        val id = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")

        fun repositoryIdentity(url: String): Triple<String, Int, String> {
            val uri = URI(url)
            val host = requireNotNull(uri.host) { "A hosted Git repository must have an SSH hostname." }
            return Triple(host.lowercase(Locale.ROOT).trimEnd('.'), if (uri.port == -1) 22 else uri.port,
                uri.normalize().path.trimEnd('/').removeSuffix(".git"))
        }
    }
}
