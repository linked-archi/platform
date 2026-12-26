import java.util.jar.JarFile
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.w3c.dom.Element

// Puts the platform's licence, and a list of the libraries with their licences, into the JAR that this module ships.
// Most of the libraries' licences ask that their text goes with every copy. The app's JAR unpacks its libraries, so
// without the list it would keep only one file of each name.

// Texts for libraries whose JARs ship none, by the library's group. The files are copies from the libraries' source
// repositories. A library under the Apache License needs no entry, because the platform's own LICENSE is that text.
val textsByGroup = mapOf(
    "ch.qos.logback" to listOf("Logback-LICENSE.txt", "EPL-2.0.txt"),
    "org.eclipse.rdf4j" to listOf("RDF4J-LICENSE.txt"),
    "org.ow2.asm" to listOf("ASM-LICENSE.txt"),
)
val legalFile = Regex("(licen[cs]e|notice|copying)([-._][^/]*)?", RegexOption.IGNORE_CASE)

fun Element.child(name: String): Element? =
    (0 until childNodes.length).map(childNodes::item).filterIsInstance<Element>().firstOrNull { it.tagName == name }

fun Element.text(name: String): String? = child(name)?.textContent?.trim()?.ifEmpty { null }

// The licences that a library's POM declares. A POM without any inherits them from its parent.
fun declaredLicences(coordinates: String): List<String> {
    val file = configurations.detachedConfiguration(dependencies.create("$coordinates@pom")).singleFile
    val pom = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).documentElement
    val licences = pom.child("licenses")?.getElementsByTagName("license")
    if (licences != null && licences.length > 0) {
        return (0 until licences.length).map { licences.item(it) as Element }
            .map { it.text("name") ?: it.text("url") }
            .map { it ?: throw GradleException("$coordinates declares an empty licence.") }
    }
    val parent = pom.child("parent") ?: return emptyList()
    return declaredLicences(listOf("groupId", "artifactId", "version").joinToString(":") { parent.text(it)!! })
}

val thirdPartyLicences = tasks.register("thirdPartyLicences") {
    description = "List the libraries that this module's JAR bundles, with their licences."
    val runtimeClasspath = configurations.named("runtimeClasspath")
    val texts = rootProject.layout.projectDirectory.dir("third-party")
    val apacheLicence = rootProject.layout.projectDirectory.file("LICENSE")
    val output = layout.buildDirectory.file("licences/third-party-licences.txt")
    inputs.files(runtimeClasspath)
    inputs.dir(texts)
    inputs.file(apacheLicence)
    outputs.file(output)
    doLast {
        val list = StringBuilder()
        var count = 0
        // Each text with the libraries it belongs to, so that a shared text is written once. Copies of a text that
        // differ only in their spacing count as the same text.
        val texted = linkedMapOf<String, Pair<String, MutableList<String>>>()
        fun add(text: String, library: String) {
            val words = text.trim().replace(Regex("\\s+"), " ")
            texted.getOrPut(words) { text.replace("\r\n", "\n").trim('\n') to mutableListOf() }.second.add(library)
        }
        val libraries = runtimeClasspath.get().incoming.artifacts.artifacts
            .mapNotNull { artifact ->
                (artifact.id.componentIdentifier as? ModuleComponentIdentifier)?.let { it to artifact.file }
            }
            .distinct().sortedBy { (id, _) -> id.displayName }
        for ((id, file) in libraries) JarFile(file).use { jar ->
            // A starter of Spring Boot only names other libraries, and bootJar leaves it out.
            if (jar.manifest?.mainAttributes?.getValue("Spring-Boot-Jar-Type") == "dependencies-starter") return@use
            val library = id.displayName
            val licences = declaredLicences(library)
            count++
            list.appendLine(library)
            list.appendLine("    Licence: ${licences.joinToString("; ").ifEmpty { "none declared" }}")
            val folder = "${id.group.replace('.', '/')}/${id.module}/${id.version}"
            list.appendLine("    Source:  https://repo.maven.apache.org/maven2/$folder/")
            val names = jar.entries().asSequence().map { it.name }
                .filter { legalFile.matches(it.substringAfterLast('/')) && !it.endsWith(".class") }.sorted().toList()
            names.forEach { name ->
                add(jar.getInputStream(jar.getEntry(name)).reader().readText(), "$library, $name")
            }
            if (names.isEmpty()) {
                val declared = licences.joinToString("; ").ifEmpty { "no licence" }
                val isApache = Regex("Apache.*2").containsMatchIn(declared)
                val kept = textsByGroup[id.group]?.map { texts.file(it).asFile }
                    ?: listOf(apacheLicence.asFile).takeIf { isApache }
                    ?: throw GradleException("$library ships no licence text and declares $declared. Put the text " +
                        "from its source repository into third-party/, and name the file in " +
                        "gradle/third-party-licences.gradle.kts.")
                kept.forEach { add(it.readText(), "$library, whose JAR ships no licence text") }
            }
        }
        val rule = "=".repeat(80)
        output.get().asFile.writeText(buildString {
            appendLine("This JAR bundles $count libraries from Maven Central.")
            appendLine()
            appendLine("Each library is listed with the licences that it declares there, and with the address where its")
            appendLine("source code can be downloaded. If a library offers a choice of licences, all of them are named.")
            appendLine("The licence and notice texts follow the list.")
            appendLine()
            append(list)
            for ((text, users) in texted.values) {
                appendLine().appendLine(rule)
                users.forEach { appendLine(it) }
                appendLine(rule).appendLine()
                appendLine(text)
            }
        })
    }
}

// The JAR that is shipped is the app's shadowJar or the hosted service's bootJar.
tasks.withType<Jar>().matching { it.name == "shadowJar" || it.name == "bootJar" }.configureEach {
    metaInf {
        from(rootProject.files("LICENSE", "NOTICE"))
        from(thirdPartyLicences)
    }
}
