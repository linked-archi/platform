package org.linkedarchi.platform.hosted

import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpStatus
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.authentication.HttpStatusEntryPoint
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler

@SpringBootApplication(proxyBeanMethods = false)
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
    fun hostedSecurityFilterChain(http: HttpSecurity): SecurityFilterChain = http
        .authorizeHttpRequests { it
            .requestMatchers("/health", "/oauth2/authorization/platform", "/login/oauth2/code/platform", "/login").permitAll()
            .anyRequest().authenticated()
        }
        .exceptionHandling { it.authenticationEntryPoint(HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)) }
        .oauth2Login { it.defaultSuccessUrl(afterSignIn, true) }
        .logout { it.logoutSuccessHandler(HttpStatusReturningLogoutSuccessHandler(HttpStatus.NO_CONTENT)) }
        .build()
}
