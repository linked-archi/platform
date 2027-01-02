package org.linkedarchi.platform.hosted

import jakarta.servlet.http.HttpServletRequest
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * The report definitions of a model (PD-33): the shared ones and the account's own are listed, added and removed, and
 * an account shares one of its own or stops the sharing.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/models/{modelId}/report-definitions")
internal class HostedReportDefinitionsApi(private val definitions: ReportDefinitions) {
    @GetMapping
    fun list(@PathVariable tenantId: String, @PathVariable modelId: String, principal: HostedPrincipal) =
        respond(200, definitions.list(tenantId, modelId, principal), principal)

    @PostMapping(consumes = ["application/json"])
    fun add(@PathVariable tenantId: String, @PathVariable modelId: String, principal: HostedPrincipal,
            @RequestHeader("If-Match", required = false) match: String?, request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        val revision = revision(match)
        val body = readBody(request)
        val name = body.path("name").text()?.takeIf {
            it.isNotEmpty() && it == it.trim() && it.length <= 120 && it.none(Char::isISOControl) && wellFormed(it)
        } ?: invalid("Give the definition a name of 1 to 120 characters.")
        val assets = body.path("assets").text()?.takeIf(sha256::matches)
            ?: invalid("Supply the SHA-256 digest of the metamodel asset set the definition was made with.")
        val definition = body.path("definition")
        if (!definition.isObject || definition.path("kind").text()?.let(kind::matches) != true || !plainRecord(definition, MAX_DEPTH))
            invalid("A definition is a JSON object of text, whole numbers and truth values, with the kind of report it describes.")
        val text = json.writeValueAsString(definition)
        if (text.toByteArray(UTF_8).size > MAX_DEFINITION_BYTES) invalid("The definition is larger than 16 KiB.")
        // A page that does not know the field sends none, and it means to share.
        val shared = body.get("shared")?.let { if (it.isBoolean) it.booleanValue() else invalid("Supply shared as true or false.") } ?: true
        val (list, id) = definitions.add(tenantId, modelId, principal, revision, name, assets, text, shared)
        return respond(201, list, principal, id)
    }

    @DeleteMapping("/{definitionId}")
    fun remove(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable definitionId: String,
               principal: HostedPrincipal, @RequestHeader("If-Match", required = false) match: String?): ResponseEntity<Map<String, Any?>> {
        val revision = revision(match)
        return respond(200, definitions.remove(tenantId, modelId, principal, revision, known(definitionId)), principal)
    }

    @PutMapping("/{definitionId}/shared")
    fun share(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable definitionId: String,
              principal: HostedPrincipal, @RequestHeader("If-Match", required = false) match: String?): ResponseEntity<Map<String, Any?>> {
        val revision = revision(match)
        return respond(200, definitions.share(tenantId, modelId, principal, revision, known(definitionId)), principal)
    }

    @DeleteMapping("/{definitionId}/shared")
    fun unshare(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable definitionId: String,
                principal: HostedPrincipal, @RequestHeader("If-Match", required = false) match: String?): ResponseEntity<Map<String, Any?>> {
        val revision = revision(match)
        return respond(200, definitions.unshare(tenantId, modelId, principal, revision, known(definitionId)), principal)
    }

    @ExceptionHandler(ReportDefinitionFailure::class)
    fun failure(failure: ReportDefinitionFailure): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("code" to failure.code, "message" to (failure.message ?: failure.code)))

    private fun respond(status: Int, list: ReportDefinitionList, viewer: HostedPrincipal, created: String? = null): ResponseEntity<Map<String, Any?>> {
        fun described(definitions: List<ReportDefinition>) = definitions.map {
            linkedMapOf("id" to it.id, "name" to it.name, "assets" to it.assets, "definition" to json.readTree(it.definition),
                "authorId" to it.author.editingActorId(), "own" to (it.author == viewer), "createdAt" to it.createdAt.toString())
                .apply { if (it.authorName != null) put("authorName", it.authorName) }
        }
        // The shared definitions are listed by themselves, so a page that does not know of an account's own definitions
        // lists the shared ones only.
        val body = linkedMapOf<String, Any?>("revision" to list.revision, "definitions" to described(list.definitions),
            "own" to described(list.own))
        if (created != null) body["created"] = created
        // The answer holds what only the asking account reads, so no cache keeps it.
        return ResponseEntity.status(status).eTag("\"${list.revision}\"").cacheControl(CacheControl.noStore()).body(body)
    }

    private companion object {
        const val MAX_BODY_BYTES = 64 * 1024
        const val MAX_DEFINITION_BYTES = 16 * 1024
        const val MAX_DEPTH = 4
        val json = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        val entityTag = Regex("\"([a-f0-9]{64})\"")
        val sha256 = Regex("[a-f0-9]{64}")
        val kind = Regex("[a-z][a-z0-9-]{0,39}")
        val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val requiredFields = setOf("name", "assets", "definition")

        fun invalid(message: String): Nothing = throw ReportDefinitionFailure(400, "invalid_request", message)

        /** An identifier that cannot be a definition's is answered as one that names no definition. */
        fun known(definitionId: String): String = definitionId.takeIf(uuid::matches)
            ?: throw ReportDefinitionFailure(404, "not_found", "The requested resource was not found.")

        fun revision(match: String?): String {
            if (match == null) throw ReportDefinitionFailure(428, "revision_required", "Send the report definition list revision in If-Match.")
            return entityTag.matchEntire(match)?.groupValues?.get(1) ?: invalid("If-Match is not a report definition list revision.")
        }

        fun readBody(request: HttpServletRequest): JsonNode {
            if (request.contentLengthLong > MAX_BODY_BYTES) invalid("The request is too large.")
            val bytes = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
            if (bytes.size > MAX_BODY_BYTES) invalid("The request is too large.")
            val body = try { json.readTree(UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()) }
                catch (_: CharacterCodingException) { invalid("The request is not UTF-8 JSON.") }
                catch (_: JacksonException) { invalid("The request is not valid JSON.") }
            val fields = body?.takeIf { it.isObject }?.propertyNames()?.toSet()
            if (fields == null || !fields.containsAll(requiredFields) || (fields - requiredFields - "shared").isNotEmpty())
                invalid("Supply the definition's name, assets and definition, and shared as false for a definition of your own.")
            return body
        }

        /** A node's text, or null for anything that is not a JSON string. */
        fun JsonNode.text(): String? = if (isString) stringValue() else null
    }
}

/**
 * Whether [node] is a record that the platform can keep without reading into it: objects and arrays nested at most
 * [levels] deep, no fractions, and well-formed text.
 */
internal fun plainRecord(node: JsonNode, levels: Int, depth: Int = 0): Boolean = when {
    node.isString -> wellFormed(node.stringValue())
    node.isBoolean || node.isNull -> true
    node.isIntegralNumber -> node.canConvertToLong()
    node.isObject -> depth < levels && node.properties().all { wellFormed(it.key) && plainRecord(it.value, levels, depth + 1) }
    node.isArray -> depth < levels && node.values().all { plainRecord(it, levels, depth + 1) }
    else -> false
}

/** Text the database keeps as it is: no NUL and no half of a surrogate pair. */
internal fun wellFormed(text: String): Boolean {
    var index = 0
    while (index < text.length) {
        val c = text[index]
        if (c == '\u0000' || c.isLowSurrogate()) return false
        if (c.isHighSurrogate() && (++index >= text.length || !text[index].isLowSurrogate())) return false
        index++
    }
    return true
}
