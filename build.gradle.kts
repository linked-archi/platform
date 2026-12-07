import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension
import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    base
    kotlin("jvm") version "2.3.21" apply false
    id("com.gradleup.shadow") version "9.3.1" apply false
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
            // RDF4J discovers parsers, writers and query engines through ServiceLoader.
            mergeServiceFiles()
            filesMatching("META-INF/services/**") { duplicatesStrategy = DuplicatesStrategy.INCLUDE }
            exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
        }
    }
}
tasks.named("check") { dependsOn(":app:check", ":integration:check", ":qualification:rules:check") }
tasks.named("assemble") { dependsOn(":app:assemble", ":hosted:assemble", ":integration:assemble", ":qualification:rules:assemble") }
