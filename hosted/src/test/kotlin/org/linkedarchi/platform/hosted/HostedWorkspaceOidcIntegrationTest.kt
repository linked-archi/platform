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
import org.junit.jupiter.api.Assertions.assertFalse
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
        // With a Studio fixture, the delivery run also opens a model that pins the fixture's metamodel bundle.
        val studio = System.getenv("LINKED_ARCHI_TEST_STUDIO_FIXTURE")?.let { Path.of(it).toRealPath() }
        require(studio == null || delivery != null) { "The extension run requires a pinned Workspace archive." }
        val bundles = studio?.resolve("bundles")
        val authored = studio?.let { json.readTree(Files.readAllBytes(it.resolve("studio-qualification.json"))) }
        // The fixture's second set is generated under the address this installation has for this workspace's sets:
        // an administrator publishes it in Administration.
        val publication = authored?.required("publication")?.also {
            check(it.text("tenant") == TENANT && it.text("workspace") == WORKSPACE) { "The fixture's published set is for another workspace" }
        }
        val endpoint = HostedRdf4jTestEndpoint(requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_SERVER"),
            requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_REPOSITORY"))
        val gitRoot = temporary.resolve("git")
        val codec = CanonicalModelCodec(codecEntry, bundles)
        val seed = Files.readString(shopFixture())
        val stores = mapOf<String, () -> PublishedModelStore>(
            "git" to { PublishedModelStore.git(gitRoot) },
            "rdf4j" to { PublishedModelStore.rdf4j(endpoint.server, endpoint.repository) },
        )
        val models = stores.mapValues { (backend, open) -> open().use { seed(it, codec, backend, "shop-$backend", seed) } }
        val extensions = if (studio == null || authored == null) emptyMap() else {
            val input = Files.readString(studio.resolve("studio-shop.trig"))
            stores.mapValues { (backend, open) ->
                open().use { seed(it, codec, backend, "studio-$backend", input, authored.text("bundleId")) }
            }
        }
        // A model of each store on the bundled assets, changed by nothing else in the run: an administrator puts
        // it on the set once the set is published.
        val adopting = if (publication == null) emptyMap() else
            stores.mapValues { (backend, open) -> open().use { seed(it, codec, backend, "adopting-$backend", seed) } }
        // A model as an operator imports it: editing is off, and every member can open it. An administrator turns editing on
        // in the delivery run (PD-30).
        val imported = if (publication == null) null else
            // The identifier sorts after the others, because an accepted invitation opens the first model that the
            // account can read, and the invitation's check expects another model there.
            stores.getValue("git")().use { seed(it, codec, "git", "unedited-git", seed) }
        // A model in a workspace of its own, for the delivery run: the editor opens it from the list of models (PD-27).
        val orders = if (delivery == null) null else stores.getValue("rdf4j")().use {
            seed(it, codec, "rdf4j", "orders-rdf4j", Files.readString(ordersFixture()), format = "turtle")
        }
        val kernelAssets = (if (hostedJar == null) workspace else codecEntry.parent.parent)
            .resolve("node_modules/@linked.archi/kernel/assets")
        val hostProperties = if (delivery == null) qualificationHost(workspace) else pinnedHost(kernelAssets, delivery, models)
        val properties = arrayOf("--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.codec=$codecEntry",
            "--linked-archi.models.rdf4j.server=${endpoint.server}", "--linked-archi.models.rdf4j.repository=${endpoint.repository}",
            *listOfNotNull(bundles?.let { "--linked-archi.models.bundle-directory=$it" },
                publication?.let { "--linked-archi.web.public-origin=${it.text("origin")}" }).toTypedArray())
        postgres().use { postgres ->
            postgres.start()
            // The delivery run signs out in the browser, so its issuer keeps a session for each browser and ends it on
            // request, as a provider does. The other runs sign every account in once and need no session there.
            val sessions = if (delivery == null) SyntheticOidcIssuer.Sessions.NONE else SyntheticOidcIssuer.Sessions.ENDED_ON_REQUEST
            SyntheticOidcIssuer(sessions).use { issuer ->
                val evidence = withHost(hostedJar, postgres, issuer, *properties, *hostProperties) { baseUrl ->
                    db(postgres).use { seedRegistry(it, issuer.issuerUri, models.values + extensions.values + adopting.values, orders, imported) }
                    runWorkspace(workspace, baseUrl, issuer.enableBrowserControl(), models, delivery, extensions, authored,
                        studio?.resolve("published"), adopting, orders, imported)
                }
                assertEquals(models.keys + if (publication == null) emptySet()
                    else setOf("metamodelSet", "metamodelRevision", "metamodelStudio", "addition", "management"), evidence.propertyNames().toSet())
                withHost(hostedJar, postgres, issuer, *properties) { baseUrl ->
                    HostedTestBrowser(baseUrl).use { viewer ->
                        viewer.login(issuer, "viewer")
                        if (publication != null) {
                            val revisions = listOf("metamodelSet", "metamodelRevision").map(evidence::required)
                            // Made in the Metamodel Studio's page: the set's third revision, and a new extension (PD-21).
                            val made = evidence.required("metamodelStudio").let { listOf(it.required("revision"), it.required("extension")) }
                            checkMetamodelSet(viewer, baseUrl, revisions, made, publication, studio)
                            db(postgres).use { checkMetamodelSetAudit(it, revisions, made, publication) }
                        }
                        for ((backend, model) in models) {
                            val published = evidence.required(backend)
                            checkPublication(viewer, model, published)
                            if (published.has("draftTools")) checkDraftTools(viewer, model, published)
                            db(postgres).use {
                                checkAudit(it, model, published.text("reviewId"), model.branch, issuer.issuerUri, listOf(
                                    Triple("model.change.submit", "editor", model.version),
                                    Triple("model.review.publish", "curator", published.text("versionId")),
                                ))
                                if (published.has("invitation")) checkInvitation(it, published.required("invitation"))
                                if (published.has("servicePrincipal")) checkServicePrincipal(it, published.required("servicePrincipal"))
                                // The delivery run that uses the draft tools shares a report definition too.
                                if (delivery != null && published.has("draftTools"))
                                    checkSharedReport(it, model, published.required("sharedReport"))
                                extensions[backend]?.let { extension ->
                                    val edited = published.required("extension")
                                    checkExtension(viewer, extension, edited, checkNotNull(authored))
                                    checkAudit(it, extension, edited.text("reviewId"), extension.branch, issuer.issuerUri, listOf(
                                        Triple("model.change.submit", "editor", extension.version),
                                        Triple("model.review.publish", "curator", edited.text("versionId")),
                                    ))
                                }
                                adopting[backend]?.let { adopted ->
                                    val adoption = published.required("adoption")
                                    val set = evidence.required("metamodelSet")
                                    checkAdoption(viewer, adopted, adoption, set, checkNotNull(publication))
                                    checkAudit(it, adopted, adoption.text("reviewId"), adopted.branch, issuer.issuerUri, listOf(
                                        Triple("model.change.submit", "admin", adopted.version),
                                        Triple("model.review.publish", "curator", adoption.text("versionId")),
                                    ))
                                    val element = adoption.required("element")
                                    checkAudit(it, adopted, element.text("reviewId"), adopted.branch, issuer.issuerUri, listOf(
                                        Triple("model.change.submit", "admin", adoption.text("versionId")),
                                        Triple("model.review.publish", "curator", element.text("versionId")),
                                    ))
                                    // The adoption names the set in its records. The change after it adopts nothing.
                                    checkAdoptionAudit(it, adopted, adoption.text("reviewId"), set.text("id"))
                                    checkAdoptionAudit(it, adopted, element.text("reviewId"), null)
                                    // The move names the revision it puts the model on.
                                    val move = published.required("move")
                                    val revision = evidence.required("metamodelRevision")
                                    checkMove(viewer, adopted, move, element.text("versionId"), revision)
                                    checkAudit(it, adopted, move.text("reviewId"), adopted.branch, issuer.issuerUri, listOf(
                                        Triple("model.change.submit", "admin", element.text("versionId")),
                                        Triple("model.review.publish", "curator", move.text("versionId")),
                                    ))
                                    checkAdoptionAudit(it, adopted, move.text("reviewId"), revision.text("id"))
                                }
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

    private fun seed(store: PublishedModelStore, codec: CanonicalModelCodec, backend: String, model: String, input: String,
                     bundle: String = "la-gram-bundled", format: String = "trig"): Seed {
        val branch = store.provisionNormalized(TENANT, model, input, format, codec, bundle)
        val version = branch.getValue("headVersion") as String
        val stored = checkNotNull(store.version(TENANT, model, version))
        val pin = json.valueToTree<JsonNode>(stored.manifest.getValue("assetBundle"))
        assertEquals(bundle, pin.text("id"))
        return Seed(model, branch.getValue("id") as String, version, stored.trig.toByteArray(), pin.text("sha256"), backend)
    }

    /** Registers [models] in one workspace with an account of each role, and [orders] in a second one with the editor alone. */
    private fun seedRegistry(connection: Connection, issuer: String, models: Collection<Seed>, orders: Seed?,
                             imported: Seed? = null) {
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
        val insertMember = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
        for ((subject, role) in grants) {
            mutate(connection, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
            mutate(connection, insertMember, TENANT, WORKSPACE, issuer, subject, role)
        }
        val insertModel = """
            INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
            VALUES (?, ?, ?, ?, ?, true, true)
        """.trimIndent()
        val insertGrant = """
            INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (?, ?, ?, ?, ?::text[], ?::text[])
        """.trimIndent()
        for (model in models) {
            mutate(connection, insertModel, TENANT, model.id, WORKSPACE, MODEL_IRI, model.backend)
            for ((subject, _, readGraphs, writeGraphs) in grants) {
                mutate(connection, insertGrant, TENANT, model.id, issuer, subject, readGraphs, writeGraphs)
            }
        }
        if (imported != null) mutate(connection, insertModel.replace("true, true", "false, false"),
            TENANT, imported.id, WORKSPACE, MODEL_IRI, imported.backend)
        if (orders != null) {
            mutate(connection, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", TENANT, "orders", ORDERS_WORKSPACE)
            mutate(connection, insertMember, TENANT, "orders", issuer, "editor", "editor")
            mutate(connection, insertModel, TENANT, orders.id, "orders", ORDERS_IRI, orders.backend)
            mutate(connection, insertGrant, TENANT, orders.id, issuer, "editor", ALL_GRAPHS, ALL_GRAPHS)
        }
        connection.commit()
    }

    private fun runWorkspace(workspace: Path, baseUrl: URI, control: SyntheticOidcIssuer.BrowserControl,
                             models: Map<String, Seed>, delivery: JsonNode?, extensions: Map<String, Seed> = emptyMap(),
                             authored: JsonNode? = null, published: Path? = null, adopting: Map<String, Seed> = emptyMap(),
                             orders: Seed? = null, imported: Seed? = null): JsonNode {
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
            "models" to models.mapValues { (_, model) -> model.input() },
            // The model of the second workspace, with one of its elements, as the fixture names them in English.
            "otherWorkspaceModel" to mapOf("id" to checkNotNull(orders).id, "workspace" to ORDERS_WORKSPACE,
                "name" to "Acme orders (ArchiMate 3.2)", "element" to "Order component"),
        ) + if (authored == null) emptyMap() else mapOf("extension" to mapOf(
            "bundleId" to authored.text("bundleId"), "fieldIri" to authored.text("fieldIri"),
            "models" to extensions.mapValues { (_, model) -> model.input() },
            // The files an administrator chooses in Administration, and what the fixture says they are.
            "publication" to authored.required("publication"), "publishedDirectory" to checkNotNull(published).toString(),
            // The models that take the published set, one of each store.
            "adopting" to adopting.mapValues { (_, model) -> model.input() },
            "imported" to checkNotNull(imported).input(),
        ))
        Files.write(config, json.writeValueAsBytes(common + inputs))
        val process = ProcessBuilder("node", fixture.toString(), config.toString()).directory(workspace.toFile())
            .redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            // The test has taken up to 179 s without the Studio fixture and 428 s with it. The Gradle task has more time
            // than the browser, so that this message is the one that shows (hosted/build.gradle.kts).
            assertTrue(process.waitFor(if (authored == null) 420 else 600, TimeUnit.SECONDS), "Workspace browser qualification timed out")
            assertEquals(0, process.exitValue()) { Files.readString(log).takeLast(10_000) }
            Files.readAllLines(log).filter { it.startsWith("PASS ") }.forEach(::println)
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

    /**
     * The reviewed spreadsheet import and the diagram made in Workspace are in the published version, read after
     * the restart: the names they add, and none of the names the import replaced (E3, hosted W06 and W07).
     */
    private fun checkDraftTools(browser: HostedTestBrowser, model: Seed, evidence: JsonNode) {
        val tools = evidence.required("draftTools")
        val published = browser.expectResponse(200, "${model.path}/versions/${evidence.text("versionId")}/rdf", headers = TRIG)
            .body().decodeToString()
        val seed = model.trig.decodeToString()
        val literals = { key: String -> tools.required(key).values().map { "\"${it.stringValue()}\"" } }
        assertTrue(literals("added").size == 3 && literals("replaced").size == 2)
        for (literal in literals("added")) {
            assertTrue(published.contains(literal), literal)
            assertFalse(seed.contains(literal), literal)
        }
        for (literal in literals("replaced")) {
            assertTrue(seed.contains(literal), literal)
            assertFalse(published.contains("$literal@en"), literal)
        }
        assertTrue(tools.text("view").startsWith(MODEL_IRI.substringBeforeLast('/') + "/"))
    }

    /**
     * The field of the authored extension that Workspace edited is in the published version, read after the
     * restart, and the version still pins the bundle the model was stored with (E3, hosted W08 step 1).
     */
    private fun checkExtension(browser: HostedTestBrowser, model: Seed, evidence: JsonNode, authored: JsonNode) {
        val version = evidence.text("versionId")
        assertEquals(version, browser.expect(200, "${model.path}/branches/${model.branch}").text("headVersion"))
        val metadata = browser.expect(200, "${model.path}/versions/$version")
        assertEquals(listOf(model.version), metadata.required("parents").values().map { it.stringValue() })
        assertEquals(mapOf("id" to authored.text("bundleId"), "sha256" to model.assetSha256),
            metadata.required("assetBundle").properties().associate { (key, value) -> key to value.stringValue() })
        // The fixture gives the field the only "Standard" of the model, whatever prefix the stored RDF writes it with.
        val field = authored.text("fieldIri").substringAfterLast('#')
        val published = browser.expectResponse(200, "${model.path}/versions/$version/rdf", headers = TRIG).body().decodeToString()
        val value = evidence.text("value")
        val seed = model.trig.decodeToString()
        assertTrue(seed.contains(field) && seed.contains("\"Standard\"") && !seed.contains("\"$value\""))
        assertTrue(published.contains(field) && published.contains("\"$value\""), "The published version has the edited field")
        assertFalse(published.contains("\"Standard\""), "The published version no longer has the seed's value")
        // The bundle is answered for the new version as for the seed: both pin the same one.
        assertArrayEquals(browser.expectResponse(200, "${model.path}/versions/${model.version}/asset-bundle").body(),
            browser.expectResponse(200, "${model.path}/versions/$version/asset-bundle").body())
    }

    /**
     * The set an administrator published in Administration, and its next revision, are the workspace's after the
     * restart: listed for a member who only reads, each with the fixture's files under the IRIs Workspace named
     * them by. So are the sets made in the Metamodel Studio's page, `made`, as the run published them. Anyone reads
     * the latest revision at a document's address, and each revision at the version IRIs of its documents (E3,
     * hosted W08 steps 2a and 2d, PD-21).
     */
    private fun checkMetamodelSet(browser: HostedTestBrowser, baseUrl: URI, evidence: List<JsonNode>, made: List<JsonNode>,
                                  publication: JsonNode, studio: Path) {
        val listed = browser.expect(200, "/api/v1/tenants/$TENANT/workspaces/$WORKSPACE/asset-bundles")
        assertFalse(listed.required("publish").asBoolean())
        assertFalse(listed.required("check").asBoolean())
        val bundles = listed.required("bundles").values().toList()
        val folders = listOf(studio.resolve("published"), studio.resolve(publication.required("revisions").text("later")))
        assertEquals(evidence.size + made.size, bundles.size)
        val revisions = evidence.zip(bundles).zip(folders).mapIndexed { index, (pair, files) ->
            val (published, bundle) = pair
            val id = published.text("id")
            assertEquals(mapOf("id" to id, "sha256" to published.text("sha256"), "namespace" to publication.text("namespace"),
                "revision" to "${index + 1}"), listOf("id", "sha256", "namespace", "revision").associateWith { bundle.path(it).asString() })
            // Workspace names a document as the kernel does for a set of files: by its IRI without a local name.
            val sent = publication.required("documents").values().map { document ->
                val name = document.text("name")
                Triple(document.text("iri").substringBefore('#') + "#", name, Files.readAllBytes(files.resolve(name)))
            }
            assertEquals(sent.map { (iri, name, bytes) -> listOf(iri, "$id/$name", digest(bytes)) }.toSet(),
                bundle.required("documents").values().map { listOf(it.text("iri"), it.text("path"), it.text("sha256")) }.toSet())
            assertEquals(digest(sent.map { (iri, name, bytes) -> "$iri\t$name\t${digest(bytes)}\n" }.sorted().joinToString("").toByteArray()), id)
            assertEquals(listOf(listOf(publication.text("manifestIri"), "Service operations Metamodel", "1.0")),
                bundle.required("metamodels").values().map { listOf(it.text("iri"), it.text("name"), it.text("version")) })
            sent
        }
        val documents = { set: JsonNode -> set.required("documents").values().map { listOf(it.text("iri"), it.text("path"), it.text("sha256")) } }
        for (set in made) {
            val bundle = bundles.single { it.text("id") == set.text("id") }
            val fields = listOf("id", "sha256", "namespace", "revision")
            assertEquals(fields.associateWith { set.path(it).asString() }, fields.associateWith { bundle.path(it).asString() })
            assertEquals(documents(set).toSet(), documents(bundle).toSet())
            assertEquals(set.required("metamodels"), bundle.required("metamodels"))
            // The identifier covers each document's IRI, file name and SHA-256, as for files chosen in Administration.
            assertEquals(digest(documents(set).map { (iri, path, sha256) -> "$iri\t${path.substringAfter('/')}\t$sha256\n" }
                .sorted().joinToString("").toByteArray()), set.text("id"))
        }
        // The studio's revision of the set has the documents of the revision before it.
        assertEquals(revisions.last().map { (iri, _, _) -> iri }.toSet(), documents(made.first()).map { it[0] }.toSet())
        HostedTestBrowser(baseUrl).use { anonymous ->
            val turtle = mapOf("Accept" to "text/turtle")
            // The latest revision at each address is what the studio made.
            val latest = made.flatMap(documents).map { (iri, _, sha256) ->
                val response = anonymous.expectResponse(200, URI(iri).path, headers = turtle)
                assertEquals(sha256, digest(response.body()), iri)
                assertEquals("*", response.headers().firstValue("Access-Control-Allow-Origin").orElse(null))
                response.body()
            }
            // A document that declares a version is answered at its version IRI too, in the revision that has it.
            val version = { bytes: ByteArray ->
                VERSION_IRI.find(bytes.decodeToString())?.groupValues?.get(1)?.removeSuffix("#")?.let { it to bytes }
            }
            val versioned = revisions.flatten().mapNotNull { (_, _, bytes) -> version(bytes) }
            assertEquals(8, versioned.size)
            val versionedInStudio = latest.mapNotNull(version)
            assertEquals(4, versionedInStudio.count { (url, _) -> url.endsWith("/1.1.1") })
            for ((url, bytes) in versioned + versionedInStudio)
                assertArrayEquals(bytes, anonymous.expectResponse(200, URI(url).path, headers = turtle).body(), url)
            anonymous.expect(401, "/api/v1/tenants/$TENANT/workspaces/$WORKSPACE/asset-bundles")
        }
    }

    /**
     * The model an administrator put on the published set, read after the restart. The version the curator
     * published for the adoption pins the set and declares its metamodel; the version before it keeps the bundled
     * assets, and the bundle answered for the new version is the set as its workspace keeps it. The head is the
     * change made after it, on the same pin: an element of the type the set adds, with the field the set requires
     * (E3, hosted W08 step 2c).
     */
    private fun checkAdoption(browser: HostedTestBrowser, model: Seed, evidence: JsonNode, set: JsonNode, publication: JsonNode) {
        val version = evidence.text("versionId")
        val metadata = browser.expect(200, "${model.path}/versions/$version")
        assertEquals(listOf(model.version), metadata.required("parents").values().map { it.stringValue() })
        val pin = { node: JsonNode -> node.required("assetBundle").properties().associate { (key, value) -> key to value.stringValue() } }
        val adopted = mapOf("id" to set.text("id"), "sha256" to set.text("sha256"))
        assertEquals(adopted, pin(metadata))
        assertEquals(mapOf("id" to "la-gram-bundled", "sha256" to model.assetSha256),
            pin(browser.expect(200, "${model.path}/versions/${model.version}")))
        // The metamodel of the set, by its name in the set's namespace, whatever prefix the stored RDF writes it with.
        val declared = publication.text("manifestIri").substringAfterLast('#').substringAfterLast('/')
        val published = browser.expectResponse(200, "${model.path}/versions/$version/rdf", headers = TRIG).body()
        assertEquals(metadata.text("sha256"), digest(published))
        assertTrue(declared.isNotEmpty() && published.decodeToString().contains(declared), "The published version declares the set's metamodel")
        assertFalse(model.trig.decodeToString().contains(declared), "The version before the adoption declares no metamodel of the set")
        val stored = browser.expectResponse(200, "/api/v1/tenants/$TENANT/workspaces/$WORKSPACE/asset-bundles/${set.text("id")}").body()
        assertArrayEquals(stored, browser.expectResponse(200, "${model.path}/versions/$version/asset-bundle").body())

        val element = evidence.required("element")
        val head = element.text("versionId")
        val later = browser.expect(200, "${model.path}/versions/$head")
        assertEquals(listOf(version), later.required("parents").values().map { it.stringValue() })
        assertEquals(adopted, pin(later))
        assertArrayEquals(stored, browser.expectResponse(200, "${model.path}/versions/$head/asset-bundle").body())
        // The type and the field by their names in the set's namespace; the element by its name and the field's value.
        val terms = listOf("typeIri", "fieldIri").map { publication.text(it).substringAfterLast('#') } +
            listOf("name", "value").map { "\"${element.text(it)}\"" }
        val used = browser.expectResponse(200, "${model.path}/versions/$head/rdf", headers = TRIG).body().decodeToString()
        assertEquals(later.text("sha256"), digest(used.toByteArray()))
        for (term in terms) {
            assertTrue(term.length > 2 && used.contains(term), "The head has $term")
            assertFalse(published.decodeToString().contains(term), "The adoption itself has no $term")
        }
    }

    /**
     * The move of the adopted model to the set's next revision, read after the restart: the head of the branch
     * pins revision 2, follows the version it moved from and has its RDF, and the bundle answered for it is
     * revision 2 as its workspace keeps it (E3, hosted W08 step 2d).
     */
    private fun checkMove(browser: HostedTestBrowser, model: Seed, evidence: JsonNode, from: String, revision: JsonNode) {
        val version = evidence.text("versionId")
        assertEquals(version, browser.expect(200, "${model.path}/branches/${model.branch}").text("headVersion"))
        val metadata = browser.expect(200, "${model.path}/versions/$version")
        assertEquals(listOf(from), metadata.required("parents").values().map { it.stringValue() })
        assertEquals(mapOf("id" to revision.text("id"), "sha256" to revision.text("sha256")),
            metadata.required("assetBundle").properties().associate { (key, value) -> key to value.stringValue() })
        val before = browser.expectResponse(200, "${model.path}/versions/$from/rdf", headers = TRIG).body()
        val moved = browser.expectResponse(200, "${model.path}/versions/$version/rdf", headers = TRIG).body()
        assertArrayEquals(before, moved, "A move rewrites no statement")
        assertEquals(metadata.text("sha256"), digest(moved))
        val stored = browser.expectResponse(200, "/api/v1/tenants/$TENANT/workspaces/$WORKSPACE/asset-bundles/${revision.text("id")}").body()
        assertArrayEquals(stored, browser.expectResponse(200, "${model.path}/versions/$version/asset-bundle").body())
    }

    /** The submission and the publication of a review, with the set each names in its record: an adoption's, or none. */
    private fun checkAdoptionAudit(db: Connection, model: Seed, reviewId: String, set: String?) {
        db.prepareStatement("""
            SELECT action, actor_subject, details->>'assetBundle' FROM audit_events
             WHERE tenant_id = ? AND model_id = ? AND review_id = ? AND outcome = 'succeeded' ORDER BY id
        """.trimIndent()).use { statement ->
            statement.setString(1, TENANT)
            statement.setString(2, model.id)
            statement.setString(3, reviewId)
            statement.executeQuery().use { rows ->
                val events = buildList { while (rows.next()) add((1..3).map(rows::getString)) }
                assertEquals(listOf(listOf("model.change.submit", "admin", set), listOf("model.review.publish", "curator", set)), events)
            }
        }
    }

    /** One record of the publication, by the administrator: the refused and the repeated requests left none. */
    /** Each revision's publication, recorded once with its address and number, those made in the studio as well. */
    private fun checkMetamodelSetAudit(db: Connection, evidence: List<JsonNode>, made: List<JsonNode>, publication: JsonNode) {
        db.prepareStatement("""
            SELECT actor_subject, outcome, details->>'bundle', details->>'sha256', details->>'namespace', details->>'revision'
              FROM audit_events WHERE tenant_id = ? AND workspace_id = ? AND action = 'workspace.asset-bundle.publish' ORDER BY id
        """.trimIndent()).use { statement ->
            statement.setString(1, TENANT)
            statement.setString(2, WORKSPACE)
            statement.executeQuery().use { rows ->
                val events = buildList { while (rows.next()) add((1..6).map(rows::getString)) }
                assertEquals(evidence.mapIndexed { index, set -> listOf("admin", "succeeded", set.text("id"), set.text("sha256"),
                    publication.text("namespace"), "${index + 1}") } + made.map { set -> listOf("admin", "succeeded", set.text("id"),
                    set.text("sha256"), set.text("namespace"), set.path("revision").asString()) }, events)
            }
        }
    }

    /** The administrator's invitation and its acceptance by the invited account, each recorded once (TEN-04). */
    private fun checkInvitation(db: Connection, evidence: JsonNode) {
        db.prepareStatement("""
            SELECT action, actor_subject, details->>'member' FROM audit_events
             WHERE tenant_id = ? AND workspace_id = ? AND details->>'invitation' = ? ORDER BY id
        """.trimIndent()).use { statement ->
            statement.setString(1, TENANT)
            statement.setString(2, WORKSPACE)
            statement.setString(3, evidence.text("invitation"))
            statement.executeQuery().use { rows ->
                val events = buildList { while (rows.next()) add(listOf(rows.getString(1), rows.getString(2), rows.getString(3))) }
                assertEquals(listOf(listOf("workspace.invitation.create", "admin", null),
                    listOf("workspace.invitation.accept", "invitee", evidence.text("member"))), events)
            }
        }
    }

    /**
     * The service principal the administrator made in Workspace, its key issued, revoked and the principal removed,
     * each recorded once (TEN-04, PD-23).
     */
    private fun checkServicePrincipal(db: Connection, evidence: JsonNode) {
        db.prepareStatement("""
            SELECT action, actor_subject, details->>'key' FROM audit_events
             WHERE tenant_id = ? AND workspace_id = ? AND details->>'servicePrincipal' = ? ORDER BY id
        """.trimIndent()).use { statement ->
            statement.setString(1, TENANT)
            statement.setString(2, WORKSPACE)
            statement.setString(3, evidence.text("servicePrincipal"))
            statement.executeQuery().use { rows ->
                val events = buildList { while (rows.next()) add(listOf(rows.getString(1), rows.getString(2), rows.getString(3))) }
                val key = evidence.text("key")
                assertEquals(listOf(listOf("workspace.service-principal.create", "admin", null),
                    listOf("workspace.service-key.issue", "admin", key), listOf("workspace.service-key.revoke", "admin", key),
                    listOf("workspace.service-principal.remove", "admin", null)), events)
            }
        }
    }

    /** The editor's shared report definition and its removal by the curator, each recorded once for the model. */
    private fun checkSharedReport(db: Connection, model: Seed, evidence: JsonNode) {
        db.prepareStatement("""
            SELECT action, actor_subject, workspace_id, details->>'name' FROM audit_events
             WHERE tenant_id = ? AND model_id = ? AND details->>'definition' = ? AND outcome = 'succeeded' ORDER BY id
        """.trimIndent()).use { statement ->
            statement.setString(1, TENANT)
            statement.setString(2, model.id)
            statement.setString(3, evidence.text("id"))
            statement.executeQuery().use { rows ->
                val events = buildList {
                    while (rows.next()) add(listOf(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4)))
                }
                val name = evidence.text("name")
                assertEquals(listOf(listOf("model.report-definition.add", "editor", WORKSPACE, name),
                    listOf("model.report-definition.remove", "curator", WORKSPACE, name)), events)
            }
        }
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

    private data class Seed(val id: String, val branch: String, val version: String, val trig: ByteArray, val assetSha256: String,
                            val backend: String) {
        val path = "/api/v1/tenants/$TENANT/models/$id"
        fun input() = mapOf("id" to id, "branch" to branch, "version" to version, "sha256" to digest(trig), "assetSha256" to assetSha256)
    }

    private data class ModelGrant(val subject: String, val role: String, val readGraphs: String, val writeGraphs: String)

    private companion object {
        const val TENANT = "workspace-oidc"
        const val WORKSPACE = "architecture"
        const val MODEL_IRI = "https://example.org/acme/shop/model"
        const val ORDERS_WORKSPACE = "Order handling"
        const val ORDERS_IRI = "https://example.org/acme/orders/model"
        const val ALL_GRAPHS = "{model,semantic,views,provenance}"
        val TRIG = mapOf("Accept" to "application/trig")
        // The version a generated document declares; the taxonomy declares none.
        val VERSION_IRI = Regex("""owl:versionIRI\s+<([^>]+)>""")
        val json: JsonMapper = JsonMapper.builder().build()

        fun requiredEnvironment(name: String): String = checkNotNull(System.getenv(name)) { "Set $name using make qualify-workspace-oidc" }
        fun envPath(name: String): Path = Path.of(requiredEnvironment(name)).toRealPath()
        fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())
        fun shopFixture(): Path = platformFile("contracts/qualification/branch-interop/shop.trig")
        fun ordersFixture(): Path = platformFile("contracts/qualification/model-codec/archimate32-seed.ttl")
        fun platformFile(relative: String): Path = generateSequence(Path.of("").toAbsolutePath(), Path::getParent)
            .map { it.resolve(relative) }.first(Files::isRegularFile)
    }
}
