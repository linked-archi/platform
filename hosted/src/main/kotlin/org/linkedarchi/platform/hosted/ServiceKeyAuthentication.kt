package org.linkedarchi.platform.hosted

import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.linkedarchi.platform.Json
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Configuration
import org.springframework.core.MethodParameter
import org.springframework.dao.DataAccessException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.security.access.AccessDeniedException
import org.springframework.security.core.AuthenticationException
import org.springframework.security.core.GrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.security.oauth2.core.OAuth2AuthenticatedPrincipal
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.security.oauth2.server.resource.introspection.BadOpaqueTokenException
import org.springframework.security.oauth2.server.resource.introspection.OpaqueTokenIntrospector
import org.springframework.security.web.AuthenticationEntryPoint
import org.springframework.security.web.access.AccessDeniedHandler
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher
import org.springframework.security.web.util.matcher.RequestMatcher
import org.springframework.stereotype.Service
import org.springframework.web.bind.support.WebDataBinderFactory
import org.springframework.web.context.request.NativeWebRequest
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.method.support.HandlerMethodArgumentResolver
import org.springframework.web.method.support.ModelAndViewContainer
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer
import org.springframework.web.server.ResponseStatusException

/** A key that is in force, as a request presents it: its service principal's tenant and workspace, and its own id. */
internal data class ServiceKey(val tenantId: String, val workspaceId: String, val principalId: String, val keyId: String)

/** The authenticated principal of a request made with a key. */
internal class ServiceKeyPrincipal(val key: ServiceKey) : OAuth2AuthenticatedPrincipal {
    override fun getName(): String = key.principalId

    override fun getAttributes(): Map<String, Any> =
        mapOf("tenant" to key.tenantId, "workspace" to key.workspaceId, "servicePrincipal" to key.principalId, "key" to key.keyId)

    override fun getAuthorities(): Collection<GrantedAuthority> = emptyList()
}

/** A key is `lask_` and 43 characters: 32 random bytes in base64url (PD-23). */
internal val serviceKeyPattern = Regex("lask_[A-Za-z0-9_-]{43}")

internal fun serviceKeyHash(key: String): String = sha256(key.toByteArray(Charsets.US_ASCII))

/**
 * Checks the key of each request (TEN-04): the platform keeps the SHA-256 of a key, never the key. A key is checked
 * on every request, so that a revocation, an expiry or a removal refuses the next one. The log names a refused key
 * by its id, never by the key; a key the platform does not know has no id to name.
 */
@Service
internal class ServiceKeys(private val jdbc: JdbcClient) {
    fun authenticate(key: String): ServiceKey? {
        if (!serviceKeyPattern.matches(key)) {
            log.info("A request was refused: its bearer token is not a key.")
            return null
        }
        val found = jdbc.sql("""
            SELECT k.tenant_id, s.workspace_id, CAST(k.principal_id AS text), CAST(k.id AS text),
                   k.revoked_at IS NULL AND s.removed_at IS NULL AND k.expires_at > CURRENT_TIMESTAMP
              FROM service_keys k JOIN service_principals s ON s.tenant_id = k.tenant_id AND s.id = k.principal_id
             WHERE k.token_sha256 = :hash
        """.trimIndent()).param("hash", serviceKeyHash(key))
            .query { row, _ -> ServiceKey(row.getString(1), row.getString(2), row.getString(3), row.getString(4)) to row.getBoolean(5) }
            .optional().orElse(null)
        if (found == null) {
            log.info("A request was refused: its key is unknown.")
            return null
        }
        val (serviceKey, inForce) = found
        if (!inForce) {
            log.info("A request was refused: key {} is revoked or expired, or its service principal is removed.", serviceKey.keyId)
            return null
        }
        recordUse(serviceKey)
        return serviceKey
    }

    /**
     * Records the minute of the key's last use, at most once a minute, in a transaction of its own. A key that a change
     * holds locked is left as it is, and a failure to record never fails the request.
     */
    private fun recordUse(key: ServiceKey) {
        try {
            jdbc.sql("""
                UPDATE service_keys SET last_used_at = date_trunc('minute', CURRENT_TIMESTAMP)
                 WHERE (tenant_id, id) IN (
                    SELECT tenant_id, id FROM service_keys
                     WHERE tenant_id = :tenantId AND id = CAST(:id AS uuid)
                       AND (last_used_at IS NULL OR last_used_at < date_trunc('minute', CURRENT_TIMESTAMP))
                       FOR UPDATE SKIP LOCKED)
            """.trimIndent()).param("tenantId", key.tenantId).param("id", key.keyId).update()
        } catch (failure: DataAccessException) {
            log.warn("The last use of key {} was not recorded ({}).", key.keyId, failure.javaClass.simpleName)
        }
    }

    private companion object {
        val log = LoggerFactory.getLogger(ServiceKeys::class.java)
    }
}

/** The resource server's check of a bearer token, as the platform makes it for its own keys. */
internal class ServiceKeyIntrospector(private val keys: ServiceKeys) : OpaqueTokenIntrospector {
    override fun introspect(token: String): OAuth2AuthenticatedPrincipal =
        ServiceKeyPrincipal(keys.authenticate(token) ?: throw BadOpaqueTokenException("The key is unknown, revoked or expired."))
}

/** A request the key chain takes: under `/api/`, with an `Authorization: Bearer` header, whatever else it carries. */
internal val serviceKeyRequests: RequestMatcher = PathPatternRequestMatcher.withDefaults().matcher("/api/**").let { api ->
    RequestMatcher { request ->
        api.matches(request) && request.getHeader("Authorization")?.let { it.length >= 6 && it.regionMatches(0, "Bearer", 0, 6, ignoreCase = true) } == true
    }
}

/**
 * The tenant and workspace a key belongs to are the only ones its requests may name (TEN-07). A request that names
 * another is answered as one that names an unknown identifier. The membership checks give the same answer; this is
 * the second line, before any route runs.
 */
internal class ServiceKeyScope : OncePerRequestFilter() {
    private val tenantPaths = PathPatternRequestMatcher.withDefaults().matcher("/api/v1/tenants/{tenantId}/**")
    private val workspacePaths = PathPatternRequestMatcher.withDefaults().matcher("/api/v1/tenants/{tenantId}/workspaces/{workspaceId}/**")

    override fun doFilterInternal(request: HttpServletRequest, response: HttpServletResponse, chain: FilterChain) {
        val key = requestServiceKey()
        if (key != null) {
            val tenant = tenantPaths.matcher(request).variables["tenantId"]
            val workspace = workspacePaths.matcher(request).variables["workspaceId"]
            if ((tenant != null && tenant != key.tenantId) || (workspace != null && workspace != key.workspaceId)) {
                answer(response, 404, null, "not_found", "The requested resource was not found.")
                return
            }
        }
        chain.doFilter(request, response)
    }
}

/**
 * The answers to a request whose key fails, or that the key chain does not take on its path: RFC 6750's statuses and
 * `WWW-Authenticate` errors, with the body every other refusal of the API has. A key is read from the Authorization
 * header only, never from the address or a form, which logs and pages keep.
 */
internal class ServiceKeyFailures : AuthenticationEntryPoint, AccessDeniedHandler {
    override fun commence(request: HttpServletRequest, response: HttpServletResponse, failure: AuthenticationException) =
        answer(response, 401, "invalid_token", "invalid_token", "The key is unknown, revoked or expired.")

    override fun handle(request: HttpServletRequest, response: HttpServletResponse, denied: AccessDeniedException) =
        answer(response, 403, "insufficient_scope", "forbidden", "A key is accepted on the tenant routes of the API only.")
}

private fun answer(response: HttpServletResponse, status: Int, bearerError: String?, code: String, message: String) {
    response.status = status
    if (bearerError != null) response.setHeader("WWW-Authenticate", "Bearer error=\"$bearerError\"")
    response.contentType = "application/json"
    response.outputStream.write(Json.encode(linkedMapOf("code" to code, "message" to message)).toByteArray(Charsets.UTF_8))
}

/** The key of the current request, if it was made with one. */
internal fun requestServiceKey(): ServiceKey? =
    (SecurityContextHolder.getContext().authentication?.principal as? ServiceKeyPrincipal)?.key

/** An audit event's details, with the key a request was made with: during a rotation, it says which key acted. */
internal fun auditDetails(details: Map<String, Any?>): Map<String, Any?> =
    requestServiceKey()?.let { details + ("key" to it.keyId) } ?: details

/**
 * The principal of a tenant route: a person signed in with the identity provider, or a service principal by its key
 * (PD-23). Both pass the same checks of membership and grants.
 */
internal class HostedPrincipalResolver : HandlerMethodArgumentResolver {
    override fun supportsParameter(parameter: MethodParameter) = parameter.parameterType == HostedPrincipal::class.java

    override fun resolveArgument(parameter: MethodParameter, container: ModelAndViewContainer?, request: NativeWebRequest,
                                 binders: WebDataBinderFactory?): HostedPrincipal =
        when (val principal = SecurityContextHolder.getContext().authentication?.principal) {
            is OidcUser -> principal.hostedPrincipal()
            is ServiceKeyPrincipal -> HostedPrincipal(SERVICE_PRINCIPAL_ISSUER, principal.key.principalId)
            else -> throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        }
}

@Configuration(proxyBeanMethods = false)
internal class HostedWebConfiguration : WebMvcConfigurer {
    override fun addArgumentResolvers(resolvers: MutableList<HandlerMethodArgumentResolver>) {
        resolvers.add(HostedPrincipalResolver())
    }
}
