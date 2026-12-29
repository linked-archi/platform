package org.linkedarchi.platform.editing

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import org.linkedarchi.platform.Json

// These tests start the node program, which the pinned build image does not have. The app's image build
// (containers/app.Dockerfile) and make verify-api-contracts set the variable to leave them out.
@DisabledIfEnvironmentVariable(named = "LINKED_ARCHI_TEST_WITHOUT_NODE", matches = "1")
class CanonicalModelCodecTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `a validation report with as many findings as the codec gives is read`() {
        // The codec reports at most ten terms the pinned set does not define, and 41 SHACL results.
        val validation = checkNotNull(validate(terms = 10, results = 41).validation)
        assertTrue(validation.blocked)
        assertEquals(51, validation.findings.size)
        assertEquals(10, validation.findings.count { it.getValue("message").contains("does not define") })
    }

    @Test
    fun `a validation report with more findings than the codec gives is refused`() {
        val failure = assertThrows(IOException::class.java) { validate(terms = 10, results = 42) }
        assertEquals("The model codec returned an invalid validation report.", failure.message)
    }

    @Test
    fun `the changes the codec records against the baseline are read`() {
        val changes = listOf(
            ConceptChange("$SHOP/payments", "element", "changed", listOf("semantic"), properties = listOf(LABEL)),
            ConceptChange("$SHOP/serves", "relationship", "added", listOf("semantic", "views"), types = listOf("$SHOP/Serving"),
                source = "$SHOP/payments", target = "$SHOP/web-shop"),
        )
        assertEquals(changes, record(Json.encode(changes.map(ConceptChange::json)), changes.size).changes)
    }

    @Test
    fun `a codec that writes no list of changes records none`() {
        // The codec writes no list when it would be too long to keep.
        assertNull(record(null, null).changes)
    }

    @Test
    fun `a list of changes the codec gets wrong is refused`() {
        val payments = mapOf("subject" to "$SHOP/payments", "kind" to "element", "status" to "changed", "graphs" to listOf("semantic"))
        for ((changes, count) in listOf(
            listOf(payments) to 2,
            listOf(payments, payments) to 2,
            listOf(payments + ("subject" to "_:b0")) to 1,
            listOf(payments + ("properties" to listOf("not an IRI"))) to 1,
            listOf(payments + ("graphs" to emptyList<String>())) to 1,
            listOf(payments + ("graphs" to listOf("secret"))) to 1,
            listOf(payments + ("kind" to "widget")) to 1,
            listOf(payments + ("status" to "renamed")) to 1,
            mapOf("changes" to listOf(payments)) to 1,
        )) {
            val failure = assertThrows(IOException::class.java, { record(Json.encode(changes), count) }, "$changes")
            assertEquals("The model codec returned an invalid list of changes.", failure.message)
        }
    }

    @Test
    fun `the names the codec gives a model are read`() {
        val names = listOf(ModelName("Acme shop", "en"), ModelName("Acme-Laden", "de-AT"), ModelName("Acme"), ModelName("😀".repeat(200)))
        assertEquals(names, named(Json.encode(names.map(ModelName::json))).names)
        // A model without a name records that it has none. An earlier codec gives no names, and none are recorded.
        assertEquals(emptyList<ModelName>(), named("[]").names)
        assertNull(named(null).names)
    }

    @Test
    fun `names the codec gets wrong are refused`() {
        for (names in listOf(
            "{}", "\"Acme shop\"", "null", "[\"Acme shop\"]", "[{}]",
            Json.encode(listOf(mapOf("value" to ""))),
            Json.encode(listOf(mapOf("value" to "x".repeat(201)))),
            Json.encode(listOf(mapOf("value" to "Acme shop", "language" to "not a tag"))),
            Json.encode(listOf(mapOf("value" to 7))),
        )) {
            val failure = assertThrows(IOException::class.java, { named(names) }, names)
            assertEquals("The model codec returned invalid model names.", failure.message)
        }
    }

    /** Converts a model with a stand-in codec, which answers with [names] as JSON where it is not null. */
    private fun named(names: String?): CanonicalModel {
        val entry = Files.writeString(root.resolve("codec.mjs"), """
            import { readFileSync, writeFileSync } from 'node:fs';
            const request = JSON.parse(readFileSync(process.argv[2], 'utf8'));
            writeFileSync(request.output, readFileSync(request.input));
            const digest = '0'.repeat(64);
            const graphs = Object.fromEntries(['model', 'semantic', 'views', 'provenance']
              .map(role => [role, 'https://example.test/shop/graphs/' + role]));
            process.stdout.write(JSON.stringify({ assetBundle: { id: request.bundleId, sha256: digest },
              bundledAssetsSha256: digest, modelIri: 'https://example.test/shop', graphs ${names?.let { ", names: $it" } ?: ""} }));
        """.trimIndent())
        return CanonicalModelCodec(entry).convert(MODEL, "trig", "trig", BUNDLED_ASSETS_ID, null, validate = true)
    }

    /**
     * Validates a model against a baseline with a stand-in codec, which writes [changes] as its list of changes and
     * answers [count], each where it is not null.
     */
    private fun record(changes: String?, count: Int?): CanonicalModel {
        val list = changes?.let { Files.writeString(root.resolve("changes-given.json"), it) }
        val entry = Files.writeString(root.resolve("codec.mjs"), """
            import { copyFileSync, readFileSync, writeFileSync } from 'node:fs';
            const request = JSON.parse(readFileSync(process.argv[2], 'utf8'));
            if (request.changes !== 'changes.json' || request.baseline !== 'baseline.trig') process.exit(3);
            writeFileSync(request.output, readFileSync(request.input));
            const list = ${list?.let { Json.encode(it.toString()) } ?: "null"};
            if (list) copyFileSync(list, request.changes);
            const digest = '0'.repeat(64);
            const graphs = Object.fromEntries(['model', 'semantic', 'views', 'provenance']
              .map(role => [role, 'https://example.test/shop/graphs/' + role]));
            process.stdout.write(JSON.stringify({ assetBundle: { id: request.bundleId, sha256: digest },
              bundledAssetsSha256: digest, modelIri: 'https://example.test/shop', graphs,
              validation: { blocked: false, findings: [] }, ${count?.let { "changes: $it" } ?: ""} }));
        """.trimIndent())
        return CanonicalModelCodec(entry).convert(MODEL, "trig", "trig", BUNDLED_ASSETS_ID, null,
            validate = true, reportValidation = true, baseline = MODEL, changes = true)
    }

    /** Converts a model with a stand-in codec, which answers with the given findings. */
    private fun validate(terms: Int, results: Int): CanonicalModel {
        val entry = Files.writeString(root.resolve("codec.mjs"), standIn(terms, results))
        return CanonicalModelCodec(entry).convert(MODEL, "trig", "trig", BUNDLED_ASSETS_ID, null,
            validate = true, reportValidation = true)
    }

    private companion object {
        const val SHOP = "https://example.test/shop"
        const val LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel"
        const val MODEL =
            "<https://example.test/shop/graphs/model> { <https://example.test/shop> <urn:kind> <urn:Model> . }\n"

        /** Copies the model, and answers as the codec does on the bundled set, with a blocked validation. */
        fun standIn(terms: Int, results: Int) = """
            import { readFileSync, writeFileSync } from 'node:fs';
            const request = JSON.parse(readFileSync(process.argv[2], 'utf8'));
            writeFileSync(request.output, readFileSync(request.input));
            const term = index => 'https://example.test/terms/' + index;
            const findings = [
              ...Array.from({ length: $terms }, (_, index) => ({ severity: 'Violation', focusNode: term(index),
                message: 'The metamodel set this version is pinned to does not define ' + term(index) + '.' })),
              ...Array.from({ length: $results }, (_, index) => ({ severity: 'Violation', message: 'Less than 1 values',
                focusNode: 'https://example.test/elements/' + index,
                resultPath: 'http://www.w3.org/2004/02/skos/core#prefLabel',
                sourceShape: 'https://example.test/shapes/named' })),
            ];
            const digest = '0'.repeat(64);
            const graphs = Object.fromEntries(['model', 'semantic', 'views', 'provenance']
              .map(role => [role, 'https://example.test/shop/graphs/' + role]));
            process.stdout.write(JSON.stringify({ assetBundle: { id: request.bundleId, sha256: digest },
              bundledAssetsSha256: digest, modelIri: 'https://example.test/shop', graphs,
              validation: { blocked: true, findings } }));
        """.trimIndent()
    }
}
