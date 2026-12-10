package org.linkedarchi.platform.hosted

import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.linkedarchi.platform.editing.CanonicalModelCodec
import org.linkedarchi.platform.editing.PublishedModelStore
import org.linkedarchi.platform.hosted.HostedTestRuntime.db
import org.linkedarchi.platform.hosted.HostedTestRuntime.mutate
import org.linkedarchi.platform.hosted.HostedTestRuntime.origin
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Tag("workspace-oidc")
class HostedWorkspaceOidcIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `signed in Workspace editors publish reviewed models to both hosted stores`() {
        val codecEntry = envPath("LINKED_ARCHI_TEST_MODEL_CODEC")
        val workspace = envPath("LINKED_ARCHI_TEST_WORKSPACE")
        val delivery = System.getenv("LINKED_ARCHI_TEST_WORKSPACE_DELIVERY")?.let {
            json.readTree(Files.readAllBytes(Path.of(it)))
        }
        val hostedJar = System.getenv("LINKED_ARCHI_TEST_HOSTED_JAR")?.let { Path.of(it).toRealPath() }
        require(hostedJar == null || delivery != null) { "The packaged test requires a pinned Workspace archive." }
        val endpoint = HostedRdf4jTestEndpoint(requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_SERVER"),
            requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_REPOSITORY"))
        val gitRoot = temporary.resolve("git")
        val codec = CanonicalModelCodec(codecEntry)
        val seed = Files.readString(shopFixture())
        val models = mapOf(
            "git" to PublishedModelStore.git(gitRoot).use { seed(it, codec, "shop-git", seed) },
            "rdf4j" to PublishedModelStore.rdf4j(endpoint.server, endpoint.repository).use { seed(it, codec, "shop-rdf4j", seed) },
        )
        val kernelAssets = (if (hostedJar == null) workspace else codecEntry.parent.parent)
            .resolve("node_modules/@linked.archi/kernel/assets")
        val hostProperties = if (delivery == null) qualificationHost(workspace) else pinnedHost(kernelAssets, delivery, models)
        val properties = arrayOf("--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.codec=$codecEntry",
            "--linked-archi.models.rdf4j.server=${endpoint.server}", "--linked-archi.models.rdf4j.repository=${endpoint.repository}")
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                val evidence = withHost(hostedJar, postgres, issuer, *properties, *hostProperties) { baseUrl ->
                    db(postgres).use { seedRegistry(it, issuer.issuerUri, models) }
                    runWorkspace(workspace, baseUrl, issuer.enableBrowserControl(), models, delivery)
                }
                assertEquals(models.keys, evidence.propertyNames().toSet())
                withHost(hostedJar, postgres, issuer, *properties) { baseUrl ->
                    HostedTestBrowser(baseUrl).use { viewer ->
                        viewer.login(issuer, "viewer")
                        for ((backend, model) in models) {
                            val published = evidence.required(backend)
                            checkPublication(viewer, model, published)
                            db(postgres).use {
                                checkAudit(it, model, published.text("reviewId"), model.branch, issuer.issuerUri, listOf(
                                    Triple("model.change.submit", "editor", model.version),
                                    Triple("model.review.publish", "curator", published.text("versionId")),
                                ))
                                if (delivery == null) {
                                    val merge = published.required("merge")
                                    checkResolution(viewer, model, merge)
                                    checkAudit(it, model, merge.text("reviewId"), merge.text("targetBranch"), issuer.issuerUri, listOf(
                                        Triple("model.merge.resolve", "editor", merge.text("targetVersion")),
                                        Triple("model.review.publish", "curator", merge.text("versionId")),
                                    ))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun <T> withHost(jar: Path?, postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer,
                             vararg properties: String, run: (URI) -> T): T =
        if (jar == null) start(postgres, issuer, *properties).use { run(origin(it)) }
        else PackagedHostedTestServer.start(jar, postgres, issuer, temporary, *properties).use { run(it.origin) }

    private fun qualificationHost(workspace: Path): Array<String> {
        val staticRoot = temporary.resolve("static")
        val landingPage = staticRoot.resolve("host-test/platform.html")
        Files.createDirectories(landingPage.parent)
        Files.copy(workspace.resolve("host-test/platform.html"), landingPage)
        return arrayOf("--linked-archi.web.after-sign-in=/host-test/platform.html",
            "--spring.web.resources.static-locations=${staticRoot.toUri()}")
    }

    private fun pinnedHost(kernelAssets: Path, delivery: JsonNode, models: Map<String, Seed>): Array<String> {
        val model = models.getValue("git")
        assertTrue(models.values.all { it.assetSha256 == model.assetSha256 })
        val assets = kernelAssets.toRealPath()
        return arrayOf(
            "--linked-archi.web.after-sign-in=/workspace/",
            "--linked-archi.workspace-delivery.archive=${delivery.text("archive")}",
            "--linked-archi.workspace-delivery.sha256=${delivery.text("sha256")}",
            "--linked-archi.workspace-delivery.metamodel-assets=$assets",
            "--linked-archi.workspace-delivery.metamodel-sha256=${model.assetSha256}",
            "--linked-archi.workspace-delivery.tenant-id=$TENANT",
            "--linked-archi.workspace-delivery.model-id=${model.id}",
        )
    }

    private fun seed(store: PublishedModelStore, codec: CanonicalModelCodec, model: String, input: String): Seed {
        val branch = store.provisionNormalized(TENANT, model, input, "trig", codec, "la-gram-bundled")
        val version = branch.getValue("headVersion") as String
        val stored = checkNotNull(store.version(TENANT, model, version))
        val pin = json.valueToTree<JsonNode>(stored.manifest.getValue("assetBundle"))
        return Seed(model, branch.getValue("id") as String, version, stored.trig.toByteArray(), pin.text("sha256"))
    }

    private fun seedRegistry(connection: Connection, issuer: String, models: Map<String, Seed>) {
        connection.autoCommit = false
        mutate(connection, "INSERT INTO tenants (id, name) VALUES (?, ?)", TENANT, "Workspace OIDC qualification")
        mutate(connection, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", TENANT, WORKSPACE, "Architecture")
        val grants = listOf(
            ModelGrant("admin", "administrator", ALL_GRAPHS, ALL_GRAPHS),
            ModelGrant("viewer", "viewer", ALL_GRAPHS, "{}"),
            ModelGrant("editor", "editor", ALL_GRAPHS, ALL_GRAPHS),
            ModelGrant("curator", "curator", ALL_GRAPHS, ALL_GRAPHS),
            ModelGrant("scoped-editor", "editor", "{model,semantic}", "{semantic}"),
            ModelGrant("scoped-curator", "curator", "{semantic}", "{}"),
        )
        for ((subject, role) in grants) {
            mutate(connection, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
            mutate(connection, "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)",
                TENANT, WORKSPACE, issuer, subject, role)
        }
        val insertModel = """
            INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
            VALUES (?, ?, ?, ?, ?, true, true)
        """.trimIndent()
        val insertGrant = """
            INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (?, ?, ?, ?, ?::text[], ?::text[])
        """.trimIndent()
        for ((backend, model) in models) {
            mutate(connection, insertModel, TENANT, model.id, WORKSPACE, MODEL_IRI, backend)
            for ((subject, _, readGraphs, writeGraphs) in grants) {
                mutate(connection, insertGrant, TENANT, model.id, issuer, subject, readGraphs, writeGraphs)
            }
        }
        connection.commit()
    }

    private fun runWorkspace(workspace: Path, baseUrl: URI, control: SyntheticOidcIssuer.BrowserControl,
                             models: Map<String, Seed>, delivery: JsonNode?): JsonNode {
        val fixture = if (delivery == null) workspace.resolve("scripts/verify-hosted-oidc.mjs")
            else platformFile("scripts/verify-hosted-workspace-delivery.mjs")
        check(Files.isRegularFile(fixture)) { "The Workspace browser qualification script is missing" }
        val config = temporary.resolve("workspace-oidc.json")
        val evidence = temporary.resolve("workspace-evidence.json")
        val log = temporary.resolve("workspace-playwright.log")
        val common = mapOf(
            "baseUrl" to baseUrl.toString(),
            "tenantId" to TENANT,
            "issuerControlUrl" to control.url,
            "issuerControlSecret" to control.secret,
            "evidencePath" to evidence.toString(),
        )
        val inputs = if (delivery == null) mapOf(
            "models" to models.mapValues { (_, model) -> model.id },
            "assetBase" to "/pinned/",
            "assetManifestUrl" to "/platform-assets.json",
        ) else mapOf(
            "workspaceRoot" to workspace.toString(),
            "package" to delivery,
            "models" to models.mapValues { (_, model) ->
                mapOf("id" to model.id, "branch" to model.branch, "version" to model.version, "sha256" to digest(model.trig),
                    "assetSha256" to model.assetSha256)
            },
        )
        Files.write(config, json.writeValueAsBytes(common + inputs))
        val process = ProcessBuilder("node", fixture.toString(), config.toString()).directory(workspace.toFile())
            .redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(180, TimeUnit.SECONDS), "Workspace browser qualification timed out")
            assertEquals(0, process.exitValue()) { Files.readString(log).takeLast(10_000) }
            assertTrue(Files.isRegularFile(evidence), "Workspace browser qualification did not write publication evidence")
            return json.readTree(Files.readAllBytes(evidence))
        } finally {
            if (process.isAlive) {
                process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                process.destroyForcibly()
            }
        }
    }

    private fun checkPublication(browser: HostedTestBrowser, model: Seed, evidence: JsonNode) {
        val version = evidence.text("versionId")
        assertNotEquals(model.version, version)
        val head = browser.expect(200, "${model.path}/branches/${model.branch}")
        assertEquals(version, head.text("headVersion"))
        val metadata = browser.expect(200, "${model.path}/versions/$version")
        assertEquals(listOf(model.version), metadata.required("parents").values().map { it.stringValue() })
        val current = browser.expectResponse(200, "${model.path}/versions/$version/rdf", headers = TRIG).body()
        assertEquals(metadata.text("sha256"), digest(current))
        assertNotEquals(digest(model.trig), digest(current))
        val before = browser.expectResponse(200, "${model.path}/versions/${model.version}/rdf", headers = TRIG).body()
        assertArrayEquals(model.trig, before)
    }

    private fun checkResolution(browser: HostedTestBrowser, model: Seed, evidence: JsonNode) {
        val versionId = evidence.text("versionId")
        val sourceVersion = evidence.text("sourceVersion")
        val targetVersion = evidence.text("targetVersion")
        val target = browser.expect(200, "${model.path}/branches/${evidence.text("targetBranch")}")
        val source = browser.expect(200, "${model.path}/branches/${evidence.text("sourceBranch")}")
        assertEquals(versionId, target.text("headVersion"))
        assertEquals(sourceVersion, source.text("headVersion"))
        val metadata = browser.expect(200, "${model.path}/versions/$versionId")
        assertEquals(listOf(targetVersion, sourceVersion), metadata.required("parents").values().map { it.stringValue() })
        val rdf = browser.expectResponse(200, "${model.path}/versions/$versionId/rdf", headers = TRIG).body()
        assertEquals(evidence.text("sha256"), digest(rdf))
        assertEquals(metadata.text("sha256"), digest(rdf))
    }

    private fun checkAudit(db: Connection, model: Seed, reviewId: String, branchId: String, issuer: String,
                           expected: List<Triple<String, String, String>>) {
        db.prepareStatement("""
            SELECT action, actor_issuer, actor_subject, workspace_id, branch_id, version_id
              FROM audit_events WHERE tenant_id = ? AND model_id = ? AND review_id = ? AND outcome = 'succeeded'
             ORDER BY id
        """.trimIndent()).use { statement ->
            statement.setString(1, TENANT)
            statement.setString(2, model.id)
            statement.setString(3, reviewId)
            statement.executeQuery().use { rows ->
                for ((action, subject, version) in expected) {
                    assertTrue(rows.next(), "Missing durable audit receipt for $action by $subject on ${model.id}")
                    assertEquals(action, rows.getString("action"))
                    assertEquals(issuer, rows.getString("actor_issuer"))
                    assertEquals(subject, rows.getString("actor_subject"))
                    assertEquals(WORKSPACE, rows.getString("workspace_id"))
                    assertEquals(branchId, rows.getString("branch_id"))
                    assertEquals(version, rows.getString("version_id"))
                }
                assertTrue(!rows.next(), "Repeated successful audit receipts for one tested publication")
            }
        }
    }

    private data class Seed(val id: String, val branch: String, val version: String, val trig: ByteArray, val assetSha256: String) {
        val path = "/api/v1/tenants/$TENANT/models/$id"
    }

    private data class ModelGrant(val subject: String, val role: String, val readGraphs: String, val writeGraphs: String)

    private companion object {
        const val TENANT = "workspace-oidc"
        const val WORKSPACE = "architecture"
        const val MODEL_IRI = "https://example.org/acme/shop/model"
        const val ALL_GRAPHS = "{model,semantic,views,provenance}"
        val TRIG = mapOf("Accept" to "application/trig")
        val json: JsonMapper = JsonMapper.builder().build()

        fun requiredEnvironment(name: String): String = checkNotNull(System.getenv(name)) { "Set $name using make qualify-workspace-oidc" }
        fun envPath(name: String): Path = Path.of(requiredEnvironment(name)).toRealPath()
        fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())
        fun shopFixture(): Path = platformFile("contracts/qualification/branch-interop/shop.trig")
        fun platformFile(relative: String): Path = generateSequence(Path.of("").toAbsolutePath(), Path::getParent)
            .map { it.resolve(relative) }.first(Files::isRegularFile)
    }
}
