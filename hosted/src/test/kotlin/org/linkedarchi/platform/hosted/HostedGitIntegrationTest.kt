package org.linkedarchi.platform.hosted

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
import org.linkedarchi.platform.hosted.HostedTestRuntime.browser
import org.linkedarchi.platform.hosted.HostedTestRuntime.db
import org.linkedarchi.platform.hosted.HostedTestRuntime.mutate
import org.linkedarchi.platform.hosted.HostedTestRuntime.origin
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Tag("hosted-git")
class HostedGitIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `OIDC reviews changes from authenticated Git and delivers only published versions to both stores`() {
        val codecEntry = envPath("LINKED_ARCHI_TEST_MODEL_CODEC")
        val codec = CanonicalModelCodec(codecEntry)
        val gitRoot = temporary.resolve("models")
        val rdf4j = HostedRdf4jTestEndpoint(requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_SERVER"),
            requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_REPOSITORY"))
        val fixture = platformFile("contracts/qualification/branch-interop/shop.trig")
        val models = mapOf(
            "git" to PublishedModelStore.git(gitRoot),
            "rdf4j" to PublishedModelStore.rdf4j(rdf4j.server, rdf4j.repository),
        ).map { (backend, store) ->
            store.use {
                val id = "shop-$backend"
                val branch = store.provisionNormalized(TENANT, id, Files.readString(fixture), "trig", codec, "la-gram-bundled")
                val version = branch.getValue("headVersion") as String
                val published = checkNotNull(store.version(TENANT, id, version))
                val pin = json.valueToTree<JsonNode>(published.manifest.getValue("assetBundle")).text("sha256")
                Model(id, backend, branch.getValue("id") as String, version, published.trig.toByteArray(), pin)
            }
        }
        val provider = GitProvider()
        // A third binding lets the service identity start the working refs. A forge run keeps its two reserved pairs.
        val started = if (provider.externalForge || System.getenv("LINKED_ARCHI_TEST_LA_GRAM_WEB") != null) null
            else PublishedModelStore.git(gitRoot).use { store ->
                val branch = store.provisionNormalized(TENANT, "shop-started", Files.readString(fixture), "trig", codec, "la-gram-bundled")
                val version = branch.getValue("headVersion") as String
                val published = checkNotNull(store.version(TENANT, "shop-started", version))
                Model("shop-started", "git", branch.getValue("id") as String, version, published.trig.toByteArray(),
                    json.valueToTree<JsonNode>(published.manifest.getValue("assetBundle")).text("sha256"), "started")
            }
        val properties = buildList {
            add("--linked-archi.models.git-root=$gitRoot")
            add("--linked-archi.models.rdf4j.server=${rdf4j.server}")
            add("--linked-archi.models.rdf4j.repository=${rdf4j.repository}")
            add("--linked-archi.models.codec=$codecEntry")
            add("--linked-archi.git.outbox-root=${temporary.resolve("outbox")}")
            add("--linked-archi.git.known-hosts=${provider.knownHosts}")
            models.forEachIndexed { index, model ->
                val prefix = "--linked-archi.git.repositories[$index]"
                add("$prefix.tenant-id=$TENANT")
                add("$prefix.model-id=${model.id}")
                add("$prefix.work-url=${provider.remote("work", model.backend)}")
                add("$prefix.publication-url=${provider.remote("published", model.backend)}")
                add("$prefix.identity-file=${provider.publisher}")
            }
            started?.let { model ->
                val prefix = "--linked-archi.git.repositories[${models.size}]"
                add("$prefix.tenant-id=$TENANT")
                add("$prefix.model-id=${model.id}")
                add("$prefix.work-url=${provider.remote("work", model.remote)}")
                add("$prefix.publication-url=${provider.remote("published", model.remote)}")
                add("$prefix.identity-file=${provider.publisher}")
                add("$prefix.start-working-refs=true")
            }
        }.toTypedArray()

        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                if (System.getenv("LINKED_ARCHI_TEST_LA_GRAM_WEB") != null) {
                    qualifyEditors(postgres, issuer, models, provider, properties)
                    return
                }
                val evidence = start(postgres, issuer, *properties).use { app ->
                    db(postgres).use { register(it, issuer.issuerUri, models + listOfNotNull(started)) }
                    started?.let {
                        qualifyStartedWorkingRef(app, issuer, it, provider)
                        qualifySeveralSaves(app, issuer, it, provider)
                    }
                    models.associateWith { qualify(app, issuer, it, provider) }
                }
                start(postgres, issuer, *properties).use { app ->
                    browser(app).use { curator ->
                        val csrf = curator.login(issuer, "curator")
                        evidence.forEach { (model, proof) ->
                            val branch = model.branch(proof.branchId)
                            checkHead(curator, branch, proof.version)
                            checkHead(curator, model.branch(model.main), model.seed)
                            assertArrayEquals(proof.rdf, curator.rdf(model.rdf(proof.version)))
                            assertArrayEquals(model.rdf, curator.rdf(model.rdf(model.seed)))
                            assertEquals(proof.delivery, curator.post(201, "$branch/git-publication", expected(proof.version), csrf))
                            assertEquals(proof.delivery.text("gitCommit"), provider.tip(proof.checkout,
                                provider.remote("published", model.backend), proof.delivery.text("gitRef")))

                            provider.addDivergentTip(proof.checkout, model, proof.delivery)
                            val rejected = curator.post(409, "$branch/git-publication", expected(proof.version), csrf)
                            assertEquals("git_reference_changed", rejected.text("code"))
                            checkHead(curator, branch, proof.version)
                            assertArrayEquals(proof.rdf, curator.rdf(model.rdf(proof.version)))
                        }
                    }
                    db(postgres).use { checkAudit(it, issuer.issuerUri, evidence) }
                }
            }
        }
    }

    private fun qualifyEditors(postgres: PostgreSQLContainer, issuer: SyntheticOidcIssuer, models: List<Model>,
                               provider: GitProvider, properties: Array<String>) {
        val workspace = envPath("LINKED_ARCHI_TEST_WORKSPACE")
        val archive = json.readTree(Files.readAllBytes(envPath("LINKED_ARCHI_TEST_WORKSPACE_DELIVERY")))
        val default = models.first { it.backend == "git" }
        assertTrue(models.all { it.assetSha256 == default.assetSha256 })
        // With a Studio fixture the run ends on a metamodel set: an administrator publishes the fixture's second
        // set, generated under the address this installation has for this workspace's sets, and each model takes it.
        // Both tools then work on a field the set adds.
        val studio = System.getenv("LINKED_ARCHI_TEST_STUDIO_FIXTURE")?.let { Path.of(it).toRealPath() }
        val publication = studio?.let { json.readTree(Files.readAllBytes(it.resolve("studio-qualification.json"))).required("publication") }
        check(publication == null || (publication.text("tenant") == TENANT && publication.text("workspace") == WORKSPACE)) {
            "The fixture's published set is for another workspace"
        }
        // The installation has a public origin and a bundle directory, which holds nothing before the set is published.
        val sets = if (publication == null) emptyArray() else arrayOf(
            "--linked-archi.web.public-origin=${publication.text("origin")}",
            "--linked-archi.models.bundle-directory=${Files.createDirectory(temporary.resolve("bundles"))}",
        )
        val deliverySettings = arrayOf(
            "--linked-archi.web.after-sign-in=/workspace/",
            "--linked-archi.workspace-delivery.archive=${archive.text("archive")}",
            "--linked-archi.workspace-delivery.sha256=${archive.text("sha256")}",
            "--linked-archi.workspace-delivery.metamodel-assets=${workspace.resolve("node_modules/@linked.archi/kernel/assets")}",
            "--linked-archi.workspace-delivery.metamodel-sha256=${default.assetSha256}",
            "--linked-archi.workspace-delivery.tenant-id=$TENANT",
            "--linked-archi.workspace-delivery.model-id=${default.id}",
        )
        val proof = start(postgres, issuer, *properties, *sets, *deliverySettings).use { app ->
            db(postgres).use { register(it, issuer.issuerUri, models) }
            val control = issuer.enableBrowserControl()
            val evidence = temporary.resolve("two-tool-evidence.json")
            val browserConfig = mapOf(
                "baseUrl" to origin(app).toString(),
                "tenantId" to TENANT,
                "workspaceRoot" to workspace.toString(),
                "issuerControlUrl" to control.url,
                "issuerControlSecret" to control.secret,
                "modeller" to envPath("LINKED_ARCHI_TEST_LA_GRAM_WEB").toString(),
                "package" to archive,
                "git" to mapOf("editorKey" to provider.editor.toString(), "knownHosts" to provider.knownHosts.toString(),
                    "externalForge" to provider.externalForge),
                "folder" to temporary.toString(),
                "evidencePath" to evidence.toString(),
                "models" to models.associate { model ->
                    model.backend to mapOf("id" to model.id, "backend" to model.backend, "branch" to model.main,
                        "version" to model.seed, "sha256" to sha(model.rdf), "assetSha256" to model.assetSha256,
                        "workUrl" to provider.remote("work", model.backend),
                        "publicationUrl" to provider.remote("published", model.backend))
                },
            ) + if (publication == null) emptyMap() else mapOf("extension" to mapOf(
                // The files an administrator chooses in Administration, and what the fixture says they are.
                "publication" to publication, "publishedDirectory" to checkNotNull(studio).resolve("published").toString()))
            runEditors(browserConfig, evidence, if (publication == null) 240 else 420)
        }
        assertEquals(models.map { it.backend }.toSet(), proof.propertyNames().toSet())
        start(postgres, issuer, *properties, *sets).use { app ->
            browser(app).use { curator ->
                val csrf = curator.login(issuer, "curator")
                for (model in models) {
                    val result = proof.required(model.backend)
                    assertEquals(publication != null, result.has("adoption"))
                    assertEquals(publication != null, result.has("field"))
                    checkEditorsPublication(curator, csrf, model, provider, result)
                    db(postgres).use { checkEditorsAudit(it, issuer.issuerUri, model, result) }
                }
            }
        }
    }

    private fun runEditors(config: Map<String, Any>, evidence: Path, seconds: Long): JsonNode {
        val script = platformFile("scripts/verify-hosted-two-tool.mjs")
        val input = temporary.resolve("two-tool-config.json")
        val log = temporary.resolve("two-tool-browser.log")
        Files.write(input, json.writeValueAsBytes(config))
        val process = ProcessBuilder("node", script.toString(), input.toString())
            .redirectErrorStream(true).redirectOutput(log.toFile()).start()
        try {
            assertTrue(process.waitFor(seconds, TimeUnit.SECONDS)) { Files.readString(log).takeLast(10_000) }
            assertEquals(0, process.exitValue()) { Files.readString(log).takeLast(10_000) }
            // The report keeps what each store's run passed and whether it used Workspace's own controls.
            Files.readAllLines(log).filter { it.startsWith("PASS ") }.forEach(::println)
            return json.readTree(Files.readAllBytes(evidence))
        } finally {
            if (process.isAlive) {
                process.descendants().use { children -> children.forEach { it.destroyForcibly() } }
                process.destroyForcibly()
            }
        }
    }

    private fun checkEditorsPublication(curator: HostedTestBrowser, csrf: HostedCsrf, model: Model,
                                        provider: GitProvider, proof: JsonNode) {
        val version = proof.text("versionId")
        val source = proof.text("sourceVersion")
        val main = model.branch(model.main)
        // With a published set the model took it after the merge, and both tools then worked on a field of the set:
        // the head is the version reviewed from la-gram's commit, and the last delivery its.
        val adoption = proof.get("adoption")
        val field = proof.get("field")
        val head = field?.required("edit")?.text("versionId") ?: adoption?.text("versionId") ?: version
        checkHead(curator, main, head)
        checkHead(curator, model.branch(proof.text("sourceBranch")), source)
        val manifest = curator.expect(200, model.version(version))
        assertEquals(listOf(proof.text("workspaceVersion"), source), manifest.required("parents").values().map { it.stringValue() })
        assertEquals(model.assetSha256, manifest.required("assetBundle").text("sha256"))
        assertEquals(proof.text("gitCommit"), curator.expect(200, model.version(source)).text("gitCommit"))
        assertArrayEquals(model.rdf, curator.rdf(model.rdf(model.seed)))
        val rdf = curator.rdf(model.rdf(version))
        assertEquals(proof.text("sha256"), sha(rdf))
        assertEquals(sha(rdf), manifest.text("sha256"))
        val delivery = curator.post(201, "$main/git-publication", expected(head), csrf)
        assertEquals((field?.required("edit") ?: adoption ?: proof).required("publication"), delivery)

        val checkout = Files.createDirectory(temporary.resolve("verified-${model.backend}"))
        provider.git(checkout, "init", "--quiet")
        provider.checkout(checkout, provider.remote("published", model.backend), delivery.text("gitRef"))
        assertEquals(delivery.text("gitCommit"), provider.gitText(checkout, "rev-parse", "HEAD"))
        if (adoption != null) {
            // The two versions made on the set are over the adopting one: each is checked and left for its parent.
            checkSharedField(curator, model, provider, checkout, adoption, checkNotNull(field))
            // The delivered file is the model on the set, over the commit of the merged version, which is checked below.
            checkAdoptedDelivery(curator, model, provider, checkout, adoption, version)
            checkAdoptedFile(provider, checkout, adoption)
            provider.git(checkout, "checkout", "--quiet", "--detach", "HEAD^")
        }
        assertArrayEquals(rdf, Files.readAllBytes(checkout.resolve(MODEL_FILE)))
        // The diagram made in Workspace is in the file Git delivers, which the la-gram Git check below accepts.
        proof.get("createdView")?.let { view ->
            val name = "\"${view.text("name")}\""
            assertFalse(model.rdf.decodeToString().contains(name), name)
            assertTrue(rdf.decodeToString().contains(name), name)
        }
        assertEquals(manifest, json.readTree(Files.readAllBytes(checkout.resolve("linked-archi-version.json"))))
        val gitParents = provider.gitText(checkout, "rev-list", "--parents", "--max-count=1", "HEAD").split(' ').drop(1)
        assertEquals(listOf(proof.text("workspaceVersion"), source), gitParents.map { parent ->
            json.readTree(provider.git(checkout, "show", "$parent:linked-archi-version.json")).text("id")
        })
        provider.command(checkout, listOf("node", envPath("LA_GRAM_GIT_CLI").toString(), "check", MODEL_FILE))
        provider.git(checkout, "checkout", "--quiet", "--detach", delivery.text("gitCommit"))

        val sourceBranch = curator.expect(200, model.branch(proof.text("sourceBranch")))
        val workingRef = "refs/heads/work/${sourceBranch.text("name")}"
        provider.checkWritePermissions(checkout, model.backend, workingRef, proof.text("gitCommit"),
            delivery.text("gitRef"), delivery.text("gitCommit"))
    }

    /**
     * The version that put the model on the published set, as the platform and Git hold it after the restart: one
     * version over the merged one, with the set as its pin, declaring the set's metamodel. The commit Git was
     * delivered has that file and that manifest, over the commit of the merged version.
     */
    private fun checkAdoptedDelivery(curator: HostedTestBrowser, model: Model, provider: GitProvider, checkout: Path,
                                     adoption: JsonNode, merged: String) {
        val manifest = curator.expect(200, model.version(adoption.text("versionId")))
        assertEquals(listOf(merged), manifest.required("parents").values().map { it.stringValue() })
        assertEquals(adoption.required("set"), manifest.required("assetBundle"))
        assertNotEquals(model.assetSha256, manifest.required("assetBundle").text("sha256"))
        val rdf = curator.rdf(model.rdf(adoption.text("versionId")))
        assertEquals(adoption.text("sha256"), sha(rdf))
        assertEquals(sha(rdf), manifest.text("sha256"))
        assertArrayEquals(rdf, Files.readAllBytes(checkout.resolve(MODEL_FILE)))
        assertEquals(manifest, json.readTree(Files.readAllBytes(checkout.resolve("linked-archi-version.json"))))
        val parents = provider.gitText(checkout, "rev-list", "--parents", "--max-count=1", "HEAD").split(' ').drop(1)
        assertEquals(listOf(merged), parents.map { parent ->
            json.readTree(provider.git(checkout, "show", "$parent:linked-archi-version.json")).text("id")
        })
        // la-gram read the documents of the set where the delivered file's declaration points.
        assertTrue(adoption.required("read").values().map { it.stringValue() }.all { it.startsWith("/meta/$TENANT/$WORKSPACE/") })
    }

    /**
     * The work both tools did on a field of the set, as the platform and Git hold it after the restart. Over the
     * adopting version is the one Workspace made, with the element and the value it gave, and over that the one
     * reviewed from la-gram's commit, with la-gram's value. Both pin the set. Git was delivered each with its
     * manifest, over the commit of its parent, and the working ref holds la-gram's commit with the same file. The
     * worktree is at the head when this starts and at the adopting version's commit when it ends.
     */
    private fun checkSharedField(curator: HostedTestBrowser, model: Model, provider: GitProvider, checkout: Path,
                                 adoption: JsonNode, field: JsonNode) {
        val element = field.required("element")
        val edit = field.required("edit")
        fun delivered(step: JsonNode, parent: String): String {
            val manifest = curator.expect(200, model.version(step.text("versionId")))
            assertEquals(listOf(parent), manifest.required("parents").values().map { it.stringValue() })
            assertEquals(adoption.required("set"), manifest.required("assetBundle"))
            val rdf = curator.rdf(model.rdf(step.text("versionId")))
            assertEquals(step.text("sha256"), sha(rdf))
            assertEquals(sha(rdf), manifest.text("sha256"))
            assertEquals(step.required("publication").text("gitCommit"), provider.gitText(checkout, "rev-parse", "HEAD"))
            assertArrayEquals(rdf, Files.readAllBytes(checkout.resolve(MODEL_FILE)))
            assertEquals(manifest, json.readTree(Files.readAllBytes(checkout.resolve("linked-archi-version.json"))))
            val parents = provider.gitText(checkout, "rev-list", "--parents", "--max-count=1", "HEAD").split(' ').drop(1)
            assertEquals(listOf(parent), parents.map { commit ->
                json.readTree(provider.git(checkout, "show", "$commit:linked-archi-version.json")).text("id")
            })
            return rdf.decodeToString()
        }
        val name = "\"${field.text("name")}\""
        val given = "\"${element.text("value")}\""
        val revised = "\"${edit.text("value")}\""

        val last = delivered(edit, element.text("versionId"))
        assertTrue(last.contains(name) && last.contains(revised) && !last.contains(given), "The head has la-gram's value")
        // The version is la-gram's commit as it was pushed: the working ref holds it, with the same file, over the
        // commit Git was delivered for the version before.
        val commit = edit.text("gitCommit")
        assertEquals(commit, curator.expect(200, model.version(edit.text("versionId"))).text("gitCommit"))
        val work = provider.remote("work", model.backend)
        val workingRef = edit.required("publication").text("workingRef")
        assertEquals(commit, provider.tip(checkout, work, workingRef))
        provider.git(checkout, "fetch", "--quiet", "--no-tags", work, workingRef)
        assertEquals(last, provider.git(checkout, "show", "$commit:$MODEL_FILE").decodeToString())
        assertEquals(listOf(element.required("publication").text("gitCommit")),
            provider.gitText(checkout, "rev-list", "--parents", "--max-count=1", commit).split(' ').drop(1))

        provider.git(checkout, "checkout", "--quiet", "--detach", "HEAD^")
        val first = delivered(element, adoption.text("versionId"))
        assertTrue(first.contains(name) && first.contains(given) && !first.contains(revised), "The version before has Workspace's value")
        assertFalse(curator.rdf(model.rdf(adoption.text("versionId"))).decodeToString().contains(name), name)
        provider.git(checkout, "checkout", "--quiet", "--detach", "HEAD^")
    }

    /**
     * What la-gram-git makes of the delivered file of a model on a published set, given no metamodels besides its
     * bundled ones: it checks the file without the set, and says so. A tool that has the set writes the set's
     * namespaces with the prefixes the set declares; la-gram-git writes them in full, so it reports the file as not
     * written by la-gram, with the set it lacks as the likely reason, and finds nothing else in it. Rewritten by it,
     * the file differs in those prefixes alone and passes its check.
     */
    private fun checkAdoptedFile(provider: GitProvider, checkout: Path, adoption: JsonNode) {
        val cli = envPath("LA_GRAM_GIT_CLI").toString()
        val file = checkout.resolve(MODEL_FILE)
        val delivered = Files.readString(file)
        val metamodel = adoption.text("metamodel")
        val prefix = Regex("""^@prefix ([A-Za-z][\w-]*): <(${Regex.escape(adoption.text("namespace"))}[^>]*)>\.$""")
        val declared = delivered.lines().mapIndexedNotNull { index, line -> prefix.find(line)?.let { index + 1 to it.destructured } }
        assertTrue(declared.isNotEmpty(), "The delivered file names the set's namespace by the prefix the set declares")

        val report = provider.command(checkout, listOf("node", cli, "check", MODEL_FILE), successful = false).decodeToString()
        val failures = report.lines().filter { it.startsWith("    ") }.map { it.trim() }
        // The wording of la-gram-git on the codec's kernel, la-gram's main until its release on it (PD-22). The
        // released 0.1.2 gave the finding without its reason.
        assertEquals(listOf("not as la-gram writes it (from line ${declared.first().first}), likely because la-gram-git does not " +
            "have $metamodel: give its documents with --metamodels <folder>; `la-gram-git fix $MODEL_FILE` writes its names in full"),
            failures, report)
        assertTrue(report.contains("validated without $metamodel: la-gram-git does not have it"), report)

        provider.command(checkout, listOf("node", cli, "fix", MODEL_FILE))
        var expected = delivered.lines().filterNot { prefix.matches(it) }.joinToString("\n")
        for ((_, names) in declared) {
            val (name, namespace) = names
            expected = expected.replace(Regex("""(?<![\w-])${Regex.escape(name)}:([A-Za-z_][\w-]*)""")) { "<$namespace${it.groupValues[1]}>" }
        }
        assertEquals(expected, Files.readString(file), "la-gram-git writes the file with the set's names in full, and nothing else differs")
        provider.command(checkout, listOf("node", cli, "check", MODEL_FILE))
        provider.git(checkout, "checkout", "--quiet", "--", MODEL_FILE)
        assertEquals(delivered, Files.readString(file))
    }

    private fun qualify(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, model: Model, provider: GitProvider): Proof {
        browser(app).use { anonymous -> anonymous.expect(401, model.branch(model.main)) }
        browser(app).use { editor ->
            browser(app).use { curator ->
                val editorCsrf = editor.login(issuer, "editor")
                val curatorCsrf = curator.login(issuer, "curator")
                val fork = editor.post(201, model.branches, mapOf("name" to WORK, "fromVersion" to model.seed), editorCsrf)
                val branchId = fork.text("id")
                val branch = model.branch(branchId)
                val deliveryPath = "$branch/git-publication"
                val ingestPath = "$branch/git"
                assertNotEquals(model.main, branchId)
                assertEquals("forbidden", editor.post(403, deliveryPath, expected(model.seed), editorCsrf).text("code"))
                curator.expect(403, deliveryPath, "POST", json.writeValueAsString(expected(model.seed)))
                browser(app).use { scoped ->
                    val csrf = scoped.login(issuer, "scoped-curator")
                    assertEquals("forbidden_graph", scoped.post(403, deliveryPath, expected(model.seed), csrf).text("code"))
                }
                curator.post(201, "${model.branch(model.main)}/git-publication", expected(model.seed), curatorCsrf)
                val seed = curator.post(201, deliveryPath, expected(model.seed), curatorCsrf)
                val sourceRepo = provider.remote("work", model.backend)
                val publicationRepo = provider.remote("published", model.backend)
                assertEquals(publicationRepo, seed.text("gitRepository"))
                assertEquals("refs/heads/published/$WORK", seed.text("gitRef"))
                assertEquals("refs/heads/work/$WORK", seed.text("workingRef"))
                assertEquals(model.seed, seed.text("versionId"))
                val repo = Files.createDirectory(temporary.resolve("client-${model.backend}"))
                provider.git(repo, "init", "--quiet")
                provider.checkout(repo, publicationRepo, seed.text("gitRef"))
                assertEquals(seed.text("gitCommit"), provider.gitText(repo, "rev-parse", "HEAD"))
                assertArrayEquals(model.rdf, Files.readAllBytes(repo.resolve(MODEL_FILE)))
                assertEquals(curator.expect(200, model.version(model.seed)),
                    json.readTree(Files.readAllBytes(repo.resolve("linked-archi-version.json"))))

                val original = Files.readString(repo.resolve(MODEL_FILE))
                val changed = original.replace("\"Payments\"@en", "\"Git reviewed Payments\"@en")
                assertNotEquals(original, changed)
                Files.writeString(repo.resolve(MODEL_FILE), changed)
                val cli = envPath("LA_GRAM_GIT_CLI")
                assertEquals("0.1.2", provider.command(repo, listOf("node", cli.toString(), "--version")).decodeToString().trim())
                provider.command(repo, listOf("node", cli.toString(), "fix", MODEL_FILE))
                provider.command(repo, listOf("node", cli.toString(), "check", MODEL_FILE))
                val candidate = Files.readAllBytes(repo.resolve(MODEL_FILE))
                provider.git(repo, "add", MODEL_FILE)
                provider.git(repo, "commit", "--quiet", "-m", "Update Payments on the working branch")
                val gitCommit = provider.gitText(repo, "rev-parse", "HEAD")
                val ingest = expected(model.seed) + ("gitCommit" to gitCommit)
                editor.expect(403, ingestPath, "POST", json.writeValueAsString(ingest))
                browser(app).use { scoped ->
                    val csrf = scoped.login(issuer, "scoped-editor")
                    assertEquals("forbidden_graph", scoped.post(403, ingestPath, ingest, csrf).text("code"))
                }
                assertEquals("invalid_change_set", editor.post(422, ingestPath, ingest, editorCsrf).text("code"))
                provider.git(repo, "push", "--quiet", sourceRepo, "HEAD:${seed.text("workingRef")}")
                provider.git(repo, "push", publicationRepo, "HEAD:${seed.text("gitRef")}", successful = false)
                provider.git(repo, "push", sourceRepo, "HEAD:refs/heads/work/wrong-identity", publisher = true, successful = false)
                assertEquals(seed.text("gitCommit"), provider.tip(repo, publicationRepo, seed.text("gitRef")))
                assertEquals("invalid_change_set", editor.post(422, "${model.branch(model.main)}/git", ingest, editorCsrf).text("code"))
                val review = editor.post(201, ingestPath, ingest, editorCsrf)
                assertEquals("ready", review.text("state"))
                assertEquals("la-gram", review.text("origin"))
                assertEquals("oidc-${sha(json.writeValueAsBytes(listOf(issuer.issuerUri, "editor")))}", review.text("authorId"))
                assertEquals(sha(candidate), review.text("candidateSha256"))
                checkHead(editor, branch, model.seed)
                checkHead(editor, model.branch(model.main), model.seed)
                assertEquals(seed, curator.post(201, deliveryPath, expected(model.seed), curatorCsrf))
                val reviewId = review.text("id")
                assertArrayEquals(candidate, curator.rdf("${model.path}/reviews/$reviewId/rdf"))
                val accept = expected(model.seed) + ("candidateSha256" to sha(candidate))
                val publish = "${model.path}/reviews/$reviewId/publish"
                editor.post(403, publish, accept, editorCsrf)
                val version = curator.post(201, publish, accept, curatorCsrf)
                assertEquals(gitCommit, version.text("gitCommit"))
                assertEquals(listOf(model.seed), version.required("parents").values().map { it.stringValue() })
                val seedVersion = curator.expect(200, model.version(model.seed))
                assertEquals(seedVersion.required("graphs"), version.required("graphs"))
                assertEquals(seedVersion.required("assetBundle"), version.required("assetBundle"))
                val id = version.text("id")
                assertArrayEquals(candidate, curator.rdf(model.rdf(id)))
                assertEquals(seed.text("gitCommit"), provider.tip(repo, publicationRepo, seed.text("gitRef")))
                assertEquals("head_changed", editor.post(409, ingestPath, ingest, editorCsrf).text("code"))
                assertEquals("head_changed", curator.post(409, deliveryPath, expected(model.seed), curatorCsrf).text("code"))
                val delivered = curator.post(201, deliveryPath, expected(id), curatorCsrf)
                provider.checkout(repo, publicationRepo, delivered.text("gitRef"))
                assertEquals(delivered.text("gitCommit"), provider.gitText(repo, "rev-parse", "HEAD"))
                assertEquals(seed.text("gitCommit"), provider.gitText(repo, "rev-parse", "HEAD^"))
                assertEquals(gitCommit, provider.tip(repo, sourceRepo, seed.text("workingRef")))
                assertArrayEquals(candidate, Files.readAllBytes(repo.resolve(MODEL_FILE)))
                assertEquals(version, json.readTree(Files.readAllBytes(repo.resolve("linked-archi-version.json"))))
                return Proof(branchId, id, reviewId, candidate, delivered, repo)
            }
        }
    }

    /** The Git state of a branch, and a service identity that starts and resets the working ref without losing work. */
    private fun qualifyStartedWorkingRef(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, model: Model, provider: GitProvider) {
        val workRepo = provider.remote("work", model.remote)
        val publicationRepo = provider.remote("published", model.remote)
        val main = model.branch(model.main)
        browser(app).use { editor -> browser(app).use { curator ->
            val editorCsrf = editor.login(issuer, "editor")
            val curatorCsrf = curator.login(issuer, "curator")
            val permissions = editor.expect(200, "${model.path}/editing-access").required("git")
            assertFalse(permissions.required("deliver").asBoolean())
            assertTrue(permissions.required("submit").asBoolean())
            assertTrue(curator.expect(200, "${model.path}/editing-access").required("git").required("deliver").asBoolean())
            browser(app).use { viewer ->
                viewer.login(issuer, "viewer")
                assertFalse(viewer.expect(200, "${model.path}/editing-access").required("git").required("submit").asBoolean())
                assertEquals("forbidden", viewer.expect(403, "$main/git").text("code"))
            }
            browser(app).use { scoped ->
                scoped.login(issuer, "scoped-curator")
                assertEquals("forbidden_graph", scoped.expect(403, "$main/git").text("code"))
            }

            val before = editor.expect(200, "$main/git")
            assertEquals(listOf(model.main, model.seed, publicationRepo, "refs/heads/published/main", workRepo, "refs/heads/work/main", "absent"),
                listOf("branchId", "headVersion", "publicationRepository", "publicationRef", "workingRepository", "workingRef", "workingState")
                    .map { before.text(it) })
            assertFalse(before.required("delivered").asBoolean())
            assertTrue(before.required("startsWorkingRef").asBoolean())
            assertEquals(MODEL_FILE, before.text("modelFile"))
            assertFalse(before.has("publishedCommit") || before.has("workingCommit"))

            val seed = curator.post(201, "$main/git-publication", expected(model.seed), curatorCsrf)
            assertEquals(workRepo, seed.text("workingRepository"))
            val repo = Files.createDirectory(temporary.resolve("client-started"))
            provider.git(repo, "init", "--quiet")
            assertEquals(seed.text("gitCommit"), provider.tip(repo, workRepo, seed.text("workingRef")))
            val current = editor.expect(200, "$main/git")
            assertTrue(current.required("delivered").asBoolean())
            assertEquals(listOf(seed.text("gitCommit"), seed.text("gitCommit"), "current"),
                listOf("publishedCommit", "workingCommit", "workingState").map { current.text(it) })

            // The editor commits on the started ref: no scratch checkout of the publication repository is needed.
            provider.checkout(repo, workRepo, seed.text("workingRef"))
            val changed = Files.readString(repo.resolve(MODEL_FILE)).replace("\"Payments\"@en", "\"Started Payments\"@en")
            Files.writeString(repo.resolve(MODEL_FILE), changed)
            val cli = envPath("LA_GRAM_GIT_CLI")
            provider.command(repo, listOf("node", cli.toString(), "fix", MODEL_FILE))
            provider.git(repo, "add", MODEL_FILE)
            provider.git(repo, "commit", "--quiet", "-m", "Update Payments on the started working branch")
            val gitCommit = provider.gitText(repo, "rev-parse", "HEAD")
            provider.git(repo, "push", "--quiet", workRepo, "HEAD:${seed.text("workingRef")}")
            val ahead = editor.expect(200, "$main/git")
            assertEquals(listOf(gitCommit, "ahead"), listOf("workingCommit", "workingState").map { ahead.text(it) })
            // A repeat delivery leaves work that is not reviewed yet.
            assertEquals(seed, curator.post(201, "$main/git-publication", expected(model.seed), curatorCsrf))
            assertEquals(gitCommit, provider.tip(repo, workRepo, seed.text("workingRef")))

            val review = editor.post(201, "$main/git", expected(model.seed) + ("gitCommit" to gitCommit), editorCsrf)
            val accept = expected(model.seed) + ("candidateSha256" to review.text("candidateSha256"))
            val version = curator.post(201, "${model.path}/reviews/${review.text("id")}/publish", accept, curatorCsrf)
            val behind = curator.expect(200, "$main/git")
            assertFalse(behind.required("delivered").asBoolean())
            assertEquals(listOf(gitCommit, "behind"), listOf("workingCommit", "workingState").map { behind.text(it) })

            // Delivering the reviewed head moves the working ref from the reviewed submission to the new base.
            val delivered = curator.post(201, "$main/git-publication", expected(version.text("id")), curatorCsrf)
            assertNotEquals(gitCommit, delivered.text("gitCommit"))
            assertEquals(delivered.text("gitCommit"), provider.tip(repo, workRepo, seed.text("workingRef")))
            assertEquals("current", editor.expect(200, "$main/git").text("workingState"))
            provider.checkout(repo, workRepo, seed.text("workingRef"))
            assertEquals(seed.text("gitCommit"), provider.gitText(repo, "rev-parse", "HEAD^"))
        } }
    }

    /**
     * Which commits of the working ref can be submitted. la-gram makes a commit with every save, so several can follow
     * the delivered commit, and an editor can save again while a submission is reviewed. A change of an older version
     * is refused until the published version is merged into it.
     */
    private fun qualifySeveralSaves(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, model: Model, provider: GitProvider) {
        val workRepo = provider.remote("work", model.remote)
        val workingRef = "refs/heads/work/several-saves"
        val cli = envPath("LA_GRAM_GIT_CLI").toString()
        val repo = Files.createDirectory(temporary.resolve("client-several-saves"))
        provider.git(repo, "init", "--quiet")
        browser(app).use { editor -> browser(app).use { curator ->
            val editorCsrf = editor.login(issuer, "editor")
            val curatorCsrf = curator.login(issuer, "curator")
            val fork = editor.post(201, model.branches, mapOf("name" to "several-saves", "fromVersion" to model.seed), editorCsrf)
            val branch = model.branch(fork.text("id"))

            fun deliver(version: String) = curator.post(201, "$branch/git-publication", expected(version), curatorCsrf).text("gitCommit")
            fun workingTip() = provider.tip(repo, workRepo, workingRef)
            fun push(vararg options: String): String {
                provider.git(repo, "push", "--quiet", *options, workRepo, "HEAD:$workingRef")
                return provider.gitText(repo, "rev-parse", "HEAD")
            }
            fun save(name: String, changed: String, vararg options: String): String {
                val text = Files.readString(repo.resolve(MODEL_FILE))
                assertTrue(text.contains("\"$name\"@en"), name)
                Files.writeString(repo.resolve(MODEL_FILE), text.replace("\"$name\"@en", "\"$changed\"@en"))
                provider.command(repo, listOf("node", cli, "fix", MODEL_FILE))
                provider.git(repo, "commit", "--quiet", "--all", "-m", "Rename $name")
                return push(*options)
            }
            fun submit(status: Int, version: String, commit: String) =
                editor.post(status, "$branch/git", expected(version) + ("gitCommit" to commit), editorCsrf)
            fun publish(version: String, review: JsonNode) = curator.post(201, "${model.path}/reviews/${review.text("id")}/publish",
                expected(version) + ("candidateSha256" to review.text("candidateSha256")), curatorCsrf)

            deliver(model.seed)
            provider.checkout(repo, workRepo, workingRef)
            save("Payments", "Payments, first save")
            val second = save("Customer", "Customer, second save")
            val review = submit(201, model.seed, second)
            assertEquals(sha(Files.readAllBytes(repo.resolve(MODEL_FILE))), review.text("candidateSha256"))

            // The delivery of the reviewed version leaves the working ref at the newer save, which is submitted next.
            val third = save("Hosting", "Hosting, saved during the review")
            val first = publish(model.seed, review)
            assertEquals(second, first.text("gitCommit"))
            val delivered = deliver(first.text("id"))
            assertEquals(third, workingTip())
            assertEquals("ahead", editor.expect(200, "$branch/git").text("workingState"))
            val next = submit(201, first.text("id"), third)
            assertEquals(first.text("id"), next.text("baseVersion"))
            val head = publish(first.text("id"), next).text("id")
            val current = deliver(head)
            assertEquals(current, workingTip())
            assertEquals("invalid_change_set", submit(422, head, current).text("code"))

            // A working ref that was deleted on the forge starts again when the same version is delivered once more.
            provider.git(repo, "push", "--quiet", "--delete", workRepo, workingRef)
            assertEquals(current, deliver(head))
            assertEquals(current, workingTip())

            // An editor who still works on the version before merges the published one, with la-gram's merge driver.
            provider.checkout(repo, workRepo, workingRef)
            provider.git(repo, "checkout", "--quiet", "--detach", delivered)
            val refused = submit(422, head, save("Web shop", "Web shop of the older version", "--force"))
            assertEquals("invalid_change_set", refused.text("code"))
            assertTrue(refused.text("message").contains("Merge the published branch into the working branch"), refused.text("message"))
            Files.writeString(Files.createDirectories(repo.resolve(".git/info")).resolve("attributes"), "$MODEL_FILE merge=la-gram\n")
            provider.git(repo, "-c", "merge.la-gram.driver=node \"$cli\" merge %O %A %B %P", "merge", "--quiet", "--no-edit", current)
            val merged = submit(201, head, push())
            val candidate = curator.rdf("${model.path}/reviews/${merged.text("id")}/rdf").decodeToString()
            for (name in listOf("Payments, first save", "Customer, second save", "Hosting, saved during the review",
                "Web shop of the older version")) assertTrue(candidate.contains("\"$name\"@en"), name)
        } }
    }

    private fun register(db: Connection, issuer: String, models: List<Model>) {
        db.autoCommit = false
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", TENANT, "Hosted Git qualification")
        mutate(db, "INSERT INTO workspaces (tenant_id, id, name, review_policy) VALUES (?, ?, ?, ?)",
            TENANT, WORKSPACE, "Hosted Git review", "four-eyes")
        val roles = mapOf("admin" to "administrator", "editor" to "editor", "git-editor" to "editor", "curator" to "curator",
            "viewer" to "viewer", "scoped-editor" to "editor", "scoped-curator" to "curator")
        for ((subject, role) in roles) {
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
            mutate(db, "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)",
                TENANT, WORKSPACE, issuer, subject, role)
        }
        for (model in models) {
            mutate(db, """INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
                VALUES (?, ?, ?, ?, ?, true, true)""", TENANT, model.id, WORKSPACE, "https://example.org/acme/shop/model", model.backend)
            for (subject in roles.keys) {
                val read = if (subject.startsWith("scoped-")) "{model,semantic}" else "{model,semantic,views,provenance}"
                mutate(db, """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
                    VALUES (?, ?, ?, ?, ?::text[], ?::text[])""", TENANT, model.id, issuer, subject, read, if (subject == "viewer") "{}" else read)
            }
        }
        db.commit()
    }

    private fun checkAudit(db: Connection, issuer: String, evidence: Map<Model, Proof>) {
        for ((model, proof) in evidence) {
            val records = auditRecords(db, issuer, model, proof.branchId)
            assertTrue(records.contains(listOf("model.git.ingest", "editor", model.seed, proof.reviewId)), records.toString())
            assertTrue(records.contains(listOf("model.review.publish", "curator", proof.version, proof.reviewId)), records.toString())
            assertTrue(records.contains(listOf("model.git.deliver", "curator", proof.version, null)), records.toString())
        }
    }

    private fun checkEditorsAudit(db: Connection, issuer: String, model: Model, proof: JsonNode) {
        val main = auditRecords(db, issuer, model, model.main)
        val workspaceReview = proof.text("workspaceReviewId")
        val workspaceVersion = proof.text("workspaceVersion")
        val mergedReview = proof.text("reviewId")
        val mergedVersion = proof.text("versionId")
        assertTrue(main.containsAll(listOf(
            listOf("model.change.submit", "editor", model.seed, workspaceReview),
            listOf("model.review.publish", "curator", workspaceVersion, workspaceReview),
            listOf("model.merge.preview", "editor", workspaceVersion, mergedReview),
            listOf("model.review.publish", "curator", mergedVersion, mergedReview),
            listOf("model.git.deliver", "curator", mergedVersion, null),
        )), main.toString())
        proof.get("adoption")?.let { adoption ->
            assertTrue(main.containsAll(listOf(
                listOf("model.change.submit", "admin", mergedVersion, adoption.text("reviewId")),
                listOf("model.review.publish", "curator", adoption.text("versionId"), adoption.text("reviewId")),
                listOf("model.git.deliver", "curator", adoption.text("versionId"), null),
            )), main.toString())
            // The work on the set's field: Workspace's change over the adopting version, and la-gram's commit over that.
            val element = proof.required("field").required("element")
            val edit = proof.required("field").required("edit")
            assertTrue(main.containsAll(listOf(
                listOf("model.change.submit", "admin", adoption.text("versionId"), element.text("reviewId")),
                listOf("model.review.publish", "curator", element.text("versionId"), element.text("reviewId")),
                listOf("model.git.deliver", "curator", element.text("versionId"), null),
                listOf("model.git.ingest", "git-editor", element.text("versionId"), edit.text("reviewId")),
                listOf("model.review.publish", "curator", edit.text("versionId"), edit.text("reviewId")),
                listOf("model.git.deliver", "curator", edit.text("versionId"), null),
            )), main.toString())
        }
        val work = auditRecords(db, issuer, model, proof.text("sourceBranch"))
        val gitReview = proof.text("gitReviewId")
        assertTrue(work.containsAll(listOf(
            listOf("model.git.ingest", "git-editor", model.seed, gitReview),
            listOf("model.review.publish", "curator", proof.text("sourceVersion"), gitReview),
        )), work.toString())
    }

    private fun auditRecords(db: Connection, issuer: String, model: Model, branch: String): List<List<String?>> =
        db.prepareStatement("""SELECT action, actor_subject, version_id, review_id FROM audit_events
            WHERE tenant_id = ? AND model_id = ? AND branch_id = ? AND actor_issuer = ? AND outcome = 'succeeded'
            ORDER BY id""").use { statement ->
            statement.setString(1, TENANT)
            statement.setString(2, model.id)
            statement.setString(3, branch)
            statement.setString(4, issuer)
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(listOf(rows.getString("action"), rows.getString("actor_subject"),
                    rows.getString("version_id"), rows.getString("review_id")))
            } }
        }

    private data class Model(val id: String, val backend: String, val main: String, val seed: String, val rdf: ByteArray,
                             val assetSha256: String, val remote: String = backend) {
        val path = "/api/v1/tenants/$TENANT/models/$id"
        val branches = "$path/branches"
        fun branch(id: String) = "$branches/$id"
        fun version(id: String) = "$path/versions/$id"
        fun rdf(id: String) = "${version(id)}/rdf"
    }

    private data class Proof(val branchId: String, val version: String, val reviewId: String, val rdf: ByteArray,
                             val delivery: JsonNode, val checkout: Path)

    private class GitProvider {
        val knownHosts = envPath("LINKED_ARCHI_TEST_GIT_KNOWN_HOSTS")
        val publisher = envPath("LINKED_ARCHI_TEST_GIT_PUBLISHER_KEY")
        val editor = envPath("LINKED_ARCHI_TEST_GIT_EDITOR_KEY")
        private val remotes = System.getenv("LINKED_ARCHI_TEST_GIT_REMOTES")?.let { json.readTree(it) }
        val externalForge = remotes != null
        private val port = if (externalForge) null else requiredEnvironment("LINKED_ARCHI_TEST_GIT_PORT").toInt().also {
            require(it in 1..65535)
        }

        fun remote(role: String, backend: String): String = remotes?.required(backend)?.text(role)
            ?: "ssh://git@127.0.0.1:$port/$role-$backend.git"

        fun git(repo: Path, vararg args: String, publisher: Boolean = false, successful: Boolean = true): ByteArray =
            command(repo, listOf("git", "-c", "user.name=Git fixture editor", "-c", "user.email=editor@example.org",
                "-c", "core.hooksPath=/dev/null", "-c", "protocol.allow=never", "-c", "protocol.ssh.allow=always") + args,
                if (publisher) this.publisher else editor, successful)

        fun gitText(repo: Path, vararg args: String) = git(repo, *args).decodeToString().trim()

        fun checkout(repo: Path, url: String, ref: String) {
            git(repo, "fetch", "--quiet", "--no-tags", url, ref)
            git(repo, "checkout", "--quiet", "--detach", "FETCH_HEAD")
        }

        fun tip(repo: Path, url: String, ref: String) = gitText(repo, "ls-remote", "--refs", url, ref).substringBefore('\t')

        fun checkWritePermissions(repo: Path, backend: String, workRef: String, workCommit: String,
                                  publishedRef: String, publishedCommit: String) {
            fun assertDenied(url: String, ref: String, expected: String, publisher: Boolean) {
                checkout(repo, url, ref)
                assertEquals(expected, gitText(repo, "rev-parse", "HEAD"))
                // A fast-forward probe makes a non-fast-forward rejection insufficient to pass this check.
                git(repo, "commit", "--quiet", "--allow-empty", "-m", "Qualification permission probe")
                git(repo, "push", "--", url, "HEAD:$ref", publisher = publisher, successful = false)
                assertEquals(expected, tip(repo, url, ref))
            }
            assertDenied(remote("published", backend), publishedRef, publishedCommit, publisher = false)
            assertDenied(remote("work", backend), workRef, workCommit, publisher = true)
        }

        fun addDivergentTip(repo: Path, model: Model, receipt: JsonNode) {
            val url = remote("published", model.backend)
            val ref = receipt.text("gitRef")
            checkout(repo, url, ref)
            git(repo, "commit", "--quiet", "--allow-empty", "-m", "Independent protected branch advance")
            git(repo, "push", "--quiet", url, "HEAD:$ref", publisher = true)
            assertNotEquals(receipt.text("gitCommit"), tip(repo, url, ref))
        }

        fun command(repo: Path, args: List<String>, identity: Path = editor, successful: Boolean = true): ByteArray {
            val ssh = listOf("ssh", "-F", "/dev/null", "-o", "BatchMode=yes", "-o", "ConnectTimeout=3", "-o", "IdentityAgent=none",
                "-o", "IdentitiesOnly=yes", "-o", "StrictHostKeyChecking=yes", "-o", "GlobalKnownHostsFile=/dev/null",
                "-o", "UserKnownHostsFile=\"$knownHosts\"", "-i", identity.toString()).joinToString(" ") { quoted(it) }
            val process = ProcessBuilder(args).directory(repo.toFile()).redirectErrorStream(true).apply {
                environment().apply {
                    keys.removeIf { it.startsWith("GIT_") }
                    put("GIT_SSH_COMMAND", ssh)
                    put("GIT_SSH_VARIANT", "ssh")
                    put("GIT_CONFIG_NOSYSTEM", "1")
                    put("GIT_CONFIG_GLOBAL", "/dev/null")
                    put("GIT_TERMINAL_PROMPT", "0")
                }
            }.start()
            try {
                assertTrue(process.waitFor(20, TimeUnit.SECONDS), "${args.first()} qualification command timed out")
                val output = process.inputStream.readAllBytes()
                assertEquals(successful, process.exitValue() == 0, output.decodeToString().take(1000))
                return output
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        }

        private fun quoted(value: String) = "'" + value.replace("'", "'\\''") + "'"
    }

    private companion object {
        const val TENANT = "hosted-git"
        const val WORKSPACE = "architecture"
        const val WORK = "git-review"
        const val MODEL_FILE = "model.trig"
        val json = JsonMapper.builder().build()

        fun expected(version: String) = mapOf("expectedHeadVersion" to version)
        fun sha(input: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input))
        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())
        fun requiredEnvironment(name: String): String = checkNotNull(System.getenv(name)) { "Set $name using make qualify-hosted-git" }
        fun envPath(name: String): Path = Path.of(requiredEnvironment(name)).toRealPath()
        fun platformFile(relative: String): Path = generateSequence(Path.of("").toAbsolutePath(), Path::getParent)
            .map { it.resolve(relative) }.first(Files::isRegularFile)

        fun checkHead(actor: HostedTestBrowser, branch: String, version: String) =
            assertEquals(version, actor.expect(200, branch).text("headVersion"))

        fun HostedTestBrowser.post(status: Int, path: String, body: Map<String, Any>, csrf: HostedCsrf): JsonNode =
            expect(status, path, "POST", json.writeValueAsString(body), csrf)

        fun HostedTestBrowser.rdf(path: String): ByteArray =
            expectResponse(200, path, headers = mapOf("Accept" to "application/trig")).body()
    }
}
