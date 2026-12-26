plugins { kotlin("jvm"); application; id("com.gradleup.shadow") }
apply(from = rootProject.file("gradle/third-party-licences.gradle.kts"))
application { mainClass.set("org.linkedarchi.platform.LocalPlatformApp") }
dependencies {
    implementation("tools.jackson.core:jackson-databind")
    implementation("org.eclipse.rdf4j:rdf4j-repository-http")
    implementation("org.eclipse.rdf4j:rdf4j-model")
    implementation("org.eclipse.rdf4j:rdf4j-queryparser-sparql")
    implementation("org.eclipse.rdf4j:rdf4j-rio-trig")
    implementation("org.eclipse.rdf4j:rdf4j-rio-nquads")
    implementation("org.eclipse.rdf4j:rdf4j-queryresultio-binary")
    testImplementation("org.eclipse.rdf4j:rdf4j-rio-rdfxml")
    testImplementation("org.eclipse.rdf4j:rdf4j-rio-jsonld")
}
tasks.shadowJar {
    archiveFileName.set("linked-archi-app.jar")
    manifest { attributes("Implementation-Version" to project.version) }
}

tasks.register<JavaExec>("runEditing") {
    group = "application"
    description = "Run a loopback Phase B editing server with the supplied configuration"
    classpath = sourceSets.main.get().runtimeClasspath
    mainClass.set("org.linkedarchi.platform.editing.EditingPlatformApp")
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(25)) })
}
