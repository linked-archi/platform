package org.linkedarchi.platform.hosted

import java.net.http.HttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.linkedarchi.platform.editing.CanonicalModelCodec
import org.linkedarchi.platform.editing.PublishedModelStore
import org.linkedarchi.platform.hosted.HostedTestRuntime.browser
import org.linkedarchi.platform.hosted.HostedTestRuntime.db
import org.linkedarchi.platform.hosted.HostedTestRuntime.mutate
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Tag("hosted-canonical-models")
class HostedCanonicalModelsIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `canonical model variants survive hosted TriG and Turtle exports on both stores`() {
        val codecEntry = Path.of(requiredEnvironment("LINKED_ARCHI_TEST_MODEL_CODEC")).toRealPath()
        val generated = Path.of(requiredEnvironment("LINKED_ARCHI_TEST_STUDIO_FIXTURE"))
        val bundles = generated.resolve("bundles")
        val studio = json.readTree(Files.readAllBytes(generated.resolve("studio-qualification.json")))
        val cases = fixtures(generated, studio)
        val codecDriver = CodecDriver(codecEntry, bundles, temporary)
        val expected = cases.associateWith { fixture ->
            codecDriver.convert(fixture.input, fixture.format, "trig", fixture.bundleId)
        }
        val studioFixture = cases.single { it.bundleId == studio.text("bundleId") }
        val studioPin = expected.getValue(studioFixture).bundleSha
        val shapes = bundles.resolve(studio.text("shapesPath"))
        verifyRejections(codecDriver, cases.first(), studioFixture, studioPin, shapes)

        val gitRoot = temporary.resolve("git")
        val rdf4j = HostedRdf4jTestEndpoint(requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_SERVER"),
            requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_REPOSITORY"))
        val codec = CanonicalModelCodec(codecEntry, bundles)
        val stores = mapOf(
            "git" to PublishedModelStore.git(gitRoot),
            "rdf4j" to PublishedModelStore.rdf4j(rdf4j.server, rdf4j.repository),
        )
        val records = stores.flatMap { (backend, store) ->
            store.use {
                cases.map { fixture ->
                    val artifact = expected.getValue(fixture)
                    val id = "${fixture.name}-$backend"
                    val result = store.provisionNormalized(TENANT, id, fixture.input, fixture.format, codec,
                        fixture.bundleId, artifact.bundleSha)
                    Published(id, backend, fixture, artifact, result.getValue("headVersion") as String)
                }
            }
        }
        assertTrue(expected.getValue(studioFixture).bundleSha != expected.getValue(cases.first()).bundleSha)

        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer, "--linked-archi.models.git-root=$gitRoot",
                    "--linked-archi.models.rdf4j.server=${rdf4j.server}", "--linked-archi.models.rdf4j.repository=${rdf4j.repository}",
                    "--linked-archi.models.codec=$codecEntry", "--linked-archi.models.bundle-directory=$bundles",
                    "--linked-archi.models.new-models=rdf4j",
                ).use { app ->
                    val extensionRecords = records.filter { it.fixture == studioFixture }
                    seedRegistry(postgres, issuer.issuerUri, records, extensionRecords)
                    val index = bundles.resolve("${studioFixture.bundleId}.json")
                    val sealed = SealedBundle(Files.readAllBytes(index), json.readTree(Files.readAllBytes(index)).required("documents")
                        .values().associate { it.text("sha256") to bundles.resolve(it.text("path")) })
                    assertEquals(studioPin, sealed.pin(studioFixture.bundleId))
                    val shapesSha = sealed.documents.entries.single { it.value == shapes }.key
                    browser(app).use { anonymous ->
                        anonymous.expectResponse(401, records.first().turtlePath, headers = TURTLE)
                        for (record in extensionRecords) {
                            anonymous.expect(401, record.bundlePath)
                            anonymous.expect(401, record.documentPath(shapesSha))
                        }
                    }
                    browser(app).use { outsider ->
                        outsider.login(issuer, "outsider")
                        for (record in records) {
                            outsider.expectResponse(404, record.turtlePath, headers = TURTLE)
                            outsider.expect(404, record.bundlePath)
                            outsider.expect(404, record.documentPath(shapesSha))
                        }
                    }
                    browser(app).use { viewer ->
                        viewer.login(issuer, "viewer")
                        for (record in records) {
                            viewer.expectResponse(200, record.turtlePath, headers = TURTLE)
                            viewer.expect(403, "${record.versionPath}/storage-manifest")
                        }
                        // Each model is listed under the name that it gives itself, whatever its store and metamodel are.
                        assertEquals(records.associate { it.id to listOf("en" to it.fixture.modelName) }, listedNames(viewer))
                        // A version on the bundled assets alone has no bundle of its own; the others answer theirs.
                        for (record in records - extensionRecords.toSet()) {
                            viewer.expect(404, record.bundlePath)
                            viewer.expect(404, record.documentPath(shapesSha))
                        }
                        for (record in extensionRecords) {
                            qualifyBundle(viewer, record, sealed)
                            viewer.expect(404, record.documentPath("0".repeat(64)))
                            viewer.expect(404, record.documentPath(studioFixture.bundleId))
                            viewer.expect(404, "/api/v1/tenants/$TENANT/models/${record.id}/versions/version-unknown/asset-bundle")
                        }
                        // A document that no longer has the SHA-256 of the index is not sent. The rest of the bundle is.
                        for (change in listOf(::withoutFile, ::withTamperedFile)) change(shapes) {
                            for (record in extensionRecords) {
                                assertEquals("unavailable", viewer.expect(503, record.documentPath(shapesSha)).text("code"))
                                qualifyBundle(viewer, record, SealedBundle(sealed.index, sealed.documents - shapesSha))
                            }
                        }
                        // Without an index the codec would read, nothing of the bundle is sent.
                        for (change in listOf<(() -> Unit) -> Unit>({ withoutFile(index, it) },
                            { withContent(index, "{\"documents\": []}".toByteArray(), it) })) change {
                            for (record in extensionRecords) {
                                assertEquals("unavailable", viewer.expect(503, record.bundlePath).text("code"))
                                viewer.expect(503, record.documentPath(shapesSha))
                            }
                        }
                        // An index rewritten after the version was pinned is sent as it is stored. The pin a tool
                        // computes from it is no longer the version's, which is how the tool finds out.
                        val rewritten = SealedBundle(sealed.index + '\n'.code.toByte(), sealed.documents)
                        assertTrue(rewritten.pin(studioFixture.bundleId) != studioPin)
                        withContent(index, rewritten.index) {
                            for (record in extensionRecords) qualifyBundle(viewer, record, rewritten)
                        }
                        for (record in extensionRecords) qualifyBundle(viewer, record, sealed)
                    }
                    // An account that reads one graph of the model reads the metamodel of that graph's version too.
                    browser(app).use { scoped ->
                        scoped.login(issuer, "scoped-editor")
                        for (record in extensionRecords) {
                            assertFalse(scoped.expect(200, record.versionPath).required("complete").asBoolean())
                            qualifyBundle(scoped, record, sealed)
                        }
                        // It gets those models without their names, which are in the model graph.
                        assertEquals(records.associate { record ->
                            record.id to if (record in extensionRecords) null else listOf("en" to record.fixture.modelName)
                        }, listedNames(scoped))
                    }
                    browser(app).use { admin ->
                        val csrf = admin.login(issuer, "admin")
                        val manifests = records.associateWith { record -> qualifyExports(admin, codecDriver, record) }
                        verifyPhysicalRdf(rdf4j, manifests)
                        withoutFile(shapes) {
                            verifyUnavailableTurtle(admin, extensionRecords)
                        }
                        withTamperedFile(shapes) {
                            verifyUnavailableTurtle(admin, extensionRecords)
                        }
                        for (record in extensionRecords) qualifyExports(admin, codecDriver, record)
                        qualifyAddition(admin, csrf, codecDriver, expected.getValue(cases.first()), cases.first())
                    }
                }
            }
        }
    }

    private fun fixtures(generated: Path, studio: JsonNode): List<Fixture> {
        val shop = fixturePath("branch-interop/shop.trig")
        val rawLegacy = fixturePath("model-codec/archimate32-seed.ttl")
        assertEquals("3665053e23d8e054bf3383be267e6937900aa93159890f7b15839355c100a81c", digest(Files.readAllBytes(shop)))
        assertEquals("4663a15515886f7f4bd6e803cc73b1bc0c750e5dc116c6b046c0e6e507898c6c", digest(Files.readAllBytes(rawLegacy)))
        return listOf(
            Fixture("archimate4", Files.readString(shop), "trig", BUILT_IN, SHOP + "model", SHOP_NAME, shopWitnesses + mapOf(
                "model" to "<${SHOP}model> arch:modelConformsToMetamodel <https://meta.linked.archi/archimate4/metamodel#ArchiMate4>",
                "semantic" to "<${SHOP}card-payment-serves-web-shop> rdf:reifies " +
                    "<<( <${SHOP}card-payment> <https://meta.linked.archi/archimate4/onto#serves> <${SHOP}web-shop> )>>",
            )),
            Fixture("archimate32", Files.readString(rawLegacy), "turtle", BUILT_IN, ORDERS + "model", "Acme orders (ArchiMate 3.2)", mapOf(
                "model" to "<${ORDERS}model> arch:modelConformsToMetamodel <https://meta.linked.archi/archimate3/metamodel#ArchiMate3.2>",
                "semantic" to "<${ORDERS}order-component> a <https://meta.linked.archi/archimate3/onto#ApplicationComponent>; " +
                    "skos:prefLabel \"Composant commande\"@fr; <${ORDERS}externalCode> \"ORD-32\"",
                "views" to "<${ORDERS}node-component> vis:bounds-x \"240\"^^xsd:double",
                "provenance" to "<${ORDERS}provenance/import> a prov:Activity",
            )),
            Fixture("studio", Files.readString(generated.resolve("studio-shop.trig")), "trig", studio.text("bundleId"),
                SHOP + "model", SHOP_NAME, shopWitnesses + mapOf(
                    "model" to "<${SHOP}model> arch:modelConformsToMetamodel <${studio.text("manifestIri")}>",
                    "semantic" to "<${SHOP}payments> a <${studio.text("typeIri")}>; <${studio.text("fieldIri")}> \"Standard\"",
                )),
        )
    }

    private fun verifyRejections(
        codec: CodecDriver, shop: Fixture, studio: Fixture, studioPin: String, shapes: Path,
    ) {
        codec.reject(shop.input + "\n<https://off-partition.example/graph> { <urn:test:subject> <urn:test:predicate> \"outside\" . }\n",
            "trig", BUILT_IN)
        val invalidStudio = studio.input.lines().filterNot { it.contains("#supportTier>") }.joinToString("\n")
        assertTrue(invalidStudio != studio.input)
        codec.reject(invalidStudio, "trig", studio.bundleId, studioPin)
        codec.reject(studio.input, "trig", BUILT_IN)
        codec.reject(studio.input, "trig", studio.bundleId, "0".repeat(64))
        withoutFile(shapes) { codec.reject(studio.input, "trig", studio.bundleId, studioPin) }
        withTamperedFile(shapes) { codec.reject(studio.input, "trig", studio.bundleId, studioPin) }
    }

    private fun withoutFile(file: Path, work: () -> Unit) {
        val original = Files.readAllBytes(file)
        Files.delete(file)
        try {
            work()
        } finally {
            Files.write(file, original)
        }
    }

    private fun withTamperedFile(file: Path, work: () -> Unit) {
        val original = Files.readAllBytes(file)
        Files.writeString(file, original.decodeToString() + "\n# Tampered after the bundle was pinned\n")
        try {
            work()
        } finally {
            Files.write(file, original)
        }
    }

    private fun withContent(file: Path, content: ByteArray, work: () -> Unit) {
        val original = Files.readAllBytes(file)
        Files.write(file, content)
        try {
            work()
        } finally {
            Files.write(file, original)
        }
    }

    /**
     * Returns the names of each model in the workspace's list, by the model's identifier, as pairs of a language and a
     * name (PD-27). They are `null` for a model that is listed without names.
     */
    private fun listedNames(browser: HostedTestBrowser): Map<String, List<Pair<String, String>>?> =
        browser.expect(200, "/api/v1/tenants/$TENANT/workspaces/models/models").required("models").values().associate { model ->
            model.text("id") to model.get("names")?.values()?.map { it.text("language") to it.text("value") }
        }

    /** The platform answers the index byte for byte and each listed document with the SHA-256 the index gives it. */
    private fun qualifyBundle(browser: HostedTestBrowser, record: Published, sealed: SealedBundle) {
        val index = browser.expectResponse(200, record.bundlePath)
        assertEquals("application/json", index.headers().firstValue("Content-Type").orElseThrow().substringBefore(';'))
        assertArrayEquals(sealed.index, index.body())
        for ((sha256, file) in sealed.documents) {
            val document = browser.expectResponse(200, record.documentPath(sha256), headers = TURTLE)
            assertEquals("text/turtle", document.headers().firstValue("Content-Type").orElseThrow().substringBefore(';'))
            assertArrayEquals(Files.readAllBytes(file), document.body())
            assertEquals(sha256, digest(document.body()))
        }
    }

    /**
     * A model that an administrator adds over HTTP is the one that an operator's import makes of the same file (PD-29).
     * The kernel's own reason comes with a model that is refused.
     */
    private fun qualifyAddition(admin: HostedTestBrowser, csrf: HostedCsrf, codec: CodecDriver, artifact: Artifact, fixture: Fixture) {
        fun add(status: Int, id: String, rdf: String): JsonNode = admin.expect(status, "/api/v1/tenants/$TENANT/workspaces/models/models", "POST",
            json.writeValueAsString(mapOf("id" to id, "rdf" to rdf, "access" to "members")), csrf)
        val added = add(201, "added", fixture.input)
        assertEquals(listOf("added", fixture.modelIri, fixture.modelName), listOf(added.text("id"), added.text("modelIri"),
            added.required("names").values().single().text("value")))
        assertEquals(added, add(200, "added", fixture.input))
        val head = admin.expect(200, "/api/v1/tenants/$TENANT/models/added/branches").required("branches").values().single().text("headVersion")
        qualifyExports(admin, codec, Published("added", "rdf4j", fixture, artifact, head))

        fun changed(from: String, to: String) = fixture.input.replace(from, to).also { assertTrue(it != fixture.input) }
        val name = "skos:prefLabel \"Card payment\"@en;"
        val nameless = add(422, "refused", changed(name, ""))
        assertEquals("validation_failed", nameless.text("code"))
        assertEquals(listOf(SHOP + "card-payment"), nameless.required("findings").values()
            .filter { it.text("severity") == "Violation" }.map { it.text("focusNode") })
        for ((rdf, reason) in listOf(
            "This is no RDF." to "not valid TriG",
            changed(name, "$name skos:note [ skos:prefLabel \"A resource without an IRI\" ];") to "stable RDF terms",
            changed("archimate4/metamodel#", "archimate9/metamodel#") to "archimate9/metamodel#ArchiMate4",
        )) {
            val refused = add(422, "refused", rdf)
            assertEquals("invalid_rdf", refused.text("code"))
            assertTrue(refused.text("message").contains(reason), refused.text("message"))
        }
        admin.expect(404, "/api/v1/tenants/$TENANT/models/refused/branches")
    }

    private fun verifyUnavailableTurtle(browser: HostedTestBrowser, records: List<Published>) {
        for (record in records) {
            browser.expectResponse(503, record.turtlePath, headers = TURTLE)
            val artifact = browser.expectResponse(200, record.rdfPath, headers = TRIG)
            assertArrayEquals(record.artifact.bytes, artifact.body())
        }
    }

    private fun qualifyExports(browser: HostedTestBrowser, codec: CodecDriver, record: Published): JsonNode {
        val fixture = record.fixture
        val manifest = browser.expect(200, record.versionPath)
        assertEquals(fixture.modelIri, manifest.text("modelIri"))
        assertEquals(digest(record.artifact.bytes), manifest.text("sha256"))
        checkPin(manifest, record)
        val logical = manifest.required("graphs").values().associate { it.text("role") to it.text("iri") }
        assertEquals(record.artifact.graphs, logical)

        val stored = browser.expect(200, "${record.versionPath}/storage-manifest")
        assertEquals(record.backend, stored.text("backend"))
        assertEquals(digest(record.artifact.bytes), stored.text("rdfSha256"))
        checkPin(stored, record)
        val storedGraphs = stored.required("graphs").values()
        assertEquals(logical, storedGraphs.associate { it.text("role") to it.text("logicalIri") })
        if (record.backend == "rdf4j") assertEquals(4, storedGraphs.map { it.text("context") }.toSet().size)
        else assertTrue(storedGraphs.none { it.has("context") })

        val trig = browser.expectResponse(200, record.rdfPath, headers = TRIG)
        assertEquals("application/trig", trig.headers().firstValue("Content-Type").orElseThrow().substringBefore(';'))
        assertArrayEquals(record.artifact.bytes, trig.body())
        val turtle = browser.expectResponse(200, record.turtlePath, headers = TURTLE)
        assertEquals("text/turtle", turtle.headers().firstValue("Content-Type").orElseThrow().substringBefore(';'))
        val reimported = codec.convert(turtle.body().decodeToString(), "turtle", "trig", fixture.bundleId, record.artifact.bundleSha)
        assertEquals(record.artifact.graphs, reimported.graphs)
        assertEquals(record.artifact.bundleSha, reimported.bundleSha)
        assertArrayEquals(record.artifact.bytes, reimported.bytes, "Reimporting Turtle restores every canonical version graph and term")
        return stored
    }

    private fun verifyPhysicalRdf(rdf4j: HostedRdf4jTestEndpoint, manifests: Map<Published, JsonNode>) {
        HttpClient.newHttpClient().use { client ->
            for ((record, manifest) in manifests.filterKeys { it.backend == "rdf4j" }) {
                for (graph in manifest.required("graphs").values()) {
                    val role = graph.text("role")
                    val context = graph.text("context")
                    val expected = record.fixture.witnesses.getValue(role)
                    assertTrue(rdf4j.ask(client, "$prefixes ASK { GRAPH <$context> { $expected } }"),
                        "The ${record.fixture.name} storage graph for $role is missing $expected")
                }
            }
        }
    }

    private fun checkPin(manifest: JsonNode, record: Published) {
        val pin = manifest.required("assetBundle")
        assertEquals(record.fixture.bundleId, pin.text("id"))
        assertEquals(record.artifact.bundleSha, pin.text("sha256"))
        assertTrue(pin.text("sha256").matches(Regex("[a-f0-9]{64}")))
    }

    private fun seedRegistry(postgres: PostgreSQLContainer, issuer: String, records: List<Published>, scoped: List<Published>) {
        db(postgres).use { db ->
            db.autoCommit = false
            mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", TENANT, "Canonical models")
            mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", TENANT, "models", "Models")
            for (subject in listOf("admin", "viewer", "scoped-editor", "outsider")) {
                mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
            }
            val membership = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
            mutate(db, membership, TENANT, "models", issuer, "admin", "administrator")
            mutate(db, membership, TENANT, "models", issuer, "viewer", "viewer")
            mutate(db, membership, TENANT, "models", issuer, "scoped-editor", "viewer")
            val bind = "INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend) VALUES (?, ?, ?, ?, ?)"
            for (record in records) mutate(db, bind, TENANT, record.id, "models", record.fixture.modelIri, record.backend)
            // One member reads the views graph only.
            for (record in scoped) mutate(db, """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
                VALUES (?, ?, ?, ?, ARRAY['views'], ARRAY[]::text[])""", TENANT, record.id, issuer, "scoped-editor")
            db.commit()
        }
    }

    private class CodecDriver(private val entry: Path, private val bundles: Path, private val temporary: Path) {
        fun convert(input: String, from: String, to: String, bundleId: String, pin: String? = null): Artifact {
            val result = invoke(input, from, to, bundleId, pin)
            assertEquals(0, result.exit, result.log)
            val summary = json.readTree(result.log)
            val graphs = summary.required("graphs").properties().associate { (role, iri) -> role to iri.asString() }
            assertEquals(bundleId, summary.required("assetBundle").text("id"))
            return Artifact(checkNotNull(result.output), graphs, summary.required("assetBundle").text("sha256"))
        }

        fun reject(input: String, from: String, bundleId: String, pin: String? = null) {
            val result = invoke(input, from, "trig", bundleId, pin)
            assertEquals(2, result.exit, result.log)
            assertFalse(json.readTree(result.log).required("error").isNull)
            assertEquals(null, result.output, "Invalid input must never write an export")
        }

        private fun invoke(input: String, from: String, to: String, bundleId: String, pin: String?): Invocation {
            val work = Files.createTempDirectory(temporary, "codec-")
            val source = work.resolve("input")
            val target = work.resolve("output")
            val log = work.resolve("result.json")
            Files.writeString(source, input)
            val request = mapOf("input" to source.toString(), "output" to target.toString(), "inputFormat" to from,
                "outputFormat" to to, "bundleId" to bundleId, "bundleDirectory" to bundles.toString(),
                "expectedBundleSha256" to pin, "validate" to true).filterValues { it != null }
            Files.writeString(work.resolve("request.json"), json.writeValueAsString(request))
            val process = ProcessBuilder("node", entry.toString(), "request.json")
                .directory(work.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
            try {
                assertTrue(process.waitFor(45, TimeUnit.SECONDS), "The codec exceeded its time limit")
                return Invocation(process.exitValue(), Files.readString(log).trim(), if (Files.exists(target)) Files.readAllBytes(target) else null)
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }

        private data class Invocation(val exit: Int, val log: String, val output: ByteArray?)
    }

    private data class Fixture(val name: String, val input: String, val format: String, val bundleId: String,
                               val modelIri: String, val modelName: String, val witnesses: Map<String, String>)
    private data class Artifact(val bytes: ByteArray, val graphs: Map<String, String>, val bundleSha: String)
    private data class Published(val id: String, val backend: String, val fixture: Fixture, val artifact: Artifact, val version: String) {
        val versionPath = "/api/v1/tenants/$TENANT/models/$id/versions/$version"
        val rdfPath = "$versionPath/rdf"
        val turtlePath = "$versionPath/turtle"
        val bundlePath = "$versionPath/asset-bundle"
        fun documentPath(sha256: String) = "$bundlePath/documents/$sha256"
    }

    /** A sealed bundle as its directory holds it: the index bytes and each listed document's file by SHA-256. */
    private class SealedBundle(val index: ByteArray, val documents: Map<String, Path>) {
        /**
         * The pin a tool computes from what the platform answers, as the codec computes it from the directory: over
         * the bundle's identifier, index and entries, and not over the bundled set it is loaded beside.
         */
        fun pin(bundleId: String): String {
            val entries = json.readTree(index).required("documents").values()
                .map { "${it.text("iri")}\t${it.text("path")}\t${it.text("sha256")}\n" }.sorted().joinToString("")
            return digest(listOf("linked-archi.model-assets/v2", bundleId, digest(index), entries)
                .joinToString("\n").toByteArray())
        }
    }

    private companion object {
        const val TENANT = "canonical"
        const val BUILT_IN = "la-gram-bundled"
        const val SHOP = "https://example.org/acme/shop/"
        const val SHOP_NAME = "Acme online shop"
        const val ORDERS = "https://example.org/acme/orders/"
        val prefixes = """
            PREFIX arch: <https://meta.linked.archi/core#>
            PREFIX vis: <https://meta.linked.archi/core-vis#>
            PREFIX prov: <http://www.w3.org/ns/prov#>
            PREFIX rdf: <http://www.w3.org/1999/02/22-rdf-syntax-ns#>
            PREFIX skos: <http://www.w3.org/2004/02/skos/core#>
            PREFIX xsd: <http://www.w3.org/2001/XMLSchema#>
        """.trimIndent()
        val shopWitnesses = mapOf(
            "views" to "<${SHOP}node-payments> vis:bounds-x \"440\"^^xsd:double",
            "provenance" to "<${SHOP}shop-fixture-import> a prov:Activity",
        )
        val TURTLE = mapOf("Accept" to "text/turtle")
        val TRIG = mapOf("Accept" to "application/trig")
        val json: JsonMapper = JsonMapper.builder().build()

        fun requiredEnvironment(name: String): String = checkNotNull(System.getenv(name)) { "Set $name using scripts/qualify-hosted-models.py" }

        fun fixturePath(name: String): Path = generateSequence(Path.of("").toAbsolutePath(), Path::getParent)
            .map { it.resolve("contracts/qualification").resolve(name) }.first(Files::isRegularFile)

        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())

        fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }
}
