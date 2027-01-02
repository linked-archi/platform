package org.linkedarchi.platform.hosted

import jakarta.servlet.http.HttpServletRequest
import org.linkedarchi.platform.hosted.Accounts.Companion.CHOSEN_NAME
import org.linkedarchi.platform.hosted.Accounts.Companion.FIRST_MODEL
import org.linkedarchi.platform.hosted.Accounts.Companion.FORMATS
import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** The signed-in account's own name and settings in a tenant (PD-31). No route answers another account's settings. */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/account")
internal class HostedAccountApi(private val accounts: Accounts) {
    @GetMapping
    fun find(@PathVariable tenantId: String, principal: HostedPrincipal) = respond(accounts.find(tenantId, principal))

    @PatchMapping(consumes = ["application/json"])
    fun update(@PathVariable tenantId: String, principal: HostedPrincipal,
               @RequestHeader("If-Match", required = false) match: String?, request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        if (match == null) throw AccountFailure(428, "revision_required", "Send the revision of your settings in If-Match.")
        val revision = entityTag.matchEntire(match)?.groupValues?.get(1) ?: invalid("If-Match is not a revision of your settings.")
        return respond(accounts.update(tenantId, principal, revision, change(request)))
    }

    @ExceptionHandler(AccountFailure::class)
    fun failure(failure: AccountFailure): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("code" to failure.code, "message" to (failure.message ?: failure.code)))

    /** A name or a setting that the account does not have is left out of the answer. */
    private fun respond(account: Account): ResponseEntity<Map<String, Any?>> {
        fun present(vararg fields: Pair<String, String?>) = fields.filter { it.second != null }.toMap()
        return ResponseEntity.ok().eTag("\"${account.revision}\"").cacheControl(CacheControl.noStore()).body(
            mapOf("revision" to account.revision) +
                present("name" to account.name, CHOSEN_NAME to account.chosenName, "providerName" to account.providerName) +
                ("settings" to present(FIRST_MODEL to account.settings.firstModel, FORMATS to account.settings.formats)))
    }

    private companion object {
        const val MAX_BODY_BYTES = 64 * 1024
        val json = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()
        val entityTag = Regex("\"([a-f0-9]{64})\"")
        val modelId = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        // A language, a script and a region. The browser's formats need no more, and every browser reads such a tag.
        val languageTag = Regex("[a-z]{2,3}(-[A-Z][a-z]{3})?(-([A-Z]{2}|[0-9]{3}))?")

        fun invalid(message: String): Nothing = throw AccountFailure(400, "invalid_request", message)

        fun change(request: HttpServletRequest): AccountChange {
            val body = readBody(request)
            val settings = body.path("settings")
            if (body.has("settings") && !settings.isObject) invalid("Supply the settings as an object.")
            // The platform knows each setting. It refuses another one, so that a misspelt or an old one is noticed.
            (body.propertyNames().toSet() - setOf(CHOSEN_NAME, "settings") + (settings.propertyNames().toSet() - setOf(FIRST_MODEL, FORMATS)))
                .firstOrNull()?.let { invalid("There is no setting with this name: ${it.take(60)}") }
            return AccountChange(
                names = changed(body, CHOSEN_NAME) {
                    personName(it) ?: invalid("Use a name of 1 to 80 characters on one line, without the character @.")
                },
                settings = changed(settings, FIRST_MODEL) {
                    it.takeIf(modelId::matches) ?: invalid("Supply the identifier of a model.")
                } + changed(settings, FORMATS) {
                    it.takeIf(languageTag::matches) ?: invalid("Supply the formats as a language tag, such as en-GB.")
                },
            )
        }

        /** Returns the field with its new value, `null` to take the value away, or an empty map if [node] does not name it. */
        fun changed(node: JsonNode, field: String, read: (String) -> String): Map<String, String?> {
            val value = node.get(field) ?: return emptyMap()
            return mapOf(field to when {
                value.isNull -> null
                value.isString -> read(value.stringValue())
                else -> invalid("Supply $field as a text, or as null to clear it.")
            })
        }

        fun readBody(request: HttpServletRequest): JsonNode {
            val bytes = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
            if (bytes.size > MAX_BODY_BYTES) invalid("The request is too large.")
            val body = try { json.readTree(bytes) } catch (_: JacksonException) { invalid("The request is not valid JSON.") }
            if (body == null || !body.isObject || body.isEmpty) invalid("Supply the name or the settings to change.")
            return body
        }
    }
}
