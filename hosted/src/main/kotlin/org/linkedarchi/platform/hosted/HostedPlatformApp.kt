package org.linkedarchi.platform.hosted

import jakarta.servlet.DispatcherType
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.security.authentication.ProviderManager
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.http.SessionCreationPolicy
import org.springframework.security.oauth2.server.resource.authentication.OpaqueTokenAuthenticationProvider
import org.springframework.security.oauth2.server.resource.web.authentication.BearerTokenAuthenticationFilter
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.AuthorizationFilter
import org.springframework.security.web.authentication.HttpStatusEntryPoint
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler

@SpringBootApplication(proxyBeanMethods = false)
@EnableScheduling
class HostedPlatformApp

fun main(args: Array<String>) {
    runApplication<HostedPlatformApp>(*args)
}

@Configuration(proxyBeanMethods = false)
internal class HostedSecurity(@param:Value("\${linked-archi.web.after-sign-in:/api/v1/session}") private val afterSignIn: String) {
    init {
        require(afterSignIn.matches(Regex("/(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*/)*(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*)?"))) {
            "The sign-in landing page must be a fixed path on the hosted origin."
        }
    }

    /**
     * A program's requests, with a service principal's key (TEN-04, PD-23): a request under `/api/` that carries an
     * `Authorization: Bearer` header is authenticated by that header alone, with no session, no sign-in and no CSRF
     * token. A browser cannot send the header to another origin without a CORS preflight, which the platform does not
     * answer. A failing key is refused, even beside a valid session cookie. The resource server's filter and
     * provider check the key; their DSL is not used, as it would also publish OAuth protected-resource metadata,
     * which belongs with the identity provider's tokens (MCP-06).
     */
    @Bean
    @Order(1)
    fun serviceKeyFilterChain(http: HttpSecurity, keys: ServiceKeys): SecurityFilterChain {
        val failures = ServiceKeyFailures()
        val authentication = BearerTokenAuthenticationFilter(ProviderManager(OpaqueTokenAuthenticationProvider(ServiceKeyIntrospector(keys))))
        authentication.setAuthenticationEntryPoint(failures)
        return http
            .securityMatcher(serviceKeyRequests)
            .authorizeHttpRequests { it
                // The error page of a refused request renders under the same authentication.
                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                .requestMatchers("/api/v1/tenants/**").authenticated()
                .anyRequest().denyAll()
            }
            .addFilter(authentication)
            .addFilterAfter(ServiceKeyScope(), AuthorizationFilter::class.java)
            .sessionManagement { it.sessionCreationPolicy(SessionCreationPolicy.STATELESS) }
            .csrf { it.disable() }
            .requestCache { it.disable() }
            .logout { it.disable() }
            .exceptionHandling { it.authenticationEntryPoint(failures).accessDeniedHandler(failures) }
            .build()
    }

    @Bean
    @Order(2)
    fun hostedSecurityFilterChain(http: HttpSecurity, members: WorkspaceMembers): SecurityFilterChain = http
        .authorizeHttpRequests { it
            .requestMatchers("/health", "/oauth2/authorization/platform", "/login/oauth2/code/platform", "/login").permitAll()
            // The Workspace's checksummed build and metamodel files, and the description of where they are, for a page
            // of an integrator's own. The page itself, its script and styles and the integrator's folder need the session.
            .requestMatchers(HttpMethod.GET, "/workspace/build/**", "/workspace/metamodel/**", "/workspace/delivery.json").permitAll()
            .requestMatchers(HttpMethod.HEAD, "/workspace/build/**", "/workspace/metamodel/**", "/workspace/delivery.json").permitAll()
            // A document of a published metamodel set is read at its IRI by anyone, as a tool loads a metamodel (PD-16),
            // and at the version IRI it declares under its own address.
            .requestMatchers(HttpMethod.GET, "/meta/*/*/*/*/*", "/meta/*/*/*/*/*/*").permitAll()
            .requestMatchers(HttpMethod.HEAD, "/meta/*/*/*/*/*", "/meta/*/*/*/*/*/*").permitAll()
            // An invitation link opens signed out and leads to sign-in; accepting it needs the signed-in account.
            .requestMatchers("/invitations/current").authenticated()
            .requestMatchers(HttpMethod.GET, "/invitations/*").permitAll()
            .anyRequest().authenticated()
        }
        .headers { headers ->
            headers.frameOptions { it.disable() }
            headers.addHeaderWriter { _, response ->
                // The pinned desktop-style editor document sets SAMEORIGIN so Workspace can mount it.
                if (!response.containsHeader("X-Frame-Options")) response.setHeader("X-Frame-Options", "DENY")
            }
        }
        .exceptionHandling { it.authenticationEntryPoint(HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)) }
        .oauth2Login { it.successHandler(HostedSignInHandler(afterSignIn, members)) }
        .logout { it.logoutSuccessHandler(HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT)) }
        .build()
}
