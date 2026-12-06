plugins { kotlin("jvm") }
dependencies {
    implementation("org.eclipse.rdf4j:rdf4j-repository-sail")
    implementation("org.eclipse.rdf4j:rdf4j-sail-memory")
    implementation("org.eclipse.rdf4j:rdf4j-shacl")
    implementation("org.eclipse.rdf4j:rdf4j-queryparser-sparql")
    implementation("org.eclipse.rdf4j:rdf4j-rio-trig")
}
tasks.test {
    // Keep normal RDF4J runtime behavior; JUnit assertions remain active.
    enableAssertions = false
    // Asset-dependent qualification is opt-in; the runner stages and verifies their hashes.
    onlyIf { System.getenv("RULE_ASSETS") != null }
    environment("RULE_ASSETS", System.getenv("RULE_ASSETS") ?: "")
}
