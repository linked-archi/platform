package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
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
import org.springframework.context.ConfigurableApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Tag("source-refresh")
class HostedSourceRefreshIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `reviewed refreshes reconcile against the prior source version on both stores`() {
        val codecEntry = Path.of(requiredEnvironment("LINKED_ARCHI_TEST_MODEL_CODEC")).toRealPath()
        val codec = CanonicalModelCodec(codecEntry)
        val rdf4j = HostedRdf4jTestEndpoint(requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_SERVER"),
            requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_REPOSITORY"))
        val gitRoot = temporary.resolve("git")
        val fixture = generateSequence(Path.of("").toAbsolutePath(), Path::getParent)
            .map { it.resolve("contracts/qualification/branch-interop/shop.trig") }.first(Files::isRegularFile)
        val input = Files.readString(fixture)
        val models = mapOf(
            "git" to PublishedModelStore.git(gitRoot),
            "rdf4j" to PublishedModelStore.rdf4j(rdf4j.server, rdf4j.repository),
        ).map { (backend, store) ->
            store.use {
                val id = "shop-$backend"
                val branch = it.provisionNormalized(TENANT, id, input, "trig", codec, "la-gram-bundled")
                val seed = branch.getValue("headVersion") as String
                val stored = checkNotNull(it.version(TENANT, id, seed))
                Model(id, backend, branch.getValue("id") as String,
                    Published(json.valueToTree(stored.manifest), stored.trig.toByteArray()))
            }
        }
        val properties = arrayOf("--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.codec=$codecEntry",
            "--linked-archi.models.rdf4j.server=${rdf4j.server}", "--linked-archi.models.rdf4j.repository=${rdf4j.repository}")
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                val evidence = start(postgres, issuer, *properties).use { app ->
                    db(postgres).use { register(it, issuer.issuerUri, models) }
                    models.associateWith { model ->
                        qualify(app, issuer, model,
                            bind = { source ->
                                db(postgres).use {
                                    mutate(it, "UPDATE hosted_model_bindings SET source_branch_id = ? WHERE tenant_id = ? AND model_id = ?",
                                        source, TENANT, model.id)
                                }
                            },
                            setAdminScope = { roles ->
                                db(postgres).use {
                                    mutate(it, """UPDATE hosted_model_graph_grants SET read_roles = ?::text[], write_roles = ?::text[]
                                        WHERE tenant_id = ? AND model_id = ? AND issuer = ? AND subject = 'admin'""",
                                        roles, roles, TENANT, model.id, issuer.issuerUri)
                                }
                            })
                    }
                }
                start(postgres, issuer, *properties).use { app ->
                    browser(app).use { viewer ->
                        viewer.login(issuer, "viewer")
                        evidence.forEach { (model, proof) ->
                            checkHead(viewer, model.branch(model.main), proof.merged.id)
                            checkHead(viewer, model.branch(proof.source), proof.refreshes.last().version.id)
                            checkHead(viewer, model.branch(proof.unrelated), model.seed.id)
                            for (version in listOf(model.seed) + proof.history) {
                                assertEquals(version.manifest, viewer.expect(200, model.version(version.id)))
                                assertArrayEquals(version.rdf, viewer.rdf(model.rdf(version.id)))
                            }
                            db(postgres).use { checkAudit(it, issuer.issuerUri, model, proof) }
                        }
                    }
                }
            }
        }
    }

    private fun qualify(
        app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, model: Model,
        bind: (String) -> Unit, setAdminScope: (String) -> Unit,
    ): Proof = Actors(app, issuer).use { actors ->
        val admin = actors["admin"]
        val writer = actors["editor"]
        val curator = actors["curator"]
        val viewer = actors["viewer"]
        val seed = model.seed
        val source = writer.post(201, model.branches, branchBody("source-snapshots", seed.id)).text("id")
        val unrelated = writer.post(201, model.branches, branchBody("independent", seed.id)).text("id")
        val sourceEndpoint = "${model.branch(source)}/source-refresh"
        val sourceChange = rename(seed.id, "payments", "Payments", "Unapproved source edit")
        val preBindingReview = writer.post(201, model.changes(source), sourceChange)
        val firstSnapshot = replaceLabel(seed.rdf.decodeToString(), "Web shop", FIRST_SOURCE_LABEL)
        val firstBody = refreshBody(seed.id, "source-001", firstSnapshot)
        admin.error(404, "not_found", sourceEndpoint, firstBody)
        bind(source)

        browser(app).use { anonymous -> anonymous.expectResponse(401, sourceEndpoint, "POST", json.writeValueAsString(firstBody)) }
        admin.browser.expectResponse(403, sourceEndpoint, "POST", json.writeValueAsString(firstBody))
        writer.error(403, "forbidden", sourceEndpoint, firstBody)
        viewer.error(403, "forbidden", sourceEndpoint, firstBody)
        actors["scoped-editor"].post(403, sourceEndpoint, firstBody)
        setAdminScope("{model,semantic,views}")
        try {
            admin.error(403, "forbidden_graph", sourceEndpoint, firstBody)
        } finally {
            setAdminScope(ALL_GRAPHS)
        }
        admin.post(404, "${model.branch(model.main)}/source-refresh", firstBody)
        writer.post(403, model.changes(source), sourceChange)
        curator.post(403, model.publish(preBindingReview.text("id")), publishBody(preBindingReview))
        admin.error(422, "invalid_change_set", sourceEndpoint, firstBody + ("snapshot" to part(firstSnapshot, "0".repeat(64))))
        val undeclared = firstSnapshot + "\n<urn:unregistered> { <urn:s> <urn:p> <urn:o> . }"
        admin.post(422, sourceEndpoint, refreshBody(seed.id, "source-001", undeclared))
        checkHead(viewer.browser, model.branch(source), seed.id)
        checkHead(viewer.browser, model.branch(model.main), seed.id)

        val workspaceReview = writer.post(201, model.changes(model.main), change(seed.id,
            label("payments", "Payments") + placement("440"), label("payments", APPROVED_LABEL) + placement("470")))
        val approved = publish(curator, model, workspaceReview)
        assertModelEdits(approved, sourceLabel = "Web shop")

        val first = proposeSource(admin, curator, viewer, model, source, seed.id, approved.id,
            "source-001", firstSnapshot, issuer.issuerUri)
        assertFalseLabel(first.version, APPROVED_LABEL)
        admin.error(409, "head_changed", sourceEndpoint, firstBody)
        admin.error(409, "already_integrated", sourceEndpoint,
            refreshBody(first.version.id, "same-content", first.version.rdf.decodeToString()))
        val scopedVersion = actors["scoped-editor"].browser.expect(200, model.version(first.version.id))
        assertFalse(scopedVersion.has("sourceRefresh"))
        writer.post(403, "${model.branch(source)}/merges", mergeBody(first.version.id, model.main, approved.id))
        val firstMerge = writer.post(201, "${model.branch(model.main)}/merges", mergeBody(approved.id, source, first.version.id))
        assertEquals(seed.id, firstMerge.text("baseVersion"))
        val mergedOnce = publish(curator, model, firstMerge)
        assertModelEdits(mergedOnce, FIRST_SOURCE_LABEL)

        val secondSnapshot = replaceLabel(replaceLabel(first.version.rdf.decodeToString(), FIRST_SOURCE_LABEL, SECOND_SOURCE_LABEL),
            "Payments", CONFLICTING_LABEL)
        val second = proposeSource(admin, curator, viewer, model, source, first.version.id, mergedOnce.id,
            "source-002", secondSnapshot, issuer.issuerUri)
        val conflicted = writer.post(201, "${model.branch(model.main)}/merges", mergeBody(mergedOnce.id, source, second.version.id))
        assertEquals("conflicted", conflicted.text("state"))
        assertEquals(first.version.id, conflicted.text("baseVersion"))
        assertTrue(conflicted.required("conflicts").values().any { row ->
            row.text("subject") == SHOP + "payments" && row.text("graph") == SHOP + "graph/semantic"
        })
        val conflictId = conflicted.text("id")
        curator.browser.expectResponse(409, model.reviewRdf(conflictId), headers = TRIG)
        curator.error(409, "merge_conflict", model.publish(conflictId),
            mapOf("expectedHeadVersion" to mergedOnce.id, "candidateSha256" to sha(mergedOnce.rdf)))
        checkHead(viewer.browser, model.branch(model.main), mergedOnce.id)
        checkHead(viewer.browser, model.branch(source), second.version.id)

        val groups = conflicted.required("resolution").required("groups").values()
        assertTrue(groups.isNotEmpty())
        val resolved = writer.post(201, "${model.review(conflictId)}/resolve", mapOf(
            "expectedHeadVersion" to mergedOnce.id, "expectedSourceHeadVersion" to second.version.id,
            "choices" to groups.map { mapOf("id" to it.text("id"), "side" to "target") },
        ))
        assertEquals(conflictId, resolved.text("resolvedFrom"))
        val merged = publish(curator, model, resolved)
        assertModelEdits(merged, SECOND_SOURCE_LABEL)
        assertFalseLabel(merged, CONFLICTING_LABEL)
        checkHead(viewer.browser, model.branch(source), second.version.id)
        checkHead(viewer.browser, model.branch(unrelated), seed.id)
        Proof(source, unrelated, preBindingReview.text("id"), merged, listOf(first, second),
            listOf(approved, first.version, mergedOnce, second.version, merged))
    }

    private fun proposeSource(admin: Actor, curator: Actor, viewer: Actor, model: Model, source: String, prior: String,
                              currentMain: String, revision: String, trig: String, issuer: String): Refresh {
        val review = admin.post(201, "${model.branch(source)}/source-refresh", refreshBody(prior, revision, trig))
        val id = review.text("id")
        assertEquals("import", review.text("origin"))
        assertEquals(source, review.text("branchId"))
        assertEquals(prior, review.text("baseVersion"))
        assertEquals("oidc-" + sha(json.writeValueAsBytes(listOf(issuer, "admin"))), review.text("authorId"))
        val metadata = review.required("sourceRefresh")
        assertEquals(revision, metadata.text("revision"))
        assertEquals(sha(trig.toByteArray()), metadata.text("sha256"))
        checkHead(viewer.browser, model.branch(source), prior)
        checkHead(viewer.browser, model.branch(model.main), currentMain)
        admin.error(403, "review_policy", model.publish(id), publishBody(review))
        val published = publish(curator, model, review)
        assertEquals(metadata, published.manifest.required("sourceRefresh"))
        checkHead(viewer.browser, model.branch(source), published.id)
        checkHead(viewer.browser, model.branch(model.main), currentMain)
        return Refresh(id, prior, published)
    }

    private fun publish(curator: Actor, model: Model, review: JsonNode): Published {
        assertEquals("ready", review.text("state"))
        val reviewId = review.text("id")
        val rdf = curator.browser.rdf(model.reviewRdf(reviewId))
        assertEquals(review.text("candidateSha256"), sha(rdf))
        val version = curator.post(201, model.publish(reviewId), publishBody(review))
        assertEquals(sha(rdf), version.text("sha256"))
        assertEquals(listOf(review.text("targetVersion")) + listOfNotNull(review.get("sourceVersion")?.stringValue()),
            version.required("parents").values().map { it.stringValue() })
        assertEquals(model.seed.manifest.required("assetBundle"), version.required("assetBundle"))
        assertEquals(model.seed.manifest.required("graphs"), version.required("graphs"))
        assertEquals(model.seed.manifest.text("modelIri"), version.text("modelIri"))
        assertArrayEquals(rdf, curator.browser.rdf(model.rdf(version.text("id"))))
        return Published(version, rdf)
    }

    private fun register(db: Connection, issuer: String, models: List<Model>) {
        db.autoCommit = false
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", TENANT, "Source refresh qualification")
        mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", TENANT, WORKSPACE, "Source refresh")
        val roles = mapOf("admin" to "administrator", "editor" to "editor", "curator" to "curator",
            "viewer" to "viewer", "scoped-editor" to "editor")
        for ((subject, role) in roles) {
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
            mutate(db, "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)",
                TENANT, WORKSPACE, issuer, subject, role)
        }
        for (model in models) {
            mutate(db, """INSERT INTO hosted_model_bindings
                (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
                VALUES (?, ?, ?, ?, ?, true, true)""", TENANT, model.id, WORKSPACE, SHOP + "model", model.backend)
            for (subject in roles.keys) {
                val read = if (subject == "scoped-editor") "{model,semantic,views}" else ALL_GRAPHS
                val write = if (subject == "viewer") "{}" else read
                mutate(db, """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
                    VALUES (?, ?, ?, ?, ?::text[], ?::text[])""", TENANT, model.id, issuer, subject, read, write)
            }
        }
        db.commit()
    }

    private fun checkAudit(db: Connection, issuer: String, model: Model, proof: Proof) {
        db.prepareStatement("""SELECT action, actor_subject, version_id, review_id FROM audit_events
            WHERE tenant_id = ? AND model_id = ? AND branch_id = ? AND actor_issuer = ? AND outcome = 'succeeded'
            ORDER BY id""").use { statement ->
            statement.setString(1, TENANT)
            statement.setString(2, model.id)
            statement.setString(3, proof.source)
            statement.setString(4, issuer)
            val receipts = statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(listOf(rows.getString("action"), rows.getString("actor_subject"),
                    rows.getString("version_id"), rows.getString("review_id")))
            } }
            val beforeBinding = listOf(
                listOf("model.branch.create", "editor", model.seed.id, null),
                listOf("model.change.submit", "editor", model.seed.id, proof.preBindingReview),
            )
            val refreshReceipts = proof.refreshes.flatMap { refresh -> listOf(
                listOf("model.source.refresh", "admin", refresh.prior, refresh.review),
                listOf("model.review.publish", "curator", refresh.version.id, refresh.review),
            ) }
            assertEquals(beforeBinding + refreshReceipts, receipts)
        }
    }

    private class Actors(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer) : AutoCloseable {
        private val sessions = listOf("admin", "editor", "curator", "viewer", "scoped-editor").associateWith { subject ->
            val client = browser(app)
            Actor(client, client.login(issuer, subject))
        }
        operator fun get(subject: String) = sessions.getValue(subject)
        override fun close() = sessions.values.forEach { it.browser.close() }
    }

    private data class Actor(val browser: HostedTestBrowser, val csrf: HostedCsrf) {
        fun post(status: Int, path: String, body: Map<String, Any>): JsonNode =
            browser.expect(status, path, "POST", json.writeValueAsString(body), csrf)
        fun error(status: Int, code: String, path: String, body: Map<String, Any>) =
            assertEquals(code, post(status, path, body).text("code"))
    }

    private data class Model(val id: String, val backend: String, val main: String, val seed: Published) {
        private val path = "/api/v1/tenants/$TENANT/models/$id"
        val branches = "$path/branches"
        fun branch(id: String) = "$branches/$id"
        fun changes(branch: String) = "${branch(branch)}/change-sets"
        fun version(id: String) = "$path/versions/$id"
        fun rdf(id: String) = "${version(id)}/rdf"
        fun review(id: String) = "$path/reviews/$id"
        fun reviewRdf(id: String) = "${review(id)}/rdf"
        fun publish(id: String) = "${review(id)}/publish"
    }

    private data class Published(val manifest: JsonNode, val rdf: ByteArray) {
        val id: String get() = manifest.text("id")
    }
    private data class Refresh(val review: String, val prior: String, val version: Published)
    private data class Proof(val source: String, val unrelated: String, val preBindingReview: String, val merged: Published,
                             val refreshes: List<Refresh>, val history: List<Published>)

    private companion object {
        const val TENANT = "qualify-refresh"
        const val WORKSPACE = "reviewed"
        const val SHOP = "https://example.org/acme/shop/"
        const val ALL_GRAPHS = "{model,semantic,views,provenance}"
        const val APPROVED_LABEL = "Approved Workspace Payments"
        const val FIRST_SOURCE_LABEL = "First Source Storefront"
        const val SECOND_SOURCE_LABEL = "Second Source Storefront"
        const val CONFLICTING_LABEL = "Incoming Payments"
        const val LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel"
        const val BOUNDS_X = "https://meta.linked.archi/core-vis#bounds-x"
        const val DOUBLE = "http://www.w3.org/2001/XMLSchema#double"
        val json: JsonMapper = JsonMapper.builder().build()
        val TRIG = mapOf("Accept" to "application/trig")

        fun assertModelEdits(version: Published, sourceLabel: String) {
            val rdf = version.rdf.decodeToString()
            assertTrue(rdf.contains("\"$APPROVED_LABEL\"@en"))
            assertTrue(rdf.contains("\"$sourceLabel\"@en"))
            assertTrue(rdf.contains("\"470\"^^xsd:double"), "The reviewed diagram position must survive the refresh")
            assertTrue(rdf.contains("shop-fixture-import"), "The original import provenance must survive the refresh")
        }
        fun assertFalseLabel(version: Published, label: String) =
            assertFalse(version.rdf.decodeToString().contains("\"$label\"@en"), "Unexpected label $label in ${version.id}")
        fun replaceLabel(trig: String, old: String, new: String): String {
            val literal = "\"$old\"@en"
            val at = trig.indexOf(literal)
            check(at >= 0 && at == trig.lastIndexOf(literal)) { "Expected a unique label: $old" }
            return trig.replaceRange(at, at + literal.length, "\"$new\"@en")
        }
        fun checkHead(browser: HostedTestBrowser, path: String, version: String) =
            assertEquals(version, browser.expect(200, path).text("headVersion"))
        fun branchBody(name: String, version: String) = mapOf("name" to name, "fromVersion" to version)
        fun mergeBody(target: String, source: String, version: String) =
            mapOf("expectedHeadVersion" to target, "sourceBranchId" to source, "sourceVersion" to version)
        fun publishBody(review: JsonNode) =
            mapOf("expectedHeadVersion" to review.text("targetVersion"), "candidateSha256" to review.text("candidateSha256"))
        fun refreshBody(expected: String, revision: String, trig: String) =
            mapOf("expectedHeadVersion" to expected, "sourceRevision" to revision, "snapshot" to part(trig))
        fun part(trig: String, checksum: String = sha(trig.toByteArray())) = mapOf("trig" to trig, "sha256" to checksum)
        fun change(base: String, removed: String, added: String) =
            mapOf("baseVersion" to base, "origin" to "workspace", "removed" to part(removed), "added" to part(added))
        fun rename(base: String, entity: String, old: String, new: String) = change(base, label(entity, old), label(entity, new))
        fun label(entity: String, value: String) = statement("semantic", entity, LABEL, "\"$value\"@en")
        fun placement(x: String) = statement("views", "node-payments", BOUNDS_X, "\"$x\"^^<$DOUBLE>")
        fun statement(graph: String, entity: String, predicate: String, value: String) =
            "<${SHOP}graph/$graph> { <$SHOP$entity> <$predicate> $value . }\n"
        fun HostedTestBrowser.rdf(path: String) = expectResponse(200, path, headers = TRIG).body()
        fun sha(input: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input))
        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())
        fun requiredEnvironment(name: String): String =
            checkNotNull(System.getenv(name)) { "Set $name using make qualify-source-refresh" }
    }
}
