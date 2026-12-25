import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    base
    kotlin("jvm") version "2.4.21" apply false
    id("com.gradleup.shadow") version "9.6.1" apply false
}

subprojects {
    // The intermediate :qualification project is only a directory, not a JVM module.
    if (path != ":qualification") {
        apply(plugin = "org.jetbrains.kotlin.jvm")
        group = "org.linkedarchi.platform"
        version = "0.1.0-SNAPSHOT"
        extensions.configure<KotlinJvmProjectExtension> { jvmToolchain(25) }
        if (path != ":hosted") {
            dependencies {
                "implementation"(platform("org.eclipse.rdf4j:rdf4j-bom:${property("rdf4jVersion")}"))
                // RDF4J's BOM sets versions of Jackson, Guava and Apache HttpClient that have published security
                // advisories. The versions below have the fixes. The hosted service gets them too, because it
                // depends on :app and Gradle takes the highest version that anything asks for.
                "implementation"(platform("tools.jackson:jackson-bom:3.3.1"))
                constraints {
                    "implementation"("com.google.guava:guava:33.8.0-jre")
                    "implementation"("org.apache.httpcomponents.client5:httpclient5:5.6.5")
                }
                "runtimeOnly"("org.slf4j:slf4j-simple:2.0.17")
                "testImplementation"(platform("org.junit:junit-bom:5.11.4"))
                "testImplementation"("org.junit.jupiter:junit-jupiter")
                "testRuntimeOnly"("org.junit.platform:junit-platform-launcher")
            }
        }
        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            maxHeapSize = "1024m"
            timeout.set(java.time.Duration.ofSeconds(240))
            testLogging { events("failed", "skipped") }
        }
        tasks.withType<ShadowJar>().configureEach {
            // RDF4J discovers parsers, writers and query engines through ServiceLoader, so the libraries' service
            // files are merged. Shadow merges Kotlin's module files as well. It can only merge the copies that it is
            // given, and it warns about each of these files unless duplicates are included.
            mergeServiceFiles()
            filesMatching(listOf("META-INF/services/**", "META-INF/*.kotlin_module")) {
                duplicatesStrategy = DuplicatesStrategy.INCLUDE
            }
            exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
        }
    }
}
tasks.named("check") { dependsOn(":app:check", ":integration:check", ":qualification:rules:check") }
tasks.named("assemble") { dependsOn(":app:assemble", ":hosted:assemble", ":integration:assemble", ":qualification:rules:assemble") }
