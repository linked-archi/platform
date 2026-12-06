package org.linkedarchi.platform

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import java.nio.charset.CharacterCodingException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.regex.Pattern
import javax.xml.XMLConstants
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants
import javax.xml.stream.XMLStreamException

object Uploads {
    const val MAX_BYTES = 20L * 1024 * 1024
    const val NAMESPACE = "http://www.opengroup.org/xsd/archimate/3.0/"
    @JvmRecord data class SourceInfo(val identifier: String, val elements: Int, val relationships: Int, val views: Int)
    class InvalidUpload(@JvmField val status: Int, message: String) : IOException(message)

    @JvmStatic @Throws(IOException::class)
    fun copyBounded(input: InputStream, output: OutputStream, limit: Long): Long {
        var bytes = 0L
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count == -1) break
            bytes += count
            if (bytes > limit) throw InvalidUpload(413, "The file exceeds the 20 MiB upload limit.")
            output.write(buffer, 0, count)
        }
        if (bytes == 0L) throw InvalidUpload(400, "The uploaded file is empty.")
        return bytes
    }
    @JvmStatic @Throws(InvalidUpload::class)
    fun filename(encoded: String?): String {
        if (encoded.isNullOrBlank()) return "model.xml"
        if (encoded.length > 4096) throw InvalidUpload(400, "The filename header is too long.")
        val decoded = try { URLDecoder.decode(encoded, StandardCharsets.UTF_8) }
            catch (e: IllegalArgumentException) { throw InvalidUpload(400, "The filename encoding is invalid.") }
        var name = decoded.replace('\\', '/').substringAfterLast('/').replace(Regex("[\\p{Cntrl}\\p{Cf}]"), "_").trim()
        if (name == "." || name == ".." || name.isBlank()) name = "model.xml"
        return String(name.codePoints().limit(160).toArray(), 0, name.codePointCount(0, name.length).coerceAtMost(160))
    }
    @JvmStatic fun modelId(sourceIdentifier: String): String = "model-" + HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(sourceIdentifier.toByteArray(StandardCharsets.UTF_8))).take(32)

    @JvmStatic @Throws(IOException::class)
    fun inspect(file: Path): SourceInfo = inspectXml(file, InputFormat.ARCHIMATE, "model.xml")
    @JvmStatic @Throws(IOException::class)
    fun inspect(file: Path, format: InputFormat, filename: String): SourceInfo =
        if (format == InputFormat.PLANTUML) inspectPlantUml(file, filename) else inspectXml(file, format, filename)

    private fun inspectPlantUml(file: Path, filename: String): SourceInfo {
        val text = try { Files.readString(file, StandardCharsets.UTF_8) }
            catch (invalid: CharacterCodingException) { throw InvalidUpload(400, "PlantUML must be UTF-8 text.") }
        val starts = Pattern.compile("(?im)^\\s*@startuml(?:\\s|$)").matcher(text).results().count()
        val ends = Pattern.compile("(?im)^\\s*@enduml\\s*$").matcher(text).results().count()
        if (starts != 1L || ends != 1L) throw InvalidUpload(400, "Upload one standalone @startuml … @enduml diagram per file.")
        if (Pattern.compile("(?im)^\\s*!(?:include\\w*|import|theme)\\b").matcher(text).find())
            throw InvalidUpload(400, "PlantUML uploads must be self-contained; external includes, imports and themes are not supported.")
        var identifier = "plantuml:filename:$filename"
        val declaration = Pattern.compile("^\\s*'\\s*!la-model\\s*:\\s*(\\S+)\\s*$")
        for (line in text.lineSequence().take(20)) {
            if (line.trimStart().startsWith("@startuml")) break
            val match = declaration.matcher(line)
            if (match.matches()) identifier = "declared:" + match.group(1)
        }
        if (identifier.length > 1024) throw InvalidUpload(400, "The declared model identifier is too long.")
        return SourceInfo(identifier, -1, -1, -1)
    }
    private fun inspectXml(file: Path, format: InputFormat, filename: String): SourceInfo {
        val factory = XMLInputFactory.newFactory()
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false)
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false)
        factory.setProperty(XMLInputFactory.IS_REPLACING_ENTITY_REFERENCES, false)
        factory.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "")
        factory.setXMLResolver { _, _, _, _ -> throw XMLStreamException("External resources are forbidden") }
        var identifier: String? = null
        var elements = 0; var relationships = 0; var views = 0
        val path = mutableListOf<String>()
        try {
            Files.newInputStream(file).use { input ->
                val reader = factory.createXMLStreamReader(input)
                try {
                    while (reader.hasNext()) {
                        val event = reader.next()
                        if (event == XMLStreamConstants.DTD || event == XMLStreamConstants.ENTITY_REFERENCE)
                            throw InvalidUpload(400, "DTDs and entity references are not allowed in uploaded XML.")
                        if (event == XMLStreamConstants.START_ELEMENT) {
                            path.add(reader.localName)
                            if (path.size > 128) throw InvalidUpload(400, "The XML nesting depth exceeds the local limit.")
                            if (path.size == 1) {
                                val namespace = if (format == InputFormat.BPMN) "http://www.omg.org/spec/BPMN/20100524/MODEL" else NAMESPACE
                                val root = if (format == InputFormat.BPMN) "definitions" else "model"
                                if (reader.localName != root || reader.namespaceURI != namespace)
                                    throw InvalidUpload(400, "The XML does not match ${format.label}. Native Archi files require an Exchange XML export.")
                                identifier = reader.getAttributeValue(null, if (format == InputFormat.BPMN) "id" else "identifier")
                                if (format == InputFormat.BPMN && identifier.isNullOrBlank()) identifier = "filename:$filename"
                                if (identifier.isNullOrBlank() || identifier.length > 1024)
                                    throw InvalidUpload(400, "The Exchange model must have a nonempty identifier of at most 1024 characters.")
                            }
                            if (format == InputFormat.BPMN && reader.localName == "import")
                                throw InvalidUpload(400, "BPMN uploads must be self-contained; external model imports are not supported.")
                            if (NAMESPACE == reader.namespaceURI) {
                                if (path == listOf("model", "elements", "element")) elements++
                                if (path == listOf("model", "relationships", "relationship")) relationships++
                                if (path == listOf("model", "views", "diagrams", "view")) views++
                            }
                        } else if (event == XMLStreamConstants.END_ELEMENT) path.removeAt(path.lastIndex)
                    }
                } finally { reader.close() }
            }
        } catch (e: XMLStreamException) {
            throw InvalidUpload(400, "The file is not well-formed, supported XML. DTDs and external entities are forbidden.")
        }
        val id = identifier ?: throw InvalidUpload(400, "The XML file does not contain a model.")
        return if (format == InputFormat.BPMN) SourceInfo("bpmn:$id", -1, -1, -1) else SourceInfo(id, elements, relationships, views)
    }
}
