package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.core.type.filter.AnnotationTypeFilter
import org.springframework.stereotype.Controller
import org.springframework.web.bind.annotation.RequestMapping
import tools.jackson.databind.json.JsonMapper

/** The editing contract describes every route of the hosted API, and only routes the service answers (OPS-08). */
class HostedApiContractTest {
    @Test
    fun `the editing contract lists the routes the hosted service answers and no other`() {
        val answered = controllerRoutes().filterNot(::outsideApi).toSet() + filterRoutes
        val described = contractRoutes()
        val undescribed = answered - described
        val unanswered = described - answered
        assertTrue(undescribed.isEmpty() && unanswered.isEmpty(),
            "Answered, not in the contract: $undescribed. In the contract, not answered: $unanswered.")
    }

    private fun controllerRoutes(): List<String> {
        val scanner = ClassPathScanningCandidateComponentProvider(false)
        scanner.addIncludeFilter(AnnotationTypeFilter(Controller::class.java))
        return scanner.findCandidateComponents(HostedPlatformApp::class.java.packageName).flatMap { candidate ->
            val type = Class.forName(candidate.beanClassName)
            val prefixes = AnnotatedElementUtils.findMergedAnnotation(type, RequestMapping::class.java)?.path?.toList()
                .orEmpty().ifEmpty { listOf("") }
            type.declaredMethods.flatMap { method ->
                val mapping = AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping::class.java)
                    ?: return@flatMap emptyList()
                // A mapping without a method answers every method; the contract has none such.
                val verbs = mapping.method.map { it.name }.ifEmpty { listOf("ANY") }
                prefixes.flatMap { prefix ->
                    mapping.path.toList().ifEmpty { listOf("") }.flatMap { path ->
                        val joined = if (path.isEmpty() || path.startsWith("/")) prefix + path else "$prefix/$path"
                        verbs.map { "$it ${normalised(joined)}" }
                    }
                }
            }
        }
    }

    private fun contractRoutes(): Set<String> {
        val contract = generateSequence(Path.of("").toAbsolutePath(), Path::getParent)
            .map { it.resolve("contracts/openapi-editing.json") }.first(Files::isRegularFile)
        val root = JsonMapper.builder().build().readTree(Files.readString(contract))
        return root.required("paths").properties().flatMap { (path, item) ->
            item.properties().filter { it.key in verbs }.map { (verb, operation) ->
                val server = (operation.get("servers") ?: item.get("servers") ?: root.required("servers"))
                    .required(0).required("url").stringValue().removeSuffix("/")
                "${verb.uppercase()} ${normalised(server + path)}"
            }
        }.toSet()
    }

    private companion object {
        val verbs = setOf("get", "put", "post", "delete", "patch", "head", "options", "trace")

        /** Sign-out is answered by the security filters, not by a controller. */
        val filterRoutes = setOf("POST /logout")

        /**
         * Pages, not the API: the Workspace application and what it loads, the invitation pages, the signed-out page
         * and `/login`, which starts sign-in or is the page of a sign-in that did not succeed.
         */
        fun outsideApi(route: String): Boolean = route.substringAfter(' ').let { path ->
            path == "/workspace" || path.startsWith("/workspace/") || path.startsWith("/invitations/") ||
                path == SIGNED_OUT_PATH || path == LOGIN_PAGE_PATH
        }

        /** Variable names differ between the contract and the code, and Spring captures the rest of a path as {*name}. */
        fun normalised(path: String): String = path.replace(Regex("\\{[^}]*}"), "{}")
    }
}
