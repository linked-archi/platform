package org.linkedarchi.platform.hosted

import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.web.SecurityFilterChain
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

    @Bean
    fun hostedSecurityFilterChain(http: HttpSecurity, members: WorkspaceMembers): SecurityFilterChain = http
        .authorizeHttpRequests { it
            .requestMatchers("/health", "/oauth2/authorization/platform", "/login/oauth2/code/platform", "/login").permitAll()
            .requestMatchers(HttpMethod.GET, "/workspace/build/**", "/workspace/metamodel/**").permitAll()
            .requestMatchers(HttpMethod.HEAD, "/workspace/build/**", "/workspace/metamodel/**").permitAll()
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
