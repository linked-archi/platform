package org.linkedarchi.platform

import java.nio.file.Path
import java.util.Locale

/** Only formats implemented by this runtime are advertised to clients. */
enum class InputFormat(@JvmField val id: String, @JvmField val label: String,
                       @JvmField val mediaType: String, @JvmField val extension: String) {
    ARCHIMATE("archimate-exchange", "ArchiMate Model Exchange XML", "application/xml", ".xml"),
    BPMN("bpmn", "BPMN 2.0 XML", "application/xml", ".bpmn"),
    PLANTUML("plantuml", "PlantUML", "text/plain", ".puml");

    fun sourceName() = "source$extension"
    fun converter(archimateJar: Path): Path = if (this == ARCHIMATE) archimateJar else archimateJar.resolveSibling("$id-converter.jar")
    fun conversionArguments(job: Job, output: Path): List<String> = buildList {
        add("convert")
        if (this@InputFormat == ARCHIMATE) addAll(listOf("--input", job.artifact("source").toString(),
            "--base", "https://model.localhost/workspaces/local/", "--path-model", "archimate"))
        else addAll(listOf(job.artifact("source").toString(), "--base-iri", "https://model.localhost/workspaces/local/"))
        addAll(listOf("--output", output.toString(), "--model-id", job.get("modelId"),
            "--require-id", "--emit-direct-rel-triples", "--format", "TRIG"))
    }
    fun shapes(): List<String> = listOf("core/core-shapes.ttl") + when (this) {
        ARCHIMATE -> listOf("modelingLanguages/archimate/3.2/archimate3.2-element-shapes.ttl", "modelingLanguages/archimate/3.2/archimate3.2-relationship-shapes.ttl")
        BPMN -> listOf("modelingLanguages/bpmn/linkedarchi-bpmn-shacl.ttl", "modelingLanguages/bpmn/linkedarchi-bpmn-infra-shacl.ttl")
        PLANTUML -> listOf("modelingLanguages/uml/uml-shapes.ttl")
    }
    fun ontologies(): List<String> = listOf("core/core-onto.ttl") + when (this) {
        ARCHIMATE -> listOf("modelingLanguages/archimate/3.2/archimate3.2-onto.ttl")
        BPMN -> listOf("modelingLanguages/bpmn/linkedarchi-bpmn-onto.ttl", "modelingLanguages/bpmn/linkedarchi-bpmn-infra-onto.ttl",
            "modelingLanguages/bpmn/linkedarchi-bpmndi-onto.ttl", "modelingLanguages/bpmn/linkedarchi-di-onto.ttl", "modelingLanguages/bpmn/linkedarchi-dc-onto.ttl")
        PLANTUML -> listOf("modelingLanguages/uml/uml-onto.ttl")
    }
    companion object {
        @JvmStatic @Throws(Uploads.InvalidUpload::class)
        fun fromRequest(value: String?, declaredFormat: String?): InputFormat {
            val type = value?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: ""
            val format = try { persisted(declaredFormat) } catch (invalid: RuntimeException) {
                throw Uploads.InvalidUpload(415, "Choose ArchiMate Exchange XML, BPMN or PlantUML.")
            }
            if (!(type == format.mediaType || (type == "text/xml" && format != PLANTUML)))
                throw Uploads.InvalidUpload(415, "Send raw ${format.label} with Content-Type: ${format.mediaType}.")
            return format
        }
        @JvmStatic fun persisted(id: String?): InputFormat = if (id.isNullOrBlank()) ARCHIMATE else entries.first { it.id == id }
        @JvmStatic fun catalog(): Map<String, Any> = mapOf("maxBytes" to Uploads.MAX_BYTES, "formats" to entries.map { f ->
            mapOf("id" to f.id, "label" to f.label, "mediaType" to f.mediaType, "extensions" to when (f) {
                PLANTUML -> listOf(".puml", ".plantuml", ".pu")
                BPMN -> listOf(".bpmn", ".xml")
                else -> listOf(f.extension)
            })
        })
    }
}
