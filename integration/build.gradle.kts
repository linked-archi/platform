plugins { kotlin("jvm"); application; id("com.gradleup.shadow") }
application { mainClass.set("org.linkedarchi.platform.VerifyRdf4jHttp") }
dependencies {
    implementation(project(":app"))
    implementation("org.eclipse.rdf4j:rdf4j-repository-http")
    implementation("org.eclipse.rdf4j:rdf4j-model")
    implementation("org.eclipse.rdf4j:rdf4j-queryparser-sparql")
    implementation("org.eclipse.rdf4j:rdf4j-rio-trig")
    implementation("org.eclipse.rdf4j:rdf4j-rio-nquads")
    implementation("org.eclipse.rdf4j:rdf4j-queryresultio-binary")
}
sourceSets.main {
    resources.srcDir("../app/src/test/resources")
    resources.include("compatibility/dataset.trig", "compatibility/rdf12.trig")
}
tasks.shadowJar { archiveFileName.set("rdf4j-http-proof.jar") }
tasks.register("dependencyReport") {
    val output = layout.buildDirectory.file("dependencies.txt")
    outputs.file(output)
    doLast {
        output.get().asFile.writeText(configurations.runtimeClasspath.get().resolvedConfiguration
            .resolvedArtifacts.map { it.moduleVersion.id.toString() }.sorted().joinToString("\n", postfix = "\n"))
    }
}
