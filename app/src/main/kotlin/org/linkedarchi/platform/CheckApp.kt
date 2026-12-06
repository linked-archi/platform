package org.linkedarchi.platform

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlin.system.exitProcess

/** Container health probe compiled into the application JAR. */
object CheckApp {
    @JvmStatic fun main(arguments: Array<String>) {
        HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build().use { client ->
            val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:8080/health"))
                .timeout(Duration.ofSeconds(3)).build()
            if (client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() != 200) exitProcess(1)
        }
    }
}
