package org.linkedarchi.platform.hosted

import jakarta.servlet.http.HttpServletRequest
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import java.util.UUID
import java.util.concurrent.Semaphore
import org.linkedarchi.platform.editing.AddedModel
import org.linkedarchi.platform.editing.AdoptedAssetBundle
import org.linkedarchi.platform.editing.CheckedModel
import org.linkedarchi.platform.editing.EditingFailure
import org.linkedarchi.platform.editing.PublishedModelStore
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadConstraints
import tools.jackson.core.StreamReadFeature
import tools.jackson.core.json.JsonFactory
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/** Who can open a model once it is added: every member of the workspace, or the administrator who adds it. */
internal enum class NewModelAccess(val label: String) { MEMBERS("members"), SELF("self") }

internal class NewModel(val id: String, val trig: String, val assetBundle: AdoptedAssetBundle?, val access: NewModelAccess)

/** The model breaks a rule of its metamodel. [findings] says where, with the warnings of the same check. */
internal class ModelBreaksRules(val findings: List<Map<String, String>>) :
    RuntimeException("The model breaks a rule of its metamodel. Correct the model and add it again.")

/** Adds models to a workspace, for its administrators (PD-29). */
@RestController
internal class HostedModelAdditionsApi(private val additions: ModelAdditions) {
    @PostMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}/models", consumes = ["application/json"])
    fun add(@PathVariable tenantId: String, @PathVariable workspaceId: String, principal: HostedPrincipal,
            request: HttpServletRequest): ResponseEntity<Map<String, Any>> {
        val (model, created) = additions.add(tenantId, workspaceId, principal) { readModel(request) }
        return ResponseEntity.status(if (created) 201 else 200).body(model)
    }

    @ExceptionHandler(EditingFailure::class)
    fun refused(failure: EditingFailure): ResponseEntity<Map<String, Any>> = answer(failure.status, failure.code, failure.message)

    @ExceptionHandler(ModelBreaksRules::class)
    fun breaksRules(failure: ModelBreaksRules): ResponseEntity<Map<String, Any>> =
        answer(422, "validation_failed", failure.message, mapOf("findings" to failure.findings))

    @ExceptionHandler(Exception::class)
    fun unavailable(failure: Exception): ResponseEntity<Map<String, Any>> {
        logger.warn("Adding a model failed ({}, cause {})", failure.javaClass.simpleName, failure.cause?.javaClass?.simpleName)
        return answer(503, "unavailable", "The model could not be added. Send the same request again: it completes an addition that was interrupted.")
    }

    private fun answer(status: Int, code: String, message: String?, more: Map<String, Any> = emptyMap()) =
        ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf<String, Any>("code" to code, "message" to (message ?: code)) + more)

    private companion object {
        val logger = LoggerFactory.getLogger(HostedModelAdditionsApi::class.java)

        /** Maximum size of a model as TriG, in bytes. It holds more than the 500,000 statements that a model can have. */
        const val MAX_MODEL_BYTES = 32 * 1024 * 1024

        /** Maximum size of a request, in bytes. JSON writes each quotation mark and line end of the TriG with two characters. */
        const val MAX_BODY_BYTES = 48 * 1024 * 1024

        val id = Regex("[A-Za-z0-9][A-Za-z0-9_-]{0,127}")
        val digest = Regex("[a-f0-9]{64}")
        val json: JsonMapper = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxStringLength(MAX_BODY_BYTES).build()).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()

        fun invalid(message: String): Nothing = throw EditingFailure(400, "invalid_request", message)
        fun tooLarge(): Nothing =
            throw EditingFailure(422, "model_too_large", "The model is too large: it can have up to 32 MiB as TriG.")

        fun readModel(request: HttpServletRequest): NewModel {
            if (request.contentLengthLong > MAX_BODY_BYTES) tooLarge()
            val bytes = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
            if (bytes.size > MAX_BODY_BYTES) tooLarge()
            val body = try { json.readTree(UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()) }
                catch (_: CharacterCodingException) { invalid("The request is not UTF-8 JSON.") }
                catch (_: JacksonException) { invalid("The request is not valid JSON.") }
            if (body == null || !body.isObject || !body.propertyNames().containsAll(REQUIRED) || !(REQUIRED + "assetBundle").containsAll(body.propertyNames()))
                invalid("Supply id, rdf and access, and assetBundle for a model on a published metamodel set.")
            val model = text(body, "id").takeIf(id::matches)
                ?: invalid("An identifier has 1 to 128 letters, digits, hyphens and underscores, and starts with a letter or a digit.")
            val access = text(body, "access").let { label -> NewModelAccess.entries.firstOrNull { it.label == label } }
                ?: invalid("Set access to members or self.")
            val trig = text(body, "rdf")
            if (trig.length > MAX_MODEL_BYTES || trig.toByteArray(UTF_8).size > MAX_MODEL_BYTES) tooLarge()
            return NewModel(model, trig, if (body.has("assetBundle")) set(body.path("assetBundle")) else null, access)
        }

        /** A published set, by the identifier and the pin that the list of the workspace's sets gives it. */
        fun set(node: JsonNode): AdoptedAssetBundle {
            if (!node.isObject || node.propertyNames().toSet() != setOf("id", "sha256") || !publishedBundleId.matches(text(node, "id")) ||
                !digest.matches(text(node, "sha256"))) invalid("Name a metamodel set by its id and its sha256.")
            return AdoptedAssetBundle(text(node, "id"), text(node, "sha256"))
        }

        fun text(node: JsonNode, name: String): String =
            node.path(name).takeIf { it.isString }?.stringValue() ?: invalid("Supply $name as text.")

        val REQUIRED = setOf("id", "rdf", "access")
    }
}

/**
 * Adds a model to a workspace: checks it, stores it as the first version of a new model, and gives access to it (PD-29).
 *
 * The database decides who gets an identifier. Its transaction holds the model's row and its grants, and the model is
 * stored last, just before the transaction ends. So nobody can open a model that is not stored. If the transaction fails
 * after the model is stored, the store has a model that no row names. Sending the same request again completes it.
 */
@Service
internal class ModelAdditions(private val jdbc: JdbcClient, private val backends: HostedModelBackends,
                              private val assetBundles: PublishedAssetBundles, private val members: WorkspaceMembers,
                              private val audit: HostedEditingAudit, transactions: PlatformTransactionManager) {
    private val transaction = TransactionTemplate(transactions)

    /** One model at a time, because the platform holds the whole model in memory while it is added. */
    private val additions = Semaphore(1)

    /** Whether a member with [role] adds models on this installation, which needs the model codec and a store. */
    fun offers(role: String, principal: HostedPrincipal): Boolean =
        managesMembers(role) && !principal.isService && backends.codec != null && backends.newModels != null

    /**
     * Adds the model that [read] takes from the request. Returns it as the list of the workspace's models describes it,
     * and `true`. Returns `false` with it when the workspace has the same model under this identifier already, for
     * example because the answer to the first request was lost. In that case nothing is changed.
     */
    fun add(tenantId: String, workspaceId: String, principal: HostedPrincipal, read: () -> NewModel): Pair<Map<String, Any>, Boolean> {
        // Before the body is read: only an administrator of the workspace sends a model.
        jdbc.requireModelAdministrator(tenantId, workspaceId, principal, lock = false)
        val codec = backends.codec
        val backend = backends.newModels
        val store = backend?.let(backends::store)
        if (codec == null || store == null)
            throw EditingFailure(503, "unavailable", "This installation has no model codec or no model store, so models cannot be added.")
        if (!additions.tryAcquire()) throw EditingFailure(503, "unavailable", "Another model is being added. Try again in a minute.")
        try {
            val model = read()
            val set = model.assetBundle
            if (set != null && assetBundles.pin(tenantId, workspaceId, set.id) != set.sha256)
                throw EditingFailure(422, "invalid_asset_bundle", "This workspace has not published that metamodel set.")
            // Outside of any transaction, because the check of a large model takes most of a minute.
            val checked = codec.check(model.trig, set?.id, set?.sha256)
            if (checked.blocked) throw ModelBreaksRules(checked.findings)
            return store(tenantId, workspaceId, principal, model, checked, backend, store)
        } finally {
            additions.release()
        }
    }

    private fun store(tenantId: String, workspaceId: String, principal: HostedPrincipal, model: NewModel, checked: CheckedModel,
                      backend: String, store: PublishedModelStore): Pair<Map<String, Any>, Boolean> {
        val operation = UUID.randomUUID()
        fun record(outcome: String) = audit.append(operation, tenantId, workspaceId, model.id, principal, ADD_ACTION, outcome,
            ModelWriteTarget(details = buildMap {
                put("access", model.access.label)
                put("backend", backend)
                model.assetBundle?.let { put("assetBundle", it.id) }
            }))
        val added = buildMap<String, Any> {
            put("id", model.id)
            put("workspaceId", workspaceId)
            put("modelIri", checked.modelIri)
            checked.names?.let { put("names", it) }
        }
        record("started")
        try {
            transaction.executeWithoutResult {
                jdbc.requireModelAdministrator(tenantId, workspaceId, principal, lock = true)
                jdbc.sql("""
                    INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
                    VALUES (:tenantId, :modelId, :workspaceId, :modelIri, :backend, true, true)
                """.trimIndent()).param("tenantId", tenantId).param("modelId", model.id).param("workspaceId", workspaceId)
                    .param("modelIri", checked.modelIri).param("backend", backend).update()
                members.grantModel(tenantId, workspaceId, model.id, principal.takeIf { model.access == NewModelAccess.SELF })
                record("succeeded")
                // Last, because the store cannot take part in the transaction. The same model may be there from an addition
                // that was interrupted. This one completes it.
                if (store.add(tenantId, model.id, checked) == AddedModel.ANOTHER) taken()
            }
            return added to true
        } catch (_: DuplicateKeyException) {
            if (!holds(tenantId, workspaceId, model.id, checked)) {
                record("rejected")
                if (removed(tenantId, workspaceId, model.id)) throw EditingFailure(409, "model_exists",
                    "A model that was removed from this workspace has this identifier. Choose another identifier, or ask an operator to bring that model back.")
                taken()
            }
            record("repeated")
            return added to false
        } catch (failure: Exception) {
            record(if (failure is EditingFailure && failure.status in 400..499) "rejected" else "failed")
            throw failure
        }
    }

    /** Whether this workspace has the [checked] model under the identifier [modelId], unchanged since it was added. */
    private fun holds(tenantId: String, workspaceId: String, modelId: String, checked: CheckedModel): Boolean =
        jdbc.sql("""
            SELECT backend FROM hosted_model_bindings
             WHERE tenant_id = :tenantId AND model_id = :modelId AND workspace_id = :workspaceId AND removed_at IS NULL
        """.trimIndent()).param("tenantId", tenantId).param("modelId", modelId).param("workspaceId", workspaceId)
            .query(String::class.java).optional().orElse(null)
            ?.let(backends::store)?.holds(tenantId, modelId, checked) == true

    /** Whether the identifier belongs to a model that was removed from this workspace (PD-30). */
    private fun removed(tenantId: String, workspaceId: String, modelId: String): Boolean = jdbc.sql("""
        SELECT EXISTS (SELECT 1 FROM hosted_model_bindings
         WHERE tenant_id = :tenantId AND model_id = :modelId AND workspace_id = :workspaceId AND removed_at IS NOT NULL)
    """.trimIndent()).param("tenantId", tenantId).param("modelId", modelId).param("workspaceId", workspaceId)
        .query(Boolean::class.javaObjectType).single()

    private companion object {
        const val ADD_ACTION = "workspace.model.add"

        // The other model may be in a workspace that this administrator cannot see, so the message names neither.
        fun taken(): Nothing = throw EditingFailure(409, "model_exists", "Another model has this identifier already. Choose another identifier.")
    }
}

/**
 * Refuses an account that is no member of the workspace, or not its administrator. With [lock], a change to the
 * members waits until the transaction ends, so a member who joins meanwhile gets access as the others do.
 */
internal fun JdbcClient.requireModelAdministrator(tenantId: String, workspaceId: String, principal: HostedPrincipal, lock: Boolean) {
    val role = sql("""
        SELECT m.role FROM workspaces w
          JOIN workspace_memberships m ON m.tenant_id = w.tenant_id AND m.workspace_id = w.id
         WHERE w.tenant_id = :tenantId AND w.id = :workspaceId AND m.issuer = :issuer AND m.subject = :subject
    """.trimIndent() + if (lock) " FOR UPDATE OF w, m" else "")
        .param("tenantId", tenantId).param("workspaceId", workspaceId)
        .param("issuer", principal.issuer).param("subject", principal.subject)
        .query(String::class.java).optional().orElse(null) ?: missingModel()
    // A key never administers, whatever its role (PD-23).
    if (!managesMembers(role) || principal.isService)
        throw EditingFailure(403, "forbidden", "Managing models requires an administrator of the workspace.")
}
