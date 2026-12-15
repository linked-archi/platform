package org.linkedarchi.platform.hosted

import jakarta.servlet.http.HttpServletRequest
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets.UTF_8
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.InvalidMediaTypeException
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RestController
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * The metamodel sets of a workspace: listed for its members, published and checked against the installed kernel
 * by its administrators, and each document answered at its IRI to anyone (PD-16).
 */
@RestController
internal class HostedAssetBundlesApi(private val bundles: PublishedAssetBundles) {
    @GetMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}/asset-bundles")
    fun list(@PathVariable tenantId: String, @PathVariable workspaceId: String, @AuthenticationPrincipal user: OidcUser): Map<String, Any?> {
        val (membership, published) = bundles.list(tenantId, workspaceId, user.hostedPrincipal())
        val namespace = bundles.namespace(tenantId, workspaceId)
        return buildMap {
            put("publish", bundles.publishes(tenantId, workspaceId, membership.role))
            put("check", bundles.checks(membership.role))
            // Where a set of this workspace is: an author gives the base address of a set before generating it.
            if (namespace != null) put("namespace", namespace)
            put("bundles", published.map(::record))
        }
    }

    @PostMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}/asset-bundles", consumes = ["application/json"])
    fun publish(@PathVariable tenantId: String, @PathVariable workspaceId: String, @AuthenticationPrincipal user: OidcUser,
                request: HttpServletRequest): ResponseEntity<Map<String, Any?>> {
        val principal = user.hostedPrincipal()
        // Before the body is read: only an administrator of the workspace sends a set.
        bundles.requirePublisher(tenantId, workspaceId, principal)
        val (bundle, created) = bundles.publish(tenantId, workspaceId, principal, readSet(request))
        return ResponseEntity.status(if (created) 201 else 200).body(record(bundle))
    }

    /**
     * The index of a set of the workspace, byte for byte, for its members. The pin of the set covers these
     * bytes: a tool that opens a model on the set, before any version pins it, computes the pin again.
     */
    @GetMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}/asset-bundles/{bundleId}", produces = ["application/json"])
    fun index(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable bundleId: String,
              @AuthenticationPrincipal user: OidcUser): ResponseEntity<ByteArray> =
        ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
            .body(bundles.index(tenantId, workspaceId, user.hostedPrincipal(), bundleId))

    /**
     * Whether this installation's kernel loads a stored set of the workspace, for its administrators: the reason when
     * it does not. After the installation takes a newer kernel, a version on a set that no longer loads fails when it
     * is read; the check says so first, and changes nothing.
     */
    @PostMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}/asset-bundles/{bundleId}/check")
    fun check(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable bundleId: String,
              @AuthenticationPrincipal user: OidcUser): Map<String, Any?> {
        val checked = bundles.check(tenantId, workspaceId, user.hostedPrincipal(), bundleId)
        return linkedMapOf<String, Any?>("id" to checked.id, "loads" to checked.loads).apply {
            checked.reason?.let { put("reason", it) }
            put("bundledAssetsSha256", checked.bundledAssets)
        }
    }

    /** One document of that set, named by the SHA-256 its index gives it. */
    @GetMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}/asset-bundles/{bundleId}/documents/{sha256}")
    fun indexedDocument(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable bundleId: String,
                        @PathVariable sha256: String, @AuthenticationPrincipal user: OidcUser): ResponseEntity<ByteArray> =
        ResponseEntity.ok().contentType(TURTLE)
            .body(bundles.document(tenantId, workspaceId, user.hostedPrincipal(), bundleId, sha256))

    /**
     * A document of a published set, at its IRI without the fragment, as the latest revision of its address has it.
     * It is answered as Turtle to anyone, from a page of any origin, which is how a modelling tool loads a metamodel
     * a model declares.
     */
    @GetMapping("/meta/{tenantId}/{workspaceId}/{extension}/{version}/{document}")
    fun document(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable extension: String,
                 @PathVariable version: String, @PathVariable document: String,
                 @RequestHeader(HttpHeaders.ACCEPT, required = false) accept: String?): ResponseEntity<ByteArray> =
        answer(bundles.address("/meta/$tenantId/$workspaceId/$extension/$version/$document")?.let(bundles::served), accept)

    /** A document at the version IRI it declares under its own address: the bytes a revision published under it. */
    @GetMapping("/meta/{tenantId}/{workspaceId}/{extension}/{version}/{document}/{documentVersion}")
    fun documentVersion(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable extension: String,
                        @PathVariable version: String, @PathVariable document: String, @PathVariable documentVersion: String,
                        @RequestHeader(HttpHeaders.ACCEPT, required = false) accept: String?): ResponseEntity<ByteArray> =
        answer(bundles.address("/meta/$tenantId/$workspaceId/$extension/$version/$document/$documentVersion")
            ?.let(bundles::servedVersion), accept)

    private fun answer(found: ServedAssetDocument?, accept: String?): ResponseEntity<ByteArray> {
        if (found == null) return open(404).build()
        if (!acceptsTurtle(accept)) return open(406).build()
        // The tag names the bytes: a request that has them is answered 304.
        return open(200).contentType(TURTLE).eTag("\"${found.sha256}\"").body(found.content)
    }

    @ExceptionHandler(AssetBundleFailure::class)
    fun failure(failure: AssetBundleFailure): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("code" to failure.code, "message" to (failure.message ?: failure.code)))

    private fun record(bundle: PublishedAssetBundle): Map<String, Any?> = linkedMapOf(
        "id" to bundle.id, "sha256" to bundle.sha256, "namespace" to bundle.namespace, "revision" to bundle.revision,
        "documents" to bundle.documents.map { linkedMapOf("iri" to it.iri, "path" to it.path, "sha256" to it.sha256) },
        "metamodels" to json.readTree(bundle.metamodels), "publishedAt" to bundle.publishedAt.toString(),
    )

    private companion object {
        /** The documents are at most 8 MiB together; JSON may double text that is all line ends and quotation marks. */
        const val MAX_BODY_BYTES = 20 * 1024 * 1024
        val TURTLE: MediaType = MediaType.parseMediaType("text/turtle; charset=UTF-8")
        val json: JsonMapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build()

        fun invalid(message: String): Nothing = throw AssetBundleFailure(400, "invalid_request", message)

        /** Every answer of the open route can be read from a page of any origin, a refusal included. */
        fun open(status: Int): ResponseEntity.BodyBuilder = ResponseEntity.status(status)
            .header(HttpHeaders.ACCESS_CONTROL_ALLOW_ORIGIN, "*").header(HttpHeaders.VARY, HttpHeaders.ACCEPT)
            .cacheControl(CacheControl.noCache())

        fun acceptsTurtle(accept: String?): Boolean = accept.isNullOrBlank() || try {
            MediaType.parseMediaTypes(accept).any { it.isCompatibleWith(TURTLE) }
        } catch (_: InvalidMediaTypeException) { false }

        fun readSet(request: HttpServletRequest): List<SubmittedAssetDocument> {
            if (request.contentLengthLong > MAX_BODY_BYTES) invalid("The request is too large.")
            val bytes = request.inputStream.readNBytes(MAX_BODY_BYTES + 1)
            if (bytes.size > MAX_BODY_BYTES) invalid("The request is too large.")
            val body = try { json.readTree(UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()) }
                catch (_: CharacterCodingException) { invalid("The request is not UTF-8 JSON.") }
                catch (_: JacksonException) { invalid("The request is not valid JSON.") }
            if (body == null || !body.isObject || body.propertyNames().toSet() != setOf("public", "documents"))
                invalid("Supply the documents of the set and state that they are public.")
            // The documents of a published set are answered to anyone who has their address. A request says it knows.
            if (!body.path("public").let { it.isBoolean && it.booleanValue() })
                invalid("A published set is read by anyone who has its address. Confirm with \"public\": true.")
            val documents = body.path("documents")
            if (!documents.isArray) invalid("Supply the documents of the set as a list.")
            return documents.values().map { document ->
                if (!document.isObject || document.propertyNames().toSet() != setOf("iri", "name", "content"))
                    invalid("Give each document its iri, its file name and its content.")
                SubmittedAssetDocument(text(document, "iri"), text(document, "name"), text(document, "content").toByteArray(UTF_8))
            }
        }

        fun text(node: JsonNode, name: String): String =
            node.path(name).takeIf { it.isString }?.stringValue() ?: invalid("Give each document its iri, its file name and its content as text.")
    }
}
