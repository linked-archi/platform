package org.linkedarchi.platform.hosted

import java.net.URLEncoder
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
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
import org.linkedarchi.platform.hosted.HostedTestRuntime.postgres
import org.linkedarchi.platform.hosted.HostedTestRuntime.start
import org.springframework.context.ConfigurableApplicationContext
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

@Tag("hosted-editing")
class HostedEditingIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `OIDC editing enforces scope and reviews before publishing into both stores`() {
        val codecEntry = envPath("LINKED_ARCHI_TEST_MODEL_CODEC")
        val studio = envPath("LINKED_ARCHI_TEST_STUDIO_FIXTURE")
        val bundles = studio.resolve("bundles")
        val authored = json.readTree(Files.readAllBytes(studio.resolve("studio-qualification.json")))
        val codec = CanonicalModelCodec(codecEntry, bundles)
        val rdf4j = HostedRdf4jTestEndpoint(requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_SERVER"),
            requiredEnvironment("LINKED_ARCHI_TEST_RDF4J_REPOSITORY"))
        val gitRoot = temporary.resolve("git")
        val models = listOf("git", "rdf4j").flatMap { backend ->
            val store = if (backend == "git") PublishedModelStore.git(gitRoot)
                else PublishedModelStore.rdf4j(rdf4j.server, rdf4j.repository)
            store.use {
                listOf(
                    provision(store, codec, backend, "reviewed", "shop", shopFixture(), "la-gram-bundled"),
                    provision(store, codec, backend, "self-publish", "studio", Files.readString(studio.resolve("studio-shop.trig")),
                        authored.text("bundleId")),
                )
            }
        }
        val properties = arrayOf("--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.rdf4j.server=${rdf4j.server}",
            "--linked-archi.models.rdf4j.repository=${rdf4j.repository}", "--linked-archi.models.codec=$codecEntry",
            "--linked-archi.models.bundle-directory=$bundles")
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                val published = start(postgres, issuer, *properties).use { app ->
                    db(postgres).use { seedRegistry(it, issuer.issuerUri, models) }
                    models.associateWith { model ->
                        if (model.workspace == "reviewed") {
                            qualifyReview(app, issuer, model, enableEditing = { enabled ->
                                db(postgres).use {
                                    mutate(it, "UPDATE hosted_model_bindings SET editing_enabled = ?::boolean WHERE tenant_id = ? AND model_id = ?",
                                        enabled, TENANT, model.id)
                                }
                            }, setCuratorWriteScope = { roles ->
                                db(postgres).use {
                                    mutate(it, """UPDATE hosted_model_graph_grants SET write_roles = ?::text[]
                                        WHERE tenant_id = ? AND model_id = ? AND issuer = ? AND subject = 'curator'""",
                                        roles, TENANT, model.id, issuer.issuerUri)
                                }
                            })
                        } else qualifyStudio(app, issuer, model, authored.text("fieldIri"))
                    }.also {
                        assertAudit(db(postgres).use(::audit), models, it, issuer.issuerUri)
                    }
                }
                val events = db(postgres).use(::audit)
                start(postgres, issuer, *properties).use { app ->
                    browser(app).use { viewer ->
                        viewer.login(issuer, "viewer")
                        for ((model, version) in published) {
                            checkHead(viewer, model.mainPath, version.id)
                            // The changes to the shop named other things only, and its versions still record its name.
                            assertEquals(if (model.workspace == "reviewed") SHOP_NAME else NEW_NAME, listedName(viewer, model))
                            assertArrayEquals(version.rdf, viewer.rdf(200, model.rdf(version.id)))
                            assertArrayEquals(model.seedRdf, viewer.rdf(200, model.rdf(model.seed)))
                        }
                    }
                    browser(app).use { editor ->
                        val csrf = editor.login(issuer, "editor")
                        db(postgres).use {
                            mutate(it, "DELETE FROM workspace_memberships WHERE tenant_id = ? AND workspace_id = ? AND issuer = ? AND subject = ?",
                                TENANT, "reviewed", issuer.issuerUri, "editor")
                        }
                        assertEquals("editor", editor.expect(200, "/api/v1/session").text("subject"))
                        for (model in models.filter { it.workspace == "reviewed" }) {
                            editor.expect(404, model.mainPath)
                            editor.post(404, model.changes(model.main), change(published.getValue(model).id, "", ""), csrf)
                        }
                    }
                    browser(app).use { scoped ->
                        scoped.login(issuer, "scoped-editor")
                        for (model in models.filter { it.workspace == "reviewed" }) {
                            db(postgres).use {
                                mutate(it, "DELETE FROM hosted_model_graph_grants WHERE tenant_id = ? AND model_id = ? AND issuer = ? AND subject = ?",
                                    TENANT, model.id, issuer.issuerUri, "scoped-editor")
                            }
                            scoped.expect(404, model.mainPath)
                            scoped.rdf(404, model.rdf(published.getValue(model).id))
                        }
                    }
                }
                assertEquals(events, db(postgres).use(::audit))
            }
        }
    }

    private fun qualifyReview(
        app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, model: RegisteredModel, enableEditing: (String) -> Unit,
        setCuratorWriteScope: (String) -> Unit,
    ): PublishedVersion = BrowserActors(app, issuer, listOf("viewer", "analyst", "editor", "scoped-editor", "curator",
        "scoped-curator", "admin", "outsider")).use { actors ->
        val viewer = actors["viewer"]
        val editor = actors["editor"]
        val scopedEditor = actors["scoped-editor"]
        val curator = actors["curator"]
        val scopedCurator = actors["scoped-curator"]
        val admin = actors["admin"]
        val outsider = actors["outsider"]
        val initial = rename(model.seed, "Payments", "Proposed Payments")
        browser(app).use { it.expect(401, model.mainPath) }
        editor.browser.expectResponse(403, model.changes(model.main), "POST", json.writeValueAsString(initial))
        editor.browser.expectResponse(403, model.changes(model.main), "POST", json.writeValueAsString(initial), csrf = curator.csrf)
        outsider.post(404, model.changes(model.main), initial)
        outsider.post(404, model.changes(model.main).replace("/tenants/$TENANT/", "/tenants/another/"), initial)
        viewer.error(403, "forbidden", model.changes(model.main), initial)
        actors["analyst"].error(403, "forbidden", model.branches, mapOf("name" to "denied", "fromVersion" to model.seed))
        enableEditing("false")
        try {
            editor.post(403, model.changes(model.main), initial)
        } finally {
            enableEditing("true")
        }

        assertScopedVersion(scopedEditor, model, model.seed)
        scopedEditor.error(403, "forbidden_graph", model.changes(model.main),
            rename(model.seed, "Payments", "Must not land", provenanceClaim))
        editor.error(422, "invalid_change_set", model.changes(model.main), initial + mapOf(
            "added" to mapOf("trig" to statement("semantic", "payments", LABEL, "\"Forged\"@en"), "sha256" to ZERO),
        ))
        editor.error(422, "invalid_change_set", model.changes(model.main), initial + ("baseVersion" to 7))
        editor.post(422, model.changes(model.main), change(model.seed, "", "<urn:unregistered> { <urn:s> <urn:p> <urn:o> . }"))
        checkHead(viewer.browser, model.mainPath, model.seed)
        assertArrayEquals(model.seedRdf, viewer.browser.rdf(200, model.rdf(model.seed)))

        val inbox = "${model.mainPath}/reviews"
        browser(app).use { it.expect(401, inbox) }
        outsider.browser.expect(404, inbox)
        curator.browser.expect(404, inbox.replace("/tenants/$TENANT/", "/tenants/another/"))
        curator.browser.expect(404, "${model.branches}/unknown/reviews")
        val scoped = scopedEditor.post(201, model.changes(model.main), initial + ("message" to "Update the Payments name"))
        val scopedReview = scoped.text("id")
        assertEquals(actorId(issuer.issuerUri, "scoped-editor"), scoped.text("authorId"))
        assertEquals("workspace", scoped.text("origin"))
        assertEquals("ready", scoped.text("state"))
        assertTrue(scoped.path("findings").isMissingNode || scoped.path("findings").isEmpty)
        editor.browser.expect(404, model.review(scopedReview))
        outsider.browser.expect(404, model.review(scopedReview))
        for (actor in listOf(editor, viewer, actors["analyst"])) {
            assertTrue(actor.browser.expect(200, inbox).path("reviews").isEmpty)
        }
        for (actor in listOf(scopedEditor, curator)) {
            val item = actor.browser.expect(200, inbox).required("reviews").values().single()
            assertEquals(scopedReview, item.text("id"))
            assertEquals("ready", item.text("state"))
            assertEquals("Update the Payments name", item.text("message"))
            assertEquals(scoped.text("createdAt"), item.text("createdAt"))
            assertEquals(setOf("id", "state", "branchId", "targetVersion", "origin", "authorId", "authorName", "message", "createdAt"),
                item.propertyNames().toSet())
        }
        val projected = scopedEditor.browser.rdf(200, model.reviewRdf(scopedReview))
        assertFalse(projected.decodeToString().contains("shop-fixture-import"))
        assertEquals(sha(projected), scoped.text("candidateSha256"))
        val complete = scopedCurator.browser.expect(200, model.review(scopedReview))
        val originalCandidate = scopedCurator.browser.rdf(200, model.reviewRdf(scopedReview))
        assertNotEquals(scoped.text("candidateSha256"), complete.text("candidateSha256"))
        assertEquals(sha(originalCandidate), complete.text("candidateSha256"))
        scopedEditor.error(403, "forbidden", model.publish(scopedReview), publishBody(complete))
        scopedCurator.error(409, "candidate_mismatch", model.publish(scopedReview), publishBody(scoped))
        val first = publish(scopedCurator, model, complete)
        checkHead(viewer.browser, model.mainPath, first.id)

        val source = editor.post(201, model.branches, mapOf("name" to "future", "fromVersion" to first.id))
        val sourceId = source.text("id")
        assertNotEquals(model.main, sourceId)
        val mainChanges = rename(first.id, "Proposed Payments", "Reviewed Payments", provenanceClaim)
        val ready = editor.post(201, model.changes(model.main), mainChanges)
        val alternate = curator.post(201, model.changes(model.main), rename(first.id, "Proposed Payments", "Stale Payments"))
        assertEquals(actorId(issuer.issuerUri, "editor"), ready.text("authorId"))
        assertEquals("Example Editor", ready.text("authorName"))
        assertEquals("ready", ready.text("state"))
        checkHead(viewer.browser, model.mainPath, first.id)
        curator.error(403, "review_policy", model.publish(alternate.text("id")), publishBody(alternate))
        scopedCurator.error(403, "forbidden_graph", model.publish(ready.text("id")), publishBody(ready))
        setCuratorWriteScope("{semantic}")
        try {
            assertEquals(ready.text("candidateSha256"), curator.browser.expect(200, model.review(ready.text("id"))).text("candidateSha256"))
            curator.error(403, "forbidden_graph", model.publish(ready.text("id")), publishBody(ready))
            checkHead(viewer.browser, model.mainPath, first.id)
        } finally {
            setCuratorWriteScope("{model,semantic,views,provenance}")
        }
        val published = publish(curator, model, ready)
        assertEquals(published.id, admin.post(201, model.publish(ready.text("id")), publishBody(ready)).text("id"))
        val states = curator.browser.expect(200, inbox).path("reviews").values().associate { it.text("id") to it.text("state") }
        assertEquals("published", states[scopedReview])
        assertEquals("published", states[ready.text("id")])
        assertEquals("stale", states[alternate.text("id")])
        assertTrue(curator.browser.expect(200, "${model.branches}/$sourceId/reviews").path("reviews").isEmpty)
        assertTrue(published.rdf.decodeToString().contains("client-claimed-publisher"))
        assertTrue(published.rdf.decodeToString().contains("shop-fixture-import"))
        assertFalse(originalCandidate.decodeToString().contains("client-claimed-publisher"))
        admin.error(409, "head_changed", model.publish(alternate.text("id")), publishBody(alternate))
        editor.error(409, "head_changed", model.changes(model.main), mainChanges)
        checkHead(viewer.browser, model.mainPath, published.id)
        checkHead(viewer.browser, "${model.branches}/$sourceId", first.id)
        assertHistory(viewer, scopedEditor, model, first.id, published.id)

        val sourceReview = editor.post(201, model.changes(sourceId), rename(first.id, "Proposed Payments", "Divergent Payments"))
        val sourcePublished = publish(curator, model, sourceReview)
        val conflict = editor.post(201, "${model.mainPath}/merges", mapOf(
            "sourceBranchId" to sourceId, "sourceVersion" to sourcePublished.id, "expectedHeadVersion" to published.id,
        ))
        assertEquals("conflicted", conflict.text("state"))
        assertTrue(conflict.required("conflicts").values().any { row ->
            row.text("subject") == SHOP + "payments" && row.text("graph") == SHOP + "graph/semantic"
        })
        val conflictId = conflict.text("id")
        curator.browser.rdf(409, model.reviewRdf(conflictId))
        curator.error(409, "merge_conflict", model.publish(conflictId),
            mapOf("expectedHeadVersion" to published.id, "candidateSha256" to sha(published.rdf)))
        checkHead(viewer.browser, model.mainPath, published.id)
        checkHead(viewer.browser, "${model.branches}/$sourceId", sourcePublished.id)
        assertScopedVersion(scopedEditor, model, published.id)
        qualifyOptional(model, actors)
        qualifySharedTriple(model, actors)
        qualifyKeptProperty(model, actors)
        published
    }

    private fun qualifyOptional(model: RegisteredModel, actors: BrowserActors) {
        val admin = actors["admin"]
        val editor = actors["editor"]
        val curator = actors["curator"]
        val scoped = actors["scoped-editor"]
        val access = "/api/v1/tenants/$TENANT/models/${model.id}/editing-access"
        val branch = editor.post(201, model.branches, mapOf("name" to "optional-edits", "fromVersion" to model.seed)).text("id")
        val own = editor.post(201, model.changes(branch), rename(model.seed, "Payments", "Direct edit"))
        val ownPath = model.publish(own.text("id"))
        val body = publishBody(own) + ("mode" to "direct")
        editor.error(403, "review_policy", ownPath, body)
        changePolicy(admin, model, "four-eyes", "optional")
        try {
            val permissions = editor.browser.expect(200, access)
            assertEquals("optional", permissions.text("reviewPolicy"))
            assertTrue(permissions.required("directSave").asBoolean())
            assertFalse(permissions.required("publish").asBoolean())
            assertFalse(permissions.required("manageReviewPolicy").asBoolean())
            assertFalse(permissions.required("manageMembers").asBoolean())
            assertFalse(scoped.browser.expect(200, access).required("directSave").asBoolean())
            assertTrue(admin.browser.expect(200, access).required("manageReviewPolicy").asBoolean())
            assertTrue(admin.browser.expect(200, access).required("manageMembers").asBoolean())
            // Report definitions go with reading the whole model: every person keeps their own, an analyst and an editor
            // share, a reviewer manages the shared ones (PD-33).
            fun reports(actor: Actor) = actor.browser.expect(200, access).required("reportDefinitions")
                .let { flags -> listOf("add", "manage", "keep").map { flags.required(it).asBoolean() } }
            assertEquals(listOf(true, false, true), reports(editor))
            assertEquals(listOf(true, false, true), reports(actors["analyst"]))
            assertEquals(listOf(true, true, true), reports(curator))
            assertEquals(listOf(false, false, true), reports(actors["viewer"]))
            assertFalse(scoped.browser.expect(200, access).has("reportDefinitions"))
            // So do searches. Every person keeps searches of their own, and shares them as report definitions are shared (PD-32).
            fun searches(actor: Actor) = actor.browser.expect(200, access).required("searches")
                .let { flags -> listOf("add", "share", "manage").map { flags.required(it).asBoolean() } }
            assertEquals(listOf(true, false, false), searches(actors["viewer"]))
            assertEquals(listOf(true, true, false), searches(actors["analyst"]))
            assertEquals(listOf(true, true, false), searches(editor))
            assertEquals(listOf(true, true, true), searches(curator))
            assertFalse(scoped.browser.expect(200, access).has("searches"))
            actors["viewer"].error(403, "forbidden", ownPath, body)
            scoped.error(403, "forbidden_graph", ownPath, body)
            val another = curator.post(201, model.changes(branch), rename(model.seed, "Payments", "Another person's draft"))
            editor.post(404, model.publish(another.text("id")), publishBody(another) + ("mode" to "direct"))
            editor.error(403, "forbidden", ownPath, publishBody(own))
            editor.error(409, "candidate_mismatch", ownPath, body + ("candidateSha256" to ZERO))
            changePolicy(admin, model, "optional", "self-publish")
            editor.error(403, "review_policy", ownPath, body)
            changePolicy(admin, model, "self-publish", "optional")
            val published = editor.post(201, ownPath, body)
            val id = published.text("id")
            assertEquals(id, editor.post(201, ownPath, body).text("id"))
            checkHead(actors["viewer"].browser, "${model.branches}/$branch", id)
            assertArrayEquals(editor.browser.rdf(200, model.reviewRdf(own.text("id"))),
                actors["viewer"].browser.rdf(200, model.rdf(id)))
            curator.error(409, "head_changed", model.publish(another.text("id")), publishBody(another) + ("mode" to "direct"))
        } finally { changePolicy(admin, model, "optional", "four-eyes") }
    }

    /**
     * Two relationships of one type between the same two elements share one direct triple. Checks that a merge keeps the
     * triple exactly while one of the two relationships is in the model.
     */
    private fun qualifySharedTriple(model: RegisteredModel, actors: BrowserActors) {
        val editor = actors["editor"]
        fun branch(name: String, from: String) =
            editor.post(201, model.branches, mapOf("name" to name, "fromVersion" to from)).text("id")
        fun edit(branch: String, base: String, removed: String, added: String) =
            publish(actors["curator"], model, editor.post(201, model.changes(branch), change(base, removed, added))).id
        fun merge(target: String, head: String, source: String, version: String) = editor.post(201, "${model.branches}/$target/merges",
            mapOf("sourceBranchId" to source, "sourceVersion" to version, "expectedHeadVersion" to head))
        /** The properties by which Hosting names Payments directly in the candidate of a review. */
        fun direct(review: JsonNode): List<String> {
            assertEquals("ready", review.text("state"))
            val hosting = editor.browser.rdf(200, model.reviewRdf(review.text("id"))).decodeToString()
                .substringAfter("\nm:hosting a ").substringBefore(".\n")
            return Regex("am4:(\\w+) [^;]*m:payments\\b(?!-)").findAll(hosting).map { it.groupValues[1] }.toList()
        }
        val first = "hosting-serves-payments"
        val second = "nightly-settlement"
        val serves = statement("semantic", "hosting", "${ARCHIMATE}serves", "<${SHOP}payments>")
        val associated = statement("semantic", "hosting", "${ARCHIMATE}associatedWith", "<${SHOP}payments>")

        // One side deletes the only relationship while the other side draws a second one.
        val deleting = branch("one-deleted", model.seed)
        val deleted = edit(deleting, model.seed, serving(first, "payments") + serves, "")
        val drawing = branch("second-drawn", model.seed)
        val drawn = edit(drawing, model.seed, "", serving(second, "payments"))
        assertEquals(listOf("serves"), direct(merge(deleting, deleted, drawing, drawn)))

        // One side deletes the first relationship and moves the second to the web shop. The other side makes both
        // associations, which then share a triple of their own.
        val moving = branch("second-moved", drawn)
        val moved = edit(moving, drawn, serving(first, "payments") + serving(second, "payments") + serves, serving(second, "web-shop"))
        val retyping = branch("both-associations", drawn)
        val retyped = edit(retyping, drawn, serving(first, "payments") + serving(second, "payments") + serves,
            association(first, "payments") + association(second, "payments") + associated)
        val conflicted = merge(moving, moved, retyping, retyped)
        assertEquals("conflicted", conflicted.text("state"))
        val groups = conflicted.required("resolution").required("groups").values().map { it.text("id") }
        assertEquals(2, groups.size)
        fun resolve(vararg sides: String) = editor.post(201, "${model.review(conflicted.text("id"))}/resolve", mapOf(
            "expectedHeadVersion" to moved, "expectedSourceHeadVersion" to retyped,
            "choices" to groups.zip(sides) { id, side -> mapOf("id" to id, "side" to side) },
        ))
        assertEquals(emptyList<String>(), direct(resolve("target", "target")), "No association is left between the two")
        assertEquals(listOf("associatedWith"), direct(resolve("target", "source")))
        assertEquals(listOf("associatedWith"), direct(resolve("source", "target")))
    }

    /**
     * One side of a merge deletes an element that has a custom property, and the other side renames the element. Checks
     * that the property is in the result when the renamed element is chosen, and that nothing of either is left when the
     * deletion is chosen.
     */
    private fun qualifyKeptProperty(model: RegisteredModel, actors: BrowserActors) {
        val editor = actors["editor"]
        fun branch(name: String, from: String) =
            editor.post(201, model.branches, mapOf("name" to name, "fromVersion" to from)).text("id")
        fun edit(branch: String, base: String, removed: String, added: String) =
            publish(actors["curator"], model, editor.post(201, model.changes(branch), change(base, removed, added))).id
        fun label(name: String) = statement("semantic", "backup", LABEL, "\"$name\"@en")
        val withoutName = statement("semantic", "backup", TYPE, "<${ARCHIMATE}Service>") +
            statement("semantic", "backup", "${CORE}inModel", "<${SHOP}model>") +
            statement("semantic", "backup", "${SCHEMA}additionalProperty", "<${SHOP}backup-owner>") +
            statement("semantic", "backup-owner", TYPE, "<${SCHEMA}PropertyValue>") +
            statement("semantic", "backup-owner", "${SCHEMA}name", "\"Owner\"") +
            statement("semantic", "backup-owner", "${SCHEMA}value", "\"Operations\"")

        val deleting = branch("backup-deleted", model.seed)
        val base = edit(deleting, model.seed, "", withoutName + label("Backup"))
        val renaming = branch("backup-renamed", base)
        val deleted = edit(deleting, base, withoutName + label("Backup"), "")
        val renamed = edit(renaming, base, label("Backup"), label("Nightly backup"))
        val conflicted = editor.post(201, "${model.branches}/$deleting/merges",
            mapOf("sourceBranchId" to renaming, "sourceVersion" to renamed, "expectedHeadVersion" to deleted))
        assertEquals("conflicted", conflicted.text("state"))
        val group = conflicted.required("resolution").required("groups").values().single().text("id")
        fun resolve(side: String): String {
            val review = editor.post(201, "${model.review(conflicted.text("id"))}/resolve", mapOf(
                "expectedHeadVersion" to deleted, "expectedSourceHeadVersion" to renamed,
                "choices" to listOf(mapOf("id" to group, "side" to side)),
            ))
            assertEquals("ready", review.text("state"))
            return editor.browser.rdf(200, model.reviewRdf(review.text("id"))).decodeToString()
        }
        val kept = resolve("source")
        for (part in listOf("Nightly backup", "additionalProperty", "PropertyValue", "\"Owner\"", "\"Operations\"")) {
            assertTrue(kept.contains(part), "The renamed element is kept without $part")
        }
        assertFalse(resolve("target").contains("backup"), "Something of the deleted element is left")
    }

    private fun changePolicy(admin: Actor, model: RegisteredModel, expected: String, to: String) {
        admin.browser.expect(200, "/api/v1/tenants/$TENANT/workspaces/${model.workspace}", "PATCH",
            json.writeValueAsString(mapOf("expectedReviewPolicy" to expected, "reviewPolicy" to to)), admin.csrf)
    }

    private fun qualifyStudio(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, model: RegisteredModel,
                              field: String): PublishedVersion =
        BrowserActors(app, issuer, listOf("curator", "viewer", "admin")).use { actors ->
            val admin = actors["admin"]
            val curator = actors["curator"]
            val viewer = actors["viewer"]
            val old = statement("semantic", "payments", field, "\"Standard\"")
            val blocked = curator.post(201, model.changes(model.main), change(model.seed, old, ""))
            assertEquals("blocked", blocked.text("state"))
            assertTrue(blocked.required("findings").values().any { row ->
                row.text("severity") == "Violation" && row.text("message").contains("supportTier")
            })
            curator.error(422, "validation_failed", model.publish(blocked.text("id")),
                mapOf("expectedHeadVersion" to model.seed, "candidateSha256" to ZERO))
            changePolicy(admin, model, "self-publish", "optional")
            try {
                curator.error(422, "validation_failed", model.publish(blocked.text("id")),
                    mapOf("expectedHeadVersion" to model.seed, "candidateSha256" to ZERO, "mode" to "direct"))
            } finally { changePolicy(admin, model, "optional", "self-publish") }
            checkHead(viewer.browser, model.mainPath, model.seed)
            // This change gives the model itself another name. The list of models shows it once the change is published.
            val candidate = curator.post(201, model.changes(model.main), change(model.seed,
                old + statement("model", "model", LABEL, "\"$SHOP_NAME\"@en"),
                statement("semantic", "payments", field, "\"Extended\"") + statement("model", "model", LABEL, "\"$NEW_NAME\"@en")))
            assertEquals(actorId(issuer.issuerUri, "curator"), candidate.text("authorId"))
            assertEquals(SHOP_NAME, listedName(viewer.browser, model))
            val published = publish(curator, model, candidate)
            assertEquals(NEW_NAME, listedName(viewer.browser, model))
            val version = viewer.browser.expect(200, model.version(published.id))
            assertEquals(model.pin, version.required("assetBundle"))
            val turtle = viewer.browser.expectResponse(200, "${model.version(published.id)}/turtle", headers = TURTLE).body().decodeToString()
            assertTrue(turtle.contains("supportTier") && turtle.contains("\"Extended\""))
            checkHead(viewer.browser, model.mainPath, published.id)

            val source = curator.post(201, model.branches, mapOf("name" to "studio-source", "fromVersion" to model.seed)).text("id")
            val target = curator.post(201, model.branches, mapOf("name" to "studio-integrated", "fromVersion" to published.id)).text("id")
            val sourceReview = curator.post(201, model.changes(source), rename(model.seed, "Payments", "Studio Payments"))
            val sourceVersion = publish(curator, model, sourceReview)
            val merge = curator.post(201, "${model.branches}/$target/merges", mapOf(
                "sourceBranchId" to source, "sourceVersion" to sourceVersion.id, "expectedHeadVersion" to published.id,
            ))
            assertEquals("ready", merge.text("state"))
            changePolicy(admin, model, "self-publish", "optional")
            try {
                curator.error(403, "review_policy", model.publish(merge.text("id")), publishBody(merge) + ("mode" to "direct"))
            } finally { changePolicy(admin, model, "optional", "self-publish") }
            val integrated = publish(curator, model, merge)
            assertTrue(integrated.rdf.decodeToString().contains("Studio Payments"))
            assertTrue(integrated.rdf.decodeToString().contains("\"Extended\""))
            checkHead(viewer.browser, "${model.branches}/$target", integrated.id)
            // A merge is one version in History, with what it brought into the branch it was published on (PD-24).
            val merged = viewer.browser.expect(200, "${model.branches}/$target/versions").required("versions").values().first()
            assertEquals(listOf(integrated.id, "merge", listOf(published.id, sourceVersion.id)),
                listOf(merged.text("id"), merged.text("origin"), merged.required("parents").values().map { it.asString() }))
            assertEquals(json.readTree("""{"added":0,"changed":1,"removed":0}"""), merged.required("counts"))
            checkHead(viewer.browser, model.mainPath, published.id)
            published
        }

    /**
     * Checks History on main, as the model codec recorded the two renames of Payments (PD-24). The second rename also
     * claimed a provenance activity and its person. The kernel's diff leaves records of provenance out, so each rename
     * changed one concept, for [scoped] too, who does not read the provenance graph.
     */
    private fun assertHistory(viewer: Actor, scoped: Actor, model: RegisteredModel, first: String, second: String) {
        val history = "${model.mainPath}/versions"
        fun counts(actor: Actor) = actor.browser.expect(200, history).required("versions").values().map { entry ->
            entry.text("id") to entry.get("counts")?.let { counts -> listOf("added", "changed", "removed").map { counts.required(it).asInt() } }
        }
        val renames = listOf(second to listOf(0, 1, 0), first to listOf(0, 1, 0), model.seed to null)
        assertEquals(renames, counts(viewer))
        assertEquals(renames, counts(scoped))
        val payments = viewer.browser.expect(200, "$history?element=${URLEncoder.encode(SHOP + "payments", Charsets.UTF_8)}")
        assertEquals(listOf(second, first, model.seed), payments.required("versions").values().map { it.text("id") })
        val renamed = json.readTree("""[{"subject":"${SHOP}payments","kind":"element","status":"changed","graphs":["semantic"],
            "properties":["$LABEL"]}]""")
        assertEquals(listOf(renamed, renamed), payments.required("versions").values().take(2).map { it.required("changes") })
        assertFalse(payments.required("unrecorded").asBoolean())
    }

    private fun assertScopedVersion(actor: Actor, model: RegisteredModel, version: String) {
        val manifest = actor.browser.expect(200, model.version(version))
        assertFalse(manifest.required("complete").asBoolean())
        assertEquals(setOf("model", "semantic", "views"), manifest.required("graphs").values().map { it.text("role") }.toSet())
        val projected = actor.browser.rdf(200, model.rdf(version))
        assertEquals(sha(projected), manifest.text("sha256"))
        assertFalse(projected.decodeToString().contains("shop-fixture-import"))
        assertFalse(projected.decodeToString().contains("client-claimed-publisher"))
        actor.browser.expectResponse(403, "${model.version(version)}/turtle", headers = TURTLE)
        actor.browser.expect(403, "${model.version(version)}/storage-manifest")
    }

    private fun publish(actor: Actor, model: RegisteredModel, review: JsonNode): PublishedVersion {
        val id = review.text("id")
        val proposed = actor.browser.rdf(200, model.reviewRdf(id))
        val version = actor.post(201, model.publish(id), publishBody(review))
        assertEquals(review.text("candidateSha256"), sha(proposed))
        assertEquals(sha(proposed), version.text("sha256"))
        assertEquals(listOf(review.text("targetVersion")) + listOfNotNull(review.get("sourceVersion")?.stringValue()),
            version.required("parents").values().map { it.asString() })
        assertEquals(model.pin, version.required("assetBundle"))
        val versionId = version.text("id")
        assertNotEquals(review.text("targetVersion"), versionId)
        assertArrayEquals(proposed, actor.browser.rdf(200, model.rdf(versionId)))
        return PublishedVersion(versionId, id, proposed)
    }

    private fun provision(store: PublishedModelStore, codec: CanonicalModelCodec, backend: String, workspace: String,
                          name: String, input: String, bundleId: String): RegisteredModel {
        val id = "$name-$backend"
        val branch = store.provisionNormalized(TENANT, id, input, "trig", codec, bundleId)
        val seed = branch.getValue("headVersion") as String
        val artifact = checkNotNull(store.version(TENANT, id, seed))
        val pin = json.valueToTree<JsonNode>(artifact.manifest.getValue("assetBundle"))
        return RegisteredModel(id, backend, workspace, branch.getValue("id") as String, seed, artifact.trig.toByteArray(), pin)
    }

    private fun seedRegistry(db: Connection, issuer: String, models: List<RegisteredModel>) {
        db.autoCommit = false
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", TENANT, "Editing qualification")
        mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", "another", "Other tenant")
        val workspace = "INSERT INTO workspaces (tenant_id, id, name, review_policy) VALUES (?, ?, ?, ?)"
        for (policy in listOf("four-eyes", "self-publish")) {
            mutate(db, workspace, TENANT, if (policy == "four-eyes") "reviewed" else policy, "$policy workspace", policy)
        }
        val roles = mapOf("viewer" to "viewer", "analyst" to "analyst", "editor" to "editor",
            "scoped-editor" to "editor", "curator" to "curator", "scoped-curator" to "curator", "admin" to "administrator")
        for (subject in roles.keys + "outsider") {
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
        }
        val membership = "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)"
        for (id in models.map { it.workspace }.distinct()) {
            for ((subject, role) in roles) mutate(db, membership, TENANT, id, issuer, subject, role)
        }
        val binding = """INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
            VALUES (?, ?, ?, ?, ?, true, true)"""
        val grant = """INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (?, ?, ?, ?, ?::text[], ?::text[])"""
        for (model in models) {
            mutate(db, binding, TENANT, model.id, model.workspace, SHOP + "model", model.backend)
            val all = "{model,semantic,views,provenance}"
            for ((subject, role) in roles) {
                val read = if (subject == "scoped-editor") "{model,semantic,views}" else all
                val write = when {
                    subject.startsWith("scoped-") -> "{semantic}"
                    role in setOf("editor", "curator", "administrator") -> all
                    else -> "{}"
                }
                mutate(db, grant, TENANT, model.id, issuer, subject, read, write)
            }
        }
        db.commit()
    }

    private fun audit(db: Connection): List<AuditEvent> =
        db.createStatement().use { statement ->
            statement.executeQuery("""SELECT operation_id, action, outcome, tenant_id, workspace_id, model_id,
                branch_id, review_id, version_id, actor_issuer, actor_subject,
                details->>'reviewPolicy' AS policy, details->>'mode' AS mode FROM audit_events WHERE model_id IS NOT NULL ORDER BY id""")
                .use { rows -> buildList {
                    while (rows.next()) add(AuditEvent(rows.getString("operation_id"), rows.getString("action"),
                        rows.getString("outcome"), rows.getString("tenant_id"), rows.getString("workspace_id"),
                        rows.getString("model_id"), rows.getString("branch_id"), rows.getString("review_id"),
                        rows.getString("version_id"), rows.getString("actor_issuer"), rows.getString("actor_subject"), rows.getString("policy"), rows.getString("mode")))
                } }
        }

    private fun assertAudit(events: List<AuditEvent>, models: List<RegisteredModel>, published: Map<RegisteredModel, PublishedVersion>,
                            issuer: String) {
        assertTrue(events.isNotEmpty())
        assertTrue(events.all { it.tenant == TENANT && it.issuer == issuer && it.actor != "client-claimed-publisher" })
        for ((operation, attempts) in events.groupBy { it.operation }) {
            assertEquals("started", attempts.first().outcome, operation)
            assertEquals(2, attempts.size, operation)
            assertTrue(attempts.drop(1).all { it.action == attempts.first().action && it.actor == attempts.first().actor })
        }
        for (model in models) {
            val trail = events.filter { it.model == model.id }
            assertTrue(trail.all { it.workspace == model.workspace })
            val head = published.getValue(model)
            val release = trail.single { it.action == "model.review.publish" && it.outcome == "succeeded" && it.version == head.id }
            assertEquals("curator", release.actor)
            assertEquals(model.main, release.branch)
            assertEquals(head.review, release.review)
            assertTrue(trail.any { it.action == "model.change.submit" && it.outcome == "succeeded" && it.review == head.review &&
                it.actor == if (model.workspace == "reviewed") "editor" else "curator" })
            if (model.workspace == "reviewed") {
                assertTrue(trail.any { it.action == "model.review.publish" && it.outcome == "succeeded" &&
                    it.actor == "editor" && it.policy == "optional" && it.mode == "direct" })
                assertTrue(trail.any { it.action == "model.branch.create" && it.outcome == "succeeded" })
                assertTrue(trail.any { it.action == "model.merge.preview" && it.outcome == "conflicted" })
                assertTrue(trail.any { it.action == "model.review.publish" && it.outcome == "repeated" && it.version == head.id && it.actor == "admin" })
            } else assertTrue(trail.any { it.action == "model.change.submit" && it.outcome == "blocked" })
        }
    }

    private class BrowserActors(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, subjects: List<String>) : AutoCloseable {
        private val actors: Map<String, Actor> = subjects.associateWith { subject ->
            val client = browser(app)
            Actor(client, client.login(issuer, subject))
        }
        operator fun get(subject: String): Actor = actors.getValue(subject)
        override fun close() = actors.values.forEach { it.browser.close() }
    }

    private data class Actor(val browser: HostedTestBrowser, val csrf: HostedCsrf) {
        fun post(status: Int, path: String, body: Map<String, Any>): JsonNode = browser.post(status, path, body, csrf)
        fun error(status: Int, code: String, path: String, body: Map<String, Any>) =
            assertEquals(code, post(status, path, body).text("code"))
    }

    private data class RegisteredModel(val id: String, val backend: String, val workspace: String, val main: String,
                                       val seed: String, val seedRdf: ByteArray, val pin: JsonNode) {
        private val path = "/api/v1/tenants/$TENANT/models/$id"
        val branches = "$path/branches"
        val mainPath = "$branches/$main"
        fun changes(branch: String) = "$branches/$branch/change-sets"
        fun version(id: String) = "$path/versions/$id"
        fun review(id: String) = "$path/reviews/$id"
        fun rdf(id: String) = "${version(id)}/rdf"
        fun reviewRdf(id: String) = "${review(id)}/rdf"
        fun publish(id: String) = "${review(id)}/publish"
    }

    private data class PublishedVersion(val id: String, val review: String, val rdf: ByteArray)

    private data class AuditEvent(val operation: String, val action: String, val outcome: String, val tenant: String, val workspace: String,
                                  val model: String, val branch: String?, val review: String?, val version: String?, val issuer: String,
                                  val actor: String, val policy: String?, val mode: String?)

    private companion object {
        const val TENANT = "qualify"
        const val SHOP = "https://example.org/acme/shop/"
        const val SHOP_NAME = "Acme online shop"
        const val NEW_NAME = "Acme web shop"
        const val LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel"
        const val TYPE = "http://www.w3.org/1999/02/22-rdf-syntax-ns#type"
        const val SCHEMA = "https://schema.org/"
        const val CORE = "https://meta.linked.archi/core#"
        const val ARCHIMATE = "https://meta.linked.archi/archimate4/onto#"
        val ZERO = "0".repeat(64)
        val json: JsonMapper = JsonMapper.builder().build()
        val TRIG = mapOf("Accept" to "application/trig")
        val TURTLE = mapOf("Accept" to "text/turtle")
        val provenanceClaim =
            """<${SHOP}graph/provenance> {
                <${SHOP}client-asserted-edit> a <http://www.w3.org/ns/prov#Activity> ;
                    <http://www.w3.org/ns/prov#wasAssociatedWith> <${SHOP}client-claimed-publisher> .
                <${SHOP}client-claimed-publisher> a <http://www.w3.org/ns/prov#Person> .
            }"""

        fun checkHead(browser: HostedTestBrowser, branchPath: String, version: String) =
            assertEquals(version, browser.expect(200, branchPath).text("headVersion"))

        /** Returns the only name that the list of the workspace's models has for [model] (PD-27). */
        fun listedName(browser: HostedTestBrowser, model: RegisteredModel): String =
            browser.expect(200, "/api/v1/tenants/$TENANT/workspaces/${model.workspace}/models").required("models").values()
                .single { it.text("id") == model.id }.required("names").values().single().text("value")

        fun publishBody(review: JsonNode) =
            mapOf("expectedHeadVersion" to review.text("targetVersion"), "candidateSha256" to review.text("candidateSha256"))

        fun HostedTestBrowser.post(status: Int, path: String, body: Map<String, Any>, csrf: HostedCsrf) =
            expect(status, path, "POST", json.writeValueAsString(body), csrf)

        fun HostedTestBrowser.rdf(status: Int, path: String) = expectResponse(status, path, headers = TRIG).body()

        fun rename(base: String, old: String, new: String, provenance: String = "") = change(base,
            statement("semantic", "payments", LABEL, "\"$old\"@en"), statement("semantic", "payments", LABEL, "\"$new\"@en") + provenance)

        fun statement(role: String, entity: String, predicate: String, obj: String) =
            "<${SHOP}graph/$role> { <$SHOP$entity> <$predicate> $obj . }\n"

        fun serving(id: String, target: String) = relationship(id, "Serving", "serves", target)

        fun association(id: String, target: String) = relationship(id, "Association", "associatedWith", target)

        /** Returns the statements of a relationship from Hosting to [target], without the direct triple it reifies. */
        fun relationship(id: String, type: String, property: String, target: String) =
            statement("semantic", "hosting", "${ARCHIMATE}qualified$type", "<$SHOP$id>") +
                statement("semantic", id, TYPE, "<$ARCHIMATE$type>") +
                statement("semantic", id, "http://www.w3.org/1999/02/22-rdf-syntax-ns#reifies",
                    "<<(<${SHOP}hosting> <$ARCHIMATE$property> <$SHOP$target>)>>") +
                statement("semantic", id, "${CORE}inModel", "<${SHOP}model>") +
                statement("semantic", id, "${CORE}source", "<${SHOP}hosting>") +
                statement("semantic", id, "${CORE}target", "<$SHOP$target>")

        fun change(base: String, removed: String, added: String) = mapOf("baseVersion" to base, "origin" to "workspace",
            "removed" to mapOf("trig" to removed, "sha256" to sha(removed.toByteArray())),
            "added" to mapOf("trig" to added, "sha256" to sha(added.toByteArray())))

        fun actorId(issuer: String, subject: String) = "oidc-" + sha(json.writeValueAsBytes(listOf(issuer, subject)))

        fun sha(input: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input))

        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())

        fun envPath(name: String): Path = Path.of(requiredEnvironment(name)).toRealPath()

        fun requiredEnvironment(name: String): String = checkNotNull(System.getenv(name)) { "Set $name using make qualify-hosted-editing" }

        fun shopFixture(): String = generateSequence(Path.of("").toAbsolutePath(), Path::getParent)
            .map { it.resolve("contracts/qualification/branch-interop/shop.trig") }.first(Files::isRegularFile).let(Files::readString)
    }
}
