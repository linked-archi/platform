package org.linkedarchi.platform.hosted

import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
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
import org.testcontainers.postgresql.PostgreSQLContainer
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Tag("publication-recovery")
class HostedPublicationRecoveryIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `restart recovers the committed attempt once on Git and RDF4J`() {
        val codecEntry = Path.of(requiredEnvironment("LINKED_ARCHI_TEST_MODEL_CODEC")).toRealPath()
        val codec = CanonicalModelCodec(codecEntry)
        val rdf4j = HostedRdf4jTestEndpoint(requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_SERVER"),
            requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_REPOSITORY"))
        val gitRoot = temporary.resolve("git")
        val fixture = generateSequence(Path.of("").toAbsolutePath(), Path::getParent)
            .map { it.resolve("contracts/qualification/branch-interop/shop.trig") }.first(Files::isRegularFile)
        val input = Files.readString(fixture)
        val models = mapOf("git" to PublishedModelStore.git(gitRoot),
            "rdf4j" to PublishedModelStore.rdf4j(rdf4j.server, rdf4j.repository)).map { (backend, store) ->
            store.use {
                val id = "shop-$backend"
                val main = it.provisionNormalized(TENANT, id, input, "trig", codec, "la-gram-bundled")
                Model(id, backend, main.getValue("id") as String, main.getValue("headVersion") as String)
            }
        }
        val properties = arrayOf("--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.codec=$codecEntry",
            "--linked-archi.models.rdf4j.server=${rdf4j.server}", "--linked-archi.models.rdf4j.repository=${rdf4j.repository}")
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                val proofs = start(postgres, issuer, *properties).use { app ->
                    db(postgres).use {
                        register(it, issuer.issuerUri, models)
                        interruptAudit(it)
                    }
                    models.associateWith { interruptAndAdvance(app, postgres, issuer, it) }
                }
                db(postgres).use {
                    resumeAudit(it)
                    mutate(it, "UPDATE workspaces SET review_policy = 'optional' WHERE tenant_id = ? AND id = ?", TENANT, WORKSPACE)
                    // The outcome is recorded for a model that was removed after the publication, too (PD-30).
                    for (model in models) mutate(it, """UPDATE hosted_model_bindings
                        SET removed_at = CURRENT_TIMESTAMP, removed_by_issuer = ?, removed_by_subject = 'admin'
                        WHERE tenant_id = ? AND model_id = ?""", issuer.issuerUri, TENANT, model.id)
                }
                start(postgres, issuer, *properties).use { app ->
                    for ((model, proof) in proofs) db(postgres).use { db ->
                        assertEquals(proof.afterRecovery, awaitRecovery(db, model, proof.review))
                        mutate(db, """UPDATE hosted_model_bindings SET removed_at = NULL, removed_by_issuer = NULL, removed_by_subject = NULL
                            WHERE tenant_id = ? AND model_id = ?""", TENANT, model.id)
                    }
                    val recovery = app.getBean(HostedPublicationRecovery::class.java)
                    recovery.runBatch()
                    recovery.runBatch()
                    browser(app).use { admin ->
                        admin.login(issuer, "admin")
                        for ((model, proof) in proofs) {
                            val committed = proof.manifest.text("id")
                            assertEquals(proof.laterHead, admin.expect(200, model.branch).text("headVersion"))
                            assertEquals(proof.manifest, admin.expect(200, model.version(committed)))
                            assertArrayEquals(proof.rdf, admin.rdf(model.versionRdf(committed)))
                            db(postgres).use { assertEquals(proof.afterRecovery, audit(it, model, proof.review)) }
                        }
                    }
                }
            }
        }
    }

    private fun interruptAndAdvance(app: ConfigurableApplicationContext, postgres: PostgreSQLContainer,
                                    issuer: SyntheticOidcIssuer, model: Model): Proof = browser(app).use { editor ->
        browser(app).use { curator ->
            browser(app).use { admin ->
                val writerToken = editor.login(issuer, "editor")
                val curatorToken = curator.login(issuer, "curator")
                val adminToken = admin.login(issuer, "admin")
                val review = editor.post(201, model.changes, rename(model.seed, "Payments", "Recovered Payments"), writerToken)
                assertEquals("ready", review.text("state"))
                val reviewId = review.text("id")
                val rdf = curator.rdf("${model.review(reviewId)}/rdf")
                assertEquals(review.text("candidateSha256"), sha(rdf))

                val unproven = UUID.randomUUID()
                db(postgres).use { db ->
                    mutate(db, """INSERT INTO audit_events (operation_id, tenant_id, workspace_id, model_id,
                        review_id, actor_issuer, actor_subject, action, outcome)
                        VALUES (?::uuid, ?, ?, ?, ?, ?, 'curator', 'model.review.publish', 'started')""",
                        unproven.toString(), TENANT, WORKSPACE, model.id, reviewId, issuer.issuerUri)
                }
                val publish = "${model.review(reviewId)}/publish"
                val request = publishBody(review)
                assertEquals("unavailable", curator.post(503, publish, request, curatorToken).text("code"))
                val committed = admin.expect(200, model.branch).text("headVersion")
                assertNotEquals(model.seed, committed)
                val manifest = admin.expect(200, model.version(committed))
                assertEquals(review.text("candidateSha256"), manifest.text("sha256"))
                assertFalse(manifest.has("publicationOperationId"))
                assertArrayEquals(rdf, admin.rdf(model.versionRdf(committed)))

                val laterReview = editor.post(201, model.changes, rename(committed, "Recovered Payments", "Later Payments"), writerToken)
                val later = admin.post(201, "${model.review(laterReview.text("id"))}/publish", publishBody(laterReview), adminToken)
                assertEquals(committed, later.required("parents").get(0).asString())
                val laterHead = later.text("id")
                assertNotEquals(committed, laterHead)
                assertEquals(laterHead, admin.expect(200, model.branch).text("headVersion"))
                assertEquals(manifest, admin.post(201, publish, request, adminToken))

                val before = db(postgres).use { audit(it, model, reviewId) }
                assertEquals(4, before.size, before.toString())
                val started = Audit(unproven, issuer.issuerUri, "curator", WORKSPACE, reviewId, "started")
                val interrupted = started.copy(operation = before[1].operation, policy = "four-eyes", mode = "review")
                val retry = interrupted.copy(operation = before[2].operation, subject = "admin")
                assertNotEquals(unproven, interrupted.operation)
                assertEquals(listOf(started, interrupted, retry,
                    retry.copy(outcome = "repeated", branch = model.main, version = committed)), before)
                Proof(reviewId, before + interrupted.copy(outcome = "recovered", branch = model.main, version = committed),
                    manifest, rdf, laterHead)
            }
        }
    }

    private fun register(db: Connection, issuer: String, models: List<Model>) {
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", TENANT, "Publication recovery qualification")
        mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", TENANT, WORKSPACE, "Reviewed models")
        for ((subject, role) in mapOf("editor" to "editor", "curator" to "curator", "admin" to "administrator")) {
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
            mutate(db, """INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role)
                VALUES (?, ?, ?, ?, ?)""", TENANT, WORKSPACE, issuer, subject, role)
        }
        for (model in models) {
            mutate(db, """INSERT INTO hosted_model_bindings
                (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
                VALUES (?, ?, ?, ?, ?, true, true)""", TENANT, model.id, WORKSPACE, SHOP + "model", model.backend)
            for (subject in listOf("editor", "curator", "admin")) {
                mutate(db, """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
                    VALUES (?, ?, ?, ?, ?::text[], ?::text[])""", TENANT, model.id, issuer, subject, ALL_GRAPHS, ALL_GRAPHS)
            }
        }
    }

    private fun interruptAudit(db: Connection) = db.createStatement().use { statement ->
        // Force the durable state left by an interruption after the backend commits and before audit completion.
        statement.executeUpdate("""
            CREATE FUNCTION qualify_interrupt_publish_audit() RETURNS trigger LANGUAGE plpgsql AS $$
            BEGIN
                IF NEW.action = 'model.review.publish' AND NEW.actor_subject = 'curator'
                    AND NEW.outcome IN ('succeeded', 'failed', 'recovered') THEN
                    RAISE EXCEPTION 'qualification: publication audit unavailable';
                END IF;
                RETURN NEW;
            END;
            $$
        """.trimIndent())
        statement.executeUpdate("""
            CREATE TRIGGER qualify_interrupt_publish_audit BEFORE INSERT ON audit_events
            FOR EACH ROW EXECUTE FUNCTION qualify_interrupt_publish_audit()
        """.trimIndent())
    }

    private fun resumeAudit(db: Connection) = db.createStatement().use {
        it.executeUpdate("DROP TRIGGER qualify_interrupt_publish_audit ON audit_events")
        it.executeUpdate("DROP FUNCTION qualify_interrupt_publish_audit()")
    }

    private fun awaitRecovery(db: Connection, model: Model, review: String): List<Audit> {
        val started = System.nanoTime()
        val limit = Duration.ofSeconds(15).toNanos()
        do {
            val receipts = audit(db, model, review)
            if (receipts.any { it.outcome == "recovered" }) return receipts
            Thread.sleep(100)
        } while (System.nanoTime() - started < limit)
        return audit(db, model, review)
    }

    private fun audit(db: Connection, model: Model, review: String): List<Audit> =
        db.prepareStatement("""
            SELECT operation_id, actor_issuer, actor_subject, workspace_id, review_id, outcome, branch_id, version_id,
                   details->>'reviewPolicy' AS policy, details->>'mode' AS mode
            FROM audit_events WHERE tenant_id = ? AND model_id = ? AND review_id = ?
                AND action = 'model.review.publish' ORDER BY id
        """.trimIndent()).use { statement ->
            statement.setString(1, TENANT)
            statement.setString(2, model.id)
            statement.setString(3, review)
            statement.executeQuery().use { rows -> buildList {
                while (rows.next()) add(Audit(rows.getObject("operation_id", UUID::class.java), rows.getString("actor_issuer"),
                    rows.getString("actor_subject"), rows.getString("workspace_id"), rows.getString("review_id"),
                    rows.getString("outcome"), rows.getString("branch_id"), rows.getString("version_id"),
                    rows.getString("policy"), rows.getString("mode")))
            } }
        }

    private data class Model(val id: String, val backend: String, val main: String, val seed: String) {
        private val path = "/api/v1/tenants/$TENANT/models/$id"
        val branch = "$path/branches/$main"
        val changes = "$branch/change-sets"
        fun review(id: String) = "$path/reviews/$id"
        fun version(id: String) = "$path/versions/$id"
        fun versionRdf(id: String) = "${version(id)}/rdf"
    }

    private data class Audit(val operation: UUID, val issuer: String, val subject: String, val workspace: String,
                             val review: String, val outcome: String, val branch: String? = null, val version: String? = null,
                             val policy: String? = null, val mode: String? = null)
    private data class Proof(val review: String, val afterRecovery: List<Audit>, val manifest: JsonNode,
                             val rdf: ByteArray, val laterHead: String)

    private companion object {
        const val TENANT = "qualify-publication-recovery"
        const val WORKSPACE = "reviewed"
        const val SHOP = "https://example.org/acme/shop/"
        const val ALL_GRAPHS = "{model,semantic,views,provenance}"
        val json: JsonMapper = JsonMapper.builder().build()

        fun sha(input: ByteArray) = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input))
        fun rename(base: String, old: String, new: String) =
            mapOf("baseVersion" to base, "origin" to "workspace", "removed" to label(old), "added" to label(new))
        fun label(value: String): Map<String, String> {
            val trig = """<${SHOP}graph/semantic> { <${SHOP}payments> <http://www.w3.org/2004/02/skos/core#prefLabel> "$value"@en . }"""
            return mapOf("trig" to trig, "sha256" to sha(trig.toByteArray()))
        }
        fun publishBody(review: JsonNode) =
            mapOf("expectedHeadVersion" to review.text("targetVersion"), "candidateSha256" to review.text("candidateSha256"))
        fun HostedTestBrowser.post(status: Int, path: String, body: Map<String, Any>, csrf: HostedCsrf) =
            expect(status, path, "POST", json.writeValueAsString(body), csrf)
        fun HostedTestBrowser.rdf(path: String) =
            expectResponse(200, path, headers = mapOf("Accept" to "application/trig")).body()
        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())
        fun requiredEnvironment(name: String): String =
            checkNotNull(System.getenv(name)) { "Set $name using make qualify-publication-recovery" }
    }
}
