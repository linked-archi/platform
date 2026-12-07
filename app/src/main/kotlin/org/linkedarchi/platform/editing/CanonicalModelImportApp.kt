package org.linkedarchi.platform.editing

import java.nio.file.Path
import kotlin.system.exitProcess
import org.linkedarchi.platform.Json
import org.linkedarchi.platform.RdfStore

/** Provisions an editable model before its operator adds a hosted workspace binding. */
object CanonicalModelImportApp {
    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 2) { "Pass the operator configuration path and one .ttl or .trig model file." }
        val configuration = Path.of(args[0]).toRealPath()
        val config = EditingRecords.parse(readUtf8File(configuration, 64 * 1024))
        val (tenantId, modelId) = ModelKey(config.text("tenantId"), config.text("modelId"))
        val source = Path.of(args[1])
        val format = when (source.fileName.toString().substringAfterLast('.', "").lowercase()) {
            "ttl" -> "turtle"
            "trig" -> "trig"
            else -> throw IllegalArgumentException("Use a .ttl or .trig model file.")
        }
        val input = readUtf8File(source.toRealPath(), RdfStore.MAX_RDF_BYTES.toInt())
        val codec = CanonicalModelCodec(
            configuration.parent.resolve(config.text("codec")),
            config.optionalText("bundleDirectory")?.let(configuration.parent::resolve),
        )
        val backend = config.text("backend")
        val bundleId = config.optionalText("bundleId") ?: "la-gram-bundled"
        val digest = config.optionalText("expectedBundleSha256")
        val store = when (backend) {
            "git" -> PublishedModelStore.git(configuration.parent.resolve(config.text("gitRoot")))
            "rdf4j" -> PublishedModelStore.rdf4j(config.text("rdf4jServer"), config.text("rdf4jRepository"))
            else -> throw IllegalArgumentException("Use the git or rdf4j editing backend.")
        }
        try {
            store.use {
                val branch = it.provisionNormalized(tenantId, modelId, input, format, codec, bundleId, digest)
                val manifest = checkNotNull(it.storageManifest(tenantId, modelId, branch.getValue("headVersion") as String))
                println(Json.encode(mapOf(
                    "tenantId" to tenantId,
                    "modelId" to modelId,
                    "modelIri" to manifest.getValue("modelIri"),
                    "backend" to backend,
                    "sourceSha256" to sha256(input),
                    "main" to branch,
                    "manifest" to manifest,
                )))
            }
        } catch (failure: EditingFailure) {
            System.err.println(Json.encode(mapOf("code" to failure.code, "message" to failure.message)))
            exitProcess(2)
        }
    }
}
