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
import org.springframework.web.bind.annotation.PatchMapping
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
 * The searches of a model (PD-32): the shared ones and the account's own are listed, added, changed in place and
 * removed, and an account marks the ones that it wants first.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/models/{modelId}/searches")
internal class HostedSearchesApi(private val searches: Searches) {
    @GetMapping
    fun list(@PathVariable tenantId: String, @PathVariable modelId: String, principal: HostedPrincipal): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.ok().cacheControl(CacheControl.noStore())
            .body(mapOf("searches" to searches.list(tenantId, modelId, principal).map(::described)))

    @PostMapping(consumes = ["application/json"])
    fun add(@PathVariable tenantId: String, @PathVariable modelId: String, principal: HostedPrincipal,
            request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        val fields = readFields(request)
        val name = fields.name ?: invalid("Supply the name and the definition of the search.")
        val definition = fields.definition ?: invalid("Supply the name and the definition of the search.")
        return respond(201, searches.add(tenantId, modelId, principal, name, fields.description?.text, definition, fields.shared ?: false))
    }

    @PatchMapping("/{searchId}", consumes = ["application/json"])
    fun update(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable searchId: String,
               principal: HostedPrincipal, @RequestHeader("If-Match", required = false) match: String?,
               request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        val revision = revision(match)
        val fields = readFields(request)
        val changed = searches.update(tenantId, modelId, principal, known(searchId), revision,
            SearchChange(fields.name, fields.description, fields.definition, fields.shared))
        // The account no longer sees a search of another account that it stopped sharing.
        return if (changed == null) ResponseEntity.noContent().build() else respond(200, changed)
    }

    @DeleteMapping("/{searchId}")
    fun remove(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable searchId: String,
               principal: HostedPrincipal, @RequestHeader("If-Match", required = false) match: String?): ResponseEntity<Void> {
        searches.remove(tenantId, modelId, principal, known(searchId), revision(match))
        return ResponseEntity.noContent().build()
    }

    @PutMapping("/{searchId}/favourite")
    fun markFavourite(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable searchId: String,
                      principal: HostedPrincipal) = mark(tenantId, modelId, principal, searchId, SearchMark.FAVOURITE, true)

    @DeleteMapping("/{searchId}/favourite")
    fun unmarkFavourite(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable searchId: String,
                        principal: HostedPrincipal) = mark(tenantId, modelId, principal, searchId, SearchMark.FAVOURITE, false)

    @PutMapping("/{searchId}/opens-first")
    fun markOpensFirst(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable searchId: String,
                       principal: HostedPrincipal) = mark(tenantId, modelId, principal, searchId, SearchMark.OPENS_FIRST, true)

    @DeleteMapping("/{searchId}/opens-first")
    fun unmarkOpensFirst(@PathVariable tenantId: String, @PathVariable modelId: String, @PathVariable searchId: String,
                         principal: HostedPrincipal) = mark(tenantId, modelId, principal, searchId, SearchMark.OPENS_FIRST, false)

    @ExceptionHandler(SearchFailure::class)
    fun failure(failure: SearchFailure): ResponseEntity<Map<String, Any?>> {
        val body = linkedMapOf<String, Any?>("code" to failure.code, "message" to (failure.message ?: failure.code))
        if (failure.current != null) body["search"] = described(failure.current)
        return ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON).cacheControl(CacheControl.noStore()).body(body)
    }

    private fun mark(tenantId: String, modelId: String, principal: HostedPrincipal, searchId: String, mark: SearchMark,
                     set: Boolean): ResponseEntity<Void> {
        searches.mark(tenantId, modelId, principal, known(searchId), mark, set)
        return ResponseEntity.noContent().build()
    }

    private fun respond(status: Int, search: Search): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(status).eTag("\"${search.revision}\"").cacheControl(CacheControl.noStore()).body(described(search))

    /** A description or an author's name that the search does not have is left out. */
    private fun described(search: Search): Map<String, Any?> =
        linkedMapOf<String, Any?>("id" to search.id, "revision" to search.revision, "name" to search.name).apply {
            if (search.description != null) put("description", search.description)
            put("definition", json.readTree(search.definition))
            put("shared", search.shared)
            put("own", search.own)
            put("authorId", search.author.editingActorId())
            if (search.authorName != null) put("authorName", search.authorName)
            put("favourite", search.favourite)
            put("opensFirst", search.opensFirst)
            put("createdAt", search.createdAt.toString())
            put("changedAt", search.changedAt.toString())
        }

    /** What a request gives of a search. A field that the request does not name is `null`. */
    private class Fields(val name: String?, val description: SearchDescription?, val definition: String?, val shared: Boolean?)

    private companion object {
        const val MAX_BODY_BYTES = 64 * 1024
        const val MAX_DEFINITION_BYTES = 16 * 1024
        const val MAX_NAME = 120
        const val MAX_DESCRIPTION = 500

        /** Conditions can be grouped, and a group can hold groups, so a search nests deeper than a report definition. */
        const val MAX_DEPTH = 8
        val json = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        val entityTag = Regex("\"([a-f0-9]{64})\"")
        val kind = Regex("[a-z][a-z0-9-]{0,39}")
        val uuid = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        val fieldNames = setOf("name", "description", "definition", "shared")

        fun invalid(message: String): Nothing = throw SearchFailure(400, "invalid_request", message)

        /** An identifier that cannot be a search's is answered as one that names no search. */
        fun known(searchId: String): String =
            searchId.takeIf(uuid::matches) ?: throw SearchFailure(404, "not_found", "The requested resource was not found.")

        fun revision(match: String?): String {
            if (match == null) throw SearchFailure(428, "revision_required", "Send the revision of the search in If-Match.")
            return entityTag.matchEntire(match)?.groupValues?.get(1) ?: invalid("If-Match is not a revision of a search.")
        }

        fun readFields(request: HttpServletRequest): Fields {
            if (request.contentLengthLong > MAX_BODY_BYTES) invalid("The request is too large.")
            val bytes = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
            if (bytes.size > MAX_BODY_BYTES) invalid("The request is too large.")
            val body = try { json.readTree(UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()) }
                catch (_: CharacterCodingException) { invalid("The request is not UTF-8 JSON.") }
                catch (_: JacksonException) { invalid("The request is not valid JSON.") }
            if (body == null || !body.isObject || body.isEmpty) invalid("Supply the fields of the search as a JSON object.")
            // A misspelt field would otherwise be left out without a word, and the search saved without it.
            (body.propertyNames().toSet() - fieldNames).firstOrNull()?.let { invalid("A search has no field with this name: ${it.take(60)}") }
            return Fields(
                name = body.get("name")?.let {
                    line(it, MAX_NAME) ?: invalid("Give the search a name of 1 to $MAX_NAME characters on one line.")
                },
                description = body.get("description")?.let {
                    if (it.isNull) SearchDescription(null)
                    else SearchDescription(line(it, MAX_DESCRIPTION)
                        ?: invalid("Describe the search in 1 to $MAX_DESCRIPTION characters on one line, or give null for no description."))
                },
                definition = body.get("definition")?.let(::definition),
                shared = body.get("shared")?.let { if (it.isBoolean) it.booleanValue() else invalid("Supply shared as true or false.") },
            )
        }

        /** Returns the node's text if it is one line of 1 to [limit] characters without space around it, and otherwise `null`. */
        fun line(node: JsonNode, limit: Int): String? = node.takeIf { it.isString }?.stringValue()?.takeIf {
            it.isNotEmpty() && it == it.trim() && it.none(Char::isISOControl) && wellFormed(it) && it.codePointCount(0, it.length) <= limit
        }

        /** Returns the definition as the text that the database is given, after the checks that need no knowledge of what it means. */
        fun definition(node: JsonNode): String {
            if (!node.isObject || node.path("kind").takeIf { it.isString }?.stringValue()?.let(kind::matches) != true || !plainRecord(node, MAX_DEPTH))
                invalid("A definition is a JSON object of text, whole numbers and truth values, with the kind of search that it describes.")
            val text = json.writeValueAsString(node)
            if (text.toByteArray(UTF_8).size > MAX_DEFINITION_BYTES) invalid("The definition is larger than 16 KiB.")
            return text
        }
    }
}
