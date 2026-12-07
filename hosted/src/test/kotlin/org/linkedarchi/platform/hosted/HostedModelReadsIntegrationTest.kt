package org.linkedarchi.platform.hosted

import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.time.Duration
import java.util.HexFormat
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.linkedarchi.platform.editing.PublishedModelStore
import org.linkedarchi.platform.hosted.HostedTestRuntime.browser
import org.linkedarchi.platform.hosted.HostedTestRuntime.db
import org.linkedarchi.platform.hosted.HostedTestRuntime.mutate
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Tag("hosted-models")
class HostedModelReadsIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `hosted reads authorize model versions and export exact pinned TriG from both stores`() {
        val cli = Path.of(requiredEnvironment("LA_GRAM_GIT_CLI")).toRealPath()
        val rdf4j = Rdf4jEndpoint(requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_SERVER"),
            requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_REPOSITORY"))
        val artifact = fixtureBytes()
        assertEquals("3665053e23d8e054bf3383be267e6937900aa93159890f7b15839355c100a81c", digest(artifact))
        val gitRoot = temporary.resolve("git-models")
        val models = initializeStores(gitRoot, rdf4j, cli, artifact.decodeToString())
        val gitProperty = "--linked-archi.models.git-root=$gitRoot"

        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                val properties = arrayOf(gitProperty, "--linked-archi.models.rdf4j.server=${rdf4j.server}",
                    "--linked-archi.models.rdf4j.repository=${rdf4j.repository}")
                val initial = start(postgres, issuer, *properties).use { app ->
                    db(postgres).use { seed(it, issuer.issuerUri, models) }
                    exercise(app, postgres, issuer, models, artifact)
                }
                assertRdf4jContexts(rdf4j, initial.getValue("rdf4j"))

                start(postgres, issuer, *properties).use { app ->
                    browser(app).use { admin ->
                        admin.login(issuer, "admin")
                        for (model in models.filter { it.workspace == "architecture" && it.tenant == "test" }) {
                            checkVersion(admin, model, artifact)
                            assertEquals(initial.getValue(model.backend), admin.expect(200, model.storagePath))
                        }
                    }
                    browser(app).use { viewer ->
                        viewer.login(issuer, "viewer")
                        for (model in models.filter { it.tenant == "test" }) assertInvisible(viewer, model)
                    }
                }

                start(postgres, issuer, gitProperty).use { app ->
                    browser(app).use { admin ->
                        admin.login(issuer, "admin")
                        val git = models.single { it.id == "shop-git" && it.tenant == "test" }
                        val missing = models.single { it.id == "shop-rdf4j" }
                        checkVersion(admin, git, artifact)
                        admin.expect(503, missing.branchesPath)
                        admin.expect(503, missing.versionPath)
                        admin.expectResponse(503, missing.rdfPath, headers = TRIG)
                        admin.expect(503, missing.storagePath)
                    }
                }
            }
        }
    }

    private fun exercise(
        app: ConfigurableApplicationContext, postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer,
        models: List<RegisteredShop>, artifact: ByteArray,
    ): Map<String, JsonNode> {
        val visible = models.filter { it.workspace == "architecture" && it.tenant == "test" }
        val hidden = models - visible.toSet()
        browser(app).use { anonymous ->
            anonymous.expect(401, modelsPath("test", "architecture"))
            for (model in visible) {
                anonymous.expectResponse(401, model.rdfPath, headers = TRIG + mapOf(
                    "Authorization" to "Bearer qualification-is-not-a-session", "X-Forwarded-User" to "admin",
                ))
                anonymous.expect(401, model.storagePath)
            }
        }
        browser(app).use { outsider ->
            outsider.login(issuer, "outsider")
            outsider.expect(404, modelsPath("test", "architecture"))
            for (model in visible) assertInvisible(outsider, model)
            checkVersion(outsider, models.single { it.tenant == "other" }, artifact)
        }

        return browser(app).use { viewer ->
            viewer.login(issuer, "viewer")
            checkListing(viewer, "test", "architecture", visible.map { it.id })
            viewer.expect(404, modelsPath("test", "restricted"))
            for (model in hidden) assertInvisible(viewer, model)
            for (model in visible) {
                checkVersion(viewer, model, artifact)
                viewer.expect(403, model.storagePath)
                viewer.expect(404, "${model.branchesPath}/unknown-branch")
                viewer.expect(404, "${model.versionsPath}/not.valid")
            }
            val manifests = browser(app).use { admin ->
                admin.login(issuer, "admin")
                val result = visible.associate { model ->
                    checkVersion(admin, model, artifact)
                    model.backend to checkStorageManifest(admin, model, artifact)
                }
                assertBindingMismatch(admin, postgres, visible.single { it.backend == "git" })
                db(postgres).use { connection ->
                    mutate(connection, "DELETE FROM workspace_memberships WHERE tenant_id = ? AND workspace_id = ? AND issuer = ? AND subject = ?",
                        "test", "architecture", issuer.issuerUri, "viewer")
                }
                assertEquals("viewer", viewer.expect(200, "/api/v1/session").text("subject"))
                viewer.expect(404, modelsPath("test", "architecture"))
                for (model in visible) {
                    assertInvisible(viewer, model)
                    assertEquals(result.getValue(model.backend), checkStorageManifest(admin, model, artifact))
                }
                result
            }
            val digests = { manifest: JsonNode -> manifest.required("graphs").values().associate { it.text("role") to it.text("sha256") } }
            assertEquals(digests(manifests.getValue("git")), digests(manifests.getValue("rdf4j")))
            manifests
        }
    }

    private fun initializeStores(gitRoot: Path, rdf4j: Rdf4jEndpoint, cli: Path, trig: String): List<RegisteredShop> {
        val git = PublishedModelStore.git(gitRoot).use { store ->
            listOf(
                store.seed("test", "architecture", "shop-git", "git", trig, cli),
                store.seed("test", "restricted", "hidden-shop", "git", trig, cli),
                store.seed("other", "architecture", "shop-git", "git", trig, cli),
            )
        }
        val materialized = PublishedModelStore.rdf4j(rdf4j.server, rdf4j.repository).use { store ->
            store.seed("test", "architecture", "shop-rdf4j", "rdf4j", trig, cli)
        }
        return git + materialized
    }

    private fun PublishedModelStore.seed(tenant: String, workspace: String, id: String, backend: String, trig: String, cli: Path): RegisteredShop {
        val branch = provisionCanonicalTriG(tenant, id, MODEL_IRI, trig, cli)
        return RegisteredShop(tenant, workspace, id, backend, branch.getValue("id") as String, branch.getValue("headVersion") as String)
    }

    private fun seed(db: Connection, issuer: String, models: List<RegisteredShop>) {
        db.autoCommit = false
        val tenant = "INSERT INTO tenants (id, name) VALUES (?, ?)"
        mutate(db, tenant, "test", "Test organization")
        mutate(db, tenant, "other", "Other organization")
        val workspace = "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)"
        mutate(db, workspace, "test", "architecture", "Architecture")
        mutate(db, workspace, "test", "restricted", "Restricted")
        mutate(db, workspace, "other", "architecture", "Other architecture")
        for (person in listOf("viewer", "admin", "outsider")) {
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, person)
        }
        val membership = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
        mutate(db, membership, "test", "architecture", issuer, "viewer", "viewer")
        mutate(db, membership, "test", "architecture", issuer, "admin", "administrator")
        mutate(db, membership, "test", "restricted", issuer, "admin", "administrator")
        mutate(db, membership, "other", "architecture", issuer, "outsider", "viewer")
        val binding = "INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend) VALUES (?, ?, ?, ?, ?)"
        for (model in models) mutate(db, binding, model.tenant, model.id, model.workspace, MODEL_IRI, model.backend)
        db.commit()
    }

    private fun checkListing(browser: HostedTestBrowser, tenant: String, workspace: String, expectedIds: List<String>) {
        val listing = browser.expect(200, modelsPath(tenant, workspace)).required("models")
        assertTrue(listing.isArray)
        assertEquals(expectedIds.sorted(), listing.values().map { it.text("id") }.sorted())
        for (model in listing.values()) {
            assertEquals(workspace, model.text("workspaceId"))
            assertEquals(MODEL_IRI, model.text("modelIri"))
        }
    }

    private fun assertInvisible(browser: HostedTestBrowser, model: RegisteredShop) {
        browser.expect(404, model.branchesPath)
        browser.expect(404, model.branchPath)
        browser.expect(404, model.versionPath)
        browser.expectResponse(404, model.rdfPath, headers = TRIG)
        browser.expect(404, model.storagePath)
    }

    private fun assertBindingMismatch(admin: HostedTestBrowser, postgres: PostgreSQLContainer, model: RegisteredShop) {
        val update = "UPDATE hosted_model_bindings SET model_iri = ? WHERE tenant_id = ? AND model_id = ?"
        db(postgres).use { mutate(it, update, "${SHOP}different-model", model.tenant, model.id) }
        try {
            admin.expect(503, model.versionPath)
            admin.expectResponse(503, model.rdfPath, headers = TRIG)
        } finally {
            db(postgres).use { mutate(it, update, MODEL_IRI, model.tenant, model.id) }
        }
    }

    private fun checkVersion(browser: HostedTestBrowser, model: RegisteredShop, artifact: ByteArray) {
        val branches = browser.expect(200, model.branchesPath).required("branches")
        assertEquals(1, branches.size())
        val main = browser.expect(200, model.branchPath)
        assertEquals(branches.required(0), main)
        assertEquals(model.id, main.text("modelId"))
        assertEquals(model.branch, main.text("id"))
        assertEquals("main", main.text("name"))
        assertEquals(model.version, main.text("headVersion"))
        val version = browser.expect(200, model.versionPath)
        assertEquals(model.id, version.text("modelId"))
        assertEquals(model.version, version.text("id"))
        assertEquals(MODEL_IRI, version.text("modelIri"))
        assertEquals(0, version.required("parents").size())
        assertTrue(version.required("complete").asBoolean())
        assertEquals(digest(artifact), version.text("sha256"))
        checkPin(version)
        assertFalse(version.has("backend"))
        val graphs = version.required("graphs").values()
        assertEquals(4, graphs.size)
        assertEquals(ROLES, graphs.map { it.text("role") }.toSet())
        for (graph in graphs) {
            assertEquals("${SHOP}graph/${graph.text("role")}", graph.text("iri"))
            assertFalse(graph.has("context"))
        }
        val rdf = browser.expectResponse(200, model.rdfPath, headers = TRIG)
        assertEquals("application/trig", rdf.headers().firstValue("Content-Type").orElseThrow().substringBefore(';'))
        assertArrayEquals(artifact, rdf.body(), "The archived RDF bytes must round trip unchanged")
    }

    private fun checkStorageManifest(browser: HostedTestBrowser, model: RegisteredShop, artifact: ByteArray): JsonNode {
        val manifest = browser.expect(200, model.storagePath)
        assertEquals("linked-archi.model-version-manifest/v1", manifest.text("schemaVersion"))
        assertEquals(model.backend, manifest.text("backend"))
        assertEquals(model.id, manifest.text("modelId"))
        assertEquals(MODEL_IRI, manifest.text("modelIri"))
        assertEquals(model.version, manifest.text("versionId"))
        assertEquals(digest(artifact), manifest.text("rdfSha256"))
        checkPin(manifest)
        val graphs = manifest.required("graphs").values()
        assertEquals(4, graphs.size)
        assertEquals(ROLES, graphs.map { it.text("role") }.toSet())
        for (graph in graphs) {
            assertEquals("${SHOP}graph/${graph.text("role")}", graph.text("logicalIri"))
            assertTrue(graph.text("sha256").matches(Regex("[0-9a-f]{64}")))
            if (model.backend == "git") assertFalse(graph.has("context"))
            else assertTrue(URI(graph.text("context")).isAbsolute)
        }
        if (model.backend == "rdf4j") assertEquals(4, graphs.map { it.text("context") }.toSet().size)
        return manifest
    }

    private fun assertRdf4jContexts(rdf4j: Rdf4jEndpoint, manifest: JsonNode) {
        val sampleByRole = mapOf(
            "model" to "<$MODEL_IRI> a <https://meta.linked.archi/core#Model>",
            "semantic" to "<${SHOP}card-payment-serves-web-shop> <http://www.w3.org/1999/02/22-rdf-syntax-ns#reifies> " +
                "<<( <${SHOP}card-payment> <https://meta.linked.archi/archimate4/onto#serves> <${SHOP}web-shop> )>>",
            "views" to "<${SHOP}node-payments> <https://meta.linked.archi/core-vis#bounds-x> \"440\"^^<http://www.w3.org/2001/XMLSchema#double>",
            "provenance" to "<${SHOP}shop-fixture-import> a <http://www.w3.org/ns/prov#Activity>",
        )
        HttpClient.newHttpClient().use { client ->
            for (graph in manifest.required("graphs").values()) {
                val logical = graph.text("logicalIri")
                val context = graph.text("context")
                assertFalse(context == logical)
                assertTrue(rdf4j.ask(client, "ASK { GRAPH <$context> { ${sampleByRole.getValue(graph.text("role"))} } }"))
                assertFalse(rdf4j.ask(client, "ASK { GRAPH <$logical> { ?s ?p ?o } }"))
            }
        }
    }

    private data class Rdf4jEndpoint(val server: String, val repository: String) {
        init {
            require(URI(server).host == "127.0.0.1" && repository.matches(Regex("[A-Za-z0-9_-]+"))) {
                "Pass the disposable RDF4J instance started by qualify-hosted-models.py"
            }
        }

        fun ask(client: HttpClient, query: String): Boolean {
            val endpoint = URI("${server.trimEnd('/')}/repositories/$repository?query=${URLEncoder.encode(query, UTF_8)}")
            val request = HttpRequest.newBuilder(endpoint).timeout(Duration.ofSeconds(15))
                .header("Accept", "application/sparql-results+json").GET().build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            assertEquals(200, response.statusCode(), response.body())
            return JSON.readTree(response.body()).required("boolean").asBoolean()
        }
    }

    private data class RegisteredShop(
        val tenant: String, val workspace: String, val id: String, val backend: String, val branch: String, val version: String,
    ) {
        private val modelPath = "/api/v1/tenants/$tenant/models/$id"
        val branchesPath = "$modelPath/branches"
        val branchPath = "$branchesPath/$branch"
        val versionsPath = "$modelPath/versions"
        val versionPath = "$versionsPath/$version"
        val rdfPath = "$versionPath/rdf"
        val storagePath = "$versionPath/storage-manifest"
    }

    private companion object {
        const val SHOP = "https://example.org/acme/shop/"
        const val MODEL_IRI = "${SHOP}model"
        val ROLES = setOf("model", "semantic", "views", "provenance")
        val TRIG = mapOf("Accept" to "application/trig")
        val JSON: JsonMapper = JsonMapper.builder().build()

        fun modelsPath(tenant: String, workspace: String): String = "/api/v1/tenants/$tenant/workspaces/$workspace/models"

        fun requiredEnvironment(name: String): String = checkNotNull(System.getenv(name)) {
            "Set $name using scripts/qualify-hosted-models.py"
        }

        fun fixtureBytes(): ByteArray {
            val name = Path.of("contracts", "qualification", "branch-interop", "shop.trig")
            val fixture = generateSequence(Path.of("").toAbsolutePath(), Path::getParent).map { it.resolve(name) }
                .first { Files.isRegularFile(it) }
            return Files.readAllBytes(fixture)
        }

        fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())

        fun checkPin(version: JsonNode) {
            val pin = version.required("assetBundle")
            assertEquals("la-gram-bundled", pin.text("id"))
            assertEquals("5bfcc619375bf871a1c9c29c2a6e0181b34d359b76dc91cc669af3bc1d4a2062", pin.text("sha256"))
        }
    }
}
