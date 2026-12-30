import java.time.Duration

plugins {
    kotlin("jvm")
    kotlin("plugin.spring") version "2.4.21"
    id("org.springframework.boot") version "4.1.4"
}
apply(from = rootProject.file("gradle/third-party-licences.gradle.kts"))

dependencies {
    implementation(platform(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES))
    implementation(project(":app")) {
        exclude(group = "org.slf4j", module = "slf4j-simple")
    }
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-client")
    // A program's key is a bearer token the platform checks itself: Spring Security's resource server, without
    // Spring Boot's configuration of an identity provider's tokens.
    implementation("org.springframework.security:spring-security-oauth2-resource-server")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("tools.jackson.module:jackson-module-kotlin")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.testcontainers:testcontainers-postgresql")
}

tasks.bootJar { archiveFileName.set("linked-archi-hosted.jar") }

tasks.test {
    // The route check reads the editing contract (OPS-08): a change to it runs the tests again.
    inputs.file(rootProject.file("contracts/openapi-editing.json")).withPathSensitivity(PathSensitivity.RELATIVE)
    // The tenant boundary test alone has taken 211 s on a busy computer, near the 240 s every test task
    // has: this task gets more than twice its longest time.
    timeout.set(Duration.ofSeconds(600))
    useJUnitPlatform {
        excludeTags("hosted-models", "hosted-canonical-models", "hosted-editing", "hosted-git", "workspace-oidc",
            "source-refresh", "publication-recovery", "kernel-upgrade")
    }
}

mapOf("testModelReads" to "hosted-models", "testCanonicalModels" to "hosted-canonical-models",
    "testEditing" to "hosted-editing", "testHostedGit" to "hosted-git", "testWorkspaceOidc" to "workspace-oidc",
    "testSourceRefresh" to "source-refresh", "testPublicationRecovery" to "publication-recovery",
    "testKernelUpgrade" to "kernel-upgrade").forEach { (name, tag) ->
    tasks.register<Test>(name) {
        description = "Run $tag qualification against configured fixture stores."
        group = "verification"
        testClassesDirs = sourceSets.test.get().output.classesDirs
        classpath = sourceSets.test.get().runtimeClasspath
        useJUnitPlatform { includeTags(tag) }
        outputs.upToDateWhen { false } // The qualification starts fresh fixture stores on each run.
    }
}

listOf("testWorkspaceOidc", "testHostedGit").forEach { name ->
    tasks.named<Test>(name) {
        // The Workspace and two-tool qualifications drive a browser through sign-in, review and publication on both
        // stores. Their tests let the browser run for up to 600 s and 420 s, and have taken 428 s and about 350 s. The
        // tasks get 900 s, so that a run that takes too long is stopped by its test, which then says so.
        timeout.set(Duration.ofSeconds(900))
    }
}
