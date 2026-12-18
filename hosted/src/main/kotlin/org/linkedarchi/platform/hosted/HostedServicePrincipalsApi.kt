package org.linkedarchi.platform.hosted

import org.springframework.http.CacheControl
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * A workspace's service principals and their keys (TEN-03, PD-23), for its administrators. A key is in the response
 * that issues it and nowhere else: the platform keeps its SHA-256.
 */
@RestController
@RequestMapping("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}/service-principals")
internal class HostedServicePrincipalsApi(private val servicePrincipals: ServicePrincipals) {
    @GetMapping
    fun list(@PathVariable tenantId: String, @PathVariable workspaceId: String, principal: HostedPrincipal) =
        respond(servicePrincipals.directory(tenantId, workspaceId, principal))

    @PostMapping
    fun create(@PathVariable tenantId: String, @PathVariable workspaceId: String, principal: HostedPrincipal,
               @RequestHeader("If-Match", required = false) match: String?,
               @RequestBody request: ServicePrincipalRequest): ResponseEntity<Map<String, Any?>> {
        val revision = revision(match)
        val (directory, key) = servicePrincipals.create(tenantId, workspaceId, principal, revision, settings(request),
            lifetime(request.keyLifetimeDays))
        return issued(directory, key)
    }

    @PutMapping("/{servicePrincipalId}")
    fun update(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable servicePrincipalId: String,
               principal: HostedPrincipal, @RequestHeader("If-Match", required = false) match: String?,
               @RequestBody request: ServicePrincipalRequest): ResponseEntity<Map<String, Any?>> {
        val revision = revision(match)
        if (request.keyLifetimeDays != null) invalid("A key's lifetime is chosen when the key is issued.")
        return respond(servicePrincipals.update(tenantId, workspaceId, principal, revision, servicePrincipalId, settings(request)))
    }

    @DeleteMapping("/{servicePrincipalId}")
    fun remove(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable servicePrincipalId: String,
               principal: HostedPrincipal, @RequestHeader("If-Match", required = false) match: String?): ResponseEntity<Map<String, Any?>> {
        val revision = revision(match)
        return respond(servicePrincipals.remove(tenantId, workspaceId, principal, revision, servicePrincipalId))
    }

    /** A second key, to rotate without a gap: the program moves to it, and the administrator revokes the first. */
    @PostMapping("/{servicePrincipalId}/keys")
    fun issueKey(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable servicePrincipalId: String,
                 principal: HostedPrincipal, @RequestHeader("If-Match", required = false) match: String?,
                 @RequestBody(required = false) request: ServiceKeyRequest?): ResponseEntity<Map<String, Any?>> {
        val revision = revision(match)
        val (directory, key) = servicePrincipals.issueKey(tenantId, workspaceId, principal, revision, servicePrincipalId,
            lifetime(request?.lifetimeDays))
        return issued(directory, key)
    }

    @DeleteMapping("/{servicePrincipalId}/keys/{keyId}")
    fun revokeKey(@PathVariable tenantId: String, @PathVariable workspaceId: String, @PathVariable servicePrincipalId: String,
                  @PathVariable keyId: String, principal: HostedPrincipal,
                  @RequestHeader("If-Match", required = false) match: String?): ResponseEntity<Map<String, Any?>> {
        val revision = revision(match)
        return respond(servicePrincipals.revokeKey(tenantId, workspaceId, principal, revision, servicePrincipalId, keyId))
    }

    @ExceptionHandler(MemberFailure::class)
    fun failure(failure: MemberFailure): ResponseEntity<Map<String, String>> =
        ResponseEntity.status(failure.status).contentType(MediaType.APPLICATION_JSON)
            .body(mapOf("code" to failure.code, "message" to (failure.message ?: failure.code)))

    private fun respond(directory: ServicePrincipalDirectory): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.ok().eTag("\"${directory.revision}\"").body(directory.json())

    /** The key is in this response only, which no cache keeps. */
    private fun issued(directory: ServicePrincipalDirectory, key: IssuedServiceKey): ResponseEntity<Map<String, Any?>> =
        ResponseEntity.status(201).eTag("\"${directory.revision}\"").cacheControl(CacheControl.noStore()).body(
            directory.json() + ("created" to linkedMapOf("servicePrincipalId" to key.servicePrincipalId, "keyId" to key.id,
                "key" to key.key, "expiresAt" to key.expiresAt.toString())))

    private companion object {
        val entityTag = Regex("\"([a-f0-9]{64})\"")

        fun invalid(message: String): Nothing = throw MemberFailure(400, "invalid_request", message)

        fun revision(match: String?): String {
            if (match == null) throw MemberFailure(428, "revision_required", "Send the service principal list revision in If-Match.")
            return entityTag.matchEntire(match)?.groupValues?.get(1) ?: invalid("If-Match is not a service principal list revision.")
        }

        fun settings(request: ServicePrincipalRequest): ServicePrincipalSettings {
            val name = request.name?.takeIf {
                it.isNotEmpty() && it == it.trim() && it.length <= 120 && it.none(Char::isISOControl) && wellFormed(it)
            } ?: invalid("Give the service principal a name of 1 to 120 characters.")
            // A program reads and proposes; people review, publish and administer (PD-23).
            val role = request.role?.takeIf { it in servicePrincipalRoles }
                ?: invalid("A service principal is a viewer, an analyst or an editor.")
            return ServicePrincipalSettings(name, role, memberGrants(request.grants))
        }

        fun lifetime(days: Int?): Int = (days ?: DEFAULT_SERVICE_KEY_LIFETIME).takeIf { it in serviceKeyLifetimes }
            ?: invalid("A key lasts 30, 90 or 365 days.")
    }
}

internal data class ServicePrincipalRequest(val name: String? = null, val role: String? = null,
                                            val grants: List<GrantRequest>? = null, val keyLifetimeDays: Int? = null)

internal data class ServiceKeyRequest(val lifetimeDays: Int? = null)
