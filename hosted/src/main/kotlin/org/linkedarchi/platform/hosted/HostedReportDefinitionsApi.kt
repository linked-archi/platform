package org.linkedarchi.platform.hosted

import jakarta.servlet.http.HttpServletRequest
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** The report definitions a workspace's members share for one model: listed, added and removed. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/models/{modelId}/report-definitions")
internal class HostedReportDefinitionsApi(private val definitions: ReportDefinitions) {
    @GetMapping
    fun list(@PathVariable tenantId: String, @PathVariable modelId: String, @AuthenticationPrincipal user: OidcUser) =
        user.hostedPrincipal().let { respond(200, definitions.list(tenantId, modelId, it), it) }

    @PostMapping(consumes = ["application/json"])
    fun add(@PathVariable tenantId: String, @PathVariable modelId: String, @AuthenticationPrincipal user: OidcUser,
            @RequestHeader("If-Match", required = false) match: String?, request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        val principal = user.hostedPrincipal()
        val revision = revision(match)
        val body = readBody(request)
        val name = body.path("name").text()?.takeIf {
            it.isNotEmpty() && it == it.trim() && it.length <= 120 && it.none(Char::isISOControl) && wellFormed(it)
        } ?: invalid("Give the definition a name of 1 to 120 characters.")
        val assets = body.path("assets").text()?.takeIf(sha256::matches)
            ?: invalid("Supply the SHA-256 digest of the metamodel asset set the definition was made with.")
        val definition = body.path("definition")
        if (!definition.isObject || definition.path("kind").text()?.let(kind::matches) != true || !plain(definition, 0))
            invalid("A definition is a JSON object of text, whole numbers and truth values, with the kind of report it describes.")
        val text = json.writeValueAsString(definition)
        if (text.toByteArray(UTF_8).size > MAX_DEFINITION_BYTES) invalid("The definition is larger than 16 KiB.")
        val (list, id) = definitions.add(tenantId, modelId, principal, revision, name, assets, text)
        return respond(201, list, principal, id)
    }

    @DeleteMapping("/{definitionId}")
    fun remove(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable definitionId: String,
               @AuthenticationPrincipal user: OidcUser, @RequestHeader("If-Match", required = false) match: String?) =
        user.hostedPrincipal().let {
            val revision = revision(match)
            if (!uuid.matches(definitionId)) throw ReportDefinitionFailure(404, "not_found", "The requested resource was not found.")
            respond(200, definitions.remove(tenantId, modelId, it, revision, definitionId), it)
        }

    @ExceptionHandler(ReportDefinitionFailure::class)
    fun failure(failure: ReportDefinitionFailure): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("code" to failure.code, "message" to (failure.message ?: failure.code)))

    private fun respond(status: Int, list: ReportDefinitionList, viewer: HostedPrincipal, created: String? = null): ResponseEntity<Map<String, Any?>> {
        val body = linkedMapOf<String, Any?>(
            "revision" to list.revision,
            "definitions" to list.definitions.map {
                linkedMapOf("id" to it.id, "name" to it.name, "assets" to it.assets, "definition" to json.readTree(it.definition),
                    "authorId" to it.author.editingActorId(), "own" to (it.author == viewer), "createdAt" to it.createdAt.toString())
            },
        )
        if (created != null) body["created"] = created
        return ResponseEntity.status(status).eTag("\"${list.revision}\"").body(body)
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

        fun invalid(message: String): Nothing = throw ReportDefinitionFailure(400, "invalid_request", message)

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
            if (body == null || !body.isObject || body.propertyNames().toSet() != setOf("name", "assets", "definition"))
                invalid("Supply the definition's name, assets and definition.")
            return body
        }

        /** A node's text, or null for anything that is not a JSON string. */
        fun JsonNode.text(): String? = if (isString) stringValue() else null

        /** Text the database keeps as it is: no NUL and no half of a surrogate pair. */
        fun wellFormed(text: String): Boolean {
            var index = 0
            while (index < text.length) {
                val c = text[index]
                if (c == '\u0000' || c.isLowSurrogate()) return false
                if (c.isHighSurrogate() && (++index >= text.length || !text[index].isLowSurrogate())) return false
                index++
            }
            return true
        }

        /** A record the platform can keep without reading into it: bounded nesting, no fractions, well-formed text. */
        fun plain(node: JsonNode, depth: Int): Boolean = when {
            node.isString -> wellFormed(node.stringValue())
            node.isBoolean || node.isNull -> true
            node.isIntegralNumber -> node.canConvertToLong()
            node.isObject -> depth < MAX_DEPTH && node.properties().all { wellFormed(it.key) && plain(it.value, depth + 1) }
            node.isArray -> depth < MAX_DEPTH && node.values().all { plain(it, depth + 1) }
            else -> false
        }
    }
}
