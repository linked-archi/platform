package org.linkedarchi.platform.hosted

import java.net.InetAddress
import java.net.ServerSocket
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.time.Duration
import java.util.Base64
import java.util.HexFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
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
import tools.jackson.databind.node.ObjectNode

/**
 * The boundaries between tenants, and between the workspaces of a tenant, on every hosted route family (TEN-01,
 * TEN-07), and the end of an idle session (TEN-02).
 *
 * Two tenants have two workspaces each. Each workspace has its members, a model bound with their graph grants, a
 * metamodel set its administrator published (PD-16), and what the administrator made through the API: a branch, a
 * change set (PD-08), a report definition, a search, an invitation, and a service principal with a key (PD-23). Both tenants have
 * a workspace `architecture` with a model `shop`, so only the tenant in the route tells them apart, and one account is
 * a member of a workspace in each.
 *
 * A member who names another workspace's resources, in its own tenant or the other one, is answered as for resources
 * that do not exist, and so is a request made with another workspace's key; neither changes a table or a stored file.
 * The models are stored through the platform's own store and read by a stand-in codec, so the suite needs neither the
 * kernel nor la-gram.
 */
class HostedTenantBoundaryIntegrationTest {
    @TempDir
    lateinit var temporary: Path

    @Test
    fun `a member reaches its own workspaces' resources only, in either tenant, and an idle session ends`() {
        val codec = PassThroughCodec(Files.createDirectory(temporary.resolve("codec")))
        val stores = listOf("models", "outbox", "bundles").map { Files.createDirectory(temporary.resolve(it)) }
        val (gitRoot, outbox, bundles) = stores
        val settings = settings(codec, gitRoot, outbox, bundles)
        postgres().use { postgres ->
            postgres.start()
            SyntheticOidcIssuer().use { issuer ->
                start(postgres, issuer, *settings).use { app ->
                    db(postgres).use { seed(it, issuer.issuerUri) }
                    // TEN-02: the servlet container ends a session that is idle for its timeout. The embedded Tomcat counts
                    // the timeout in whole minutes, at least one, so the shortest one runs a second installation on the
                    // same database and stores.
                    start(postgres, issuer, *settings, "--server.servlet.session.timeout=1m").use { expiring ->
                        Browsers().use { browsers ->
                            // Signed in first, so that the idle minute passes while the boundaries are checked.
                            val idle = browsers.signIn(expiring, issuer, IDLE)
                            idle.send(200, NORTH_ARCHITECTURE.workspacePath)
                            val idleSince = System.nanoTime()
                            val active = browsers.signIn(expiring, issuer, ACTIVE)
                            KeepAlive(active.browser).use { keepAlive ->
                                issuer.allowRedirect(origin(app).port)
                                val actors = (SCOPES.map { it.administrator } + SWITCHER).associateWith { browsers.signIn(app, issuer, it) }
                                db(postgres).use { connection ->
                                    val prepared = SCOPES.associateWith {
                                        prepare(it, actors.getValue(it.administrator), postgres, issuer.issuerUri, codec, gitRoot, bundles)
                                    }
                                    val targets = prepared.mapValues { it.value.first }
                                    val keys = prepared.mapValues { (scope, made) -> browsers.withKey(app, scope, made.second) }
                                    checkLists(actors.values, targets)
                                    checkHome(actors, targets)

                                    val stored = Stored.of(connection, stores)
                                    checkForeign(actors, targets)
                                    checkKeys(keys, targets)
                                    assertEquals(stored, Stored.of(connection, stores), "A refused request changed what the platform keeps")
                                    checkGuesses(actors, targets, connection)
                                    assertEquals(stored.without(AUDIT), Stored.of(connection, stores).without(AUDIT),
                                        "A request naming another workspace's resource changed what the platform keeps")
                                    checkSwitching(actors.getValue(SWITCHER), targets, connection)

                                    val idleFor = Duration.ofNanos(System.nanoTime() - idleSince)
                                    if (idleFor < IDLE_LIMIT) Thread.sleep(IDLE_LIMIT.minus(idleFor).toMillis())
                                    val beforeExpiry = Stored.of(connection, stores)
                                    checkExpired(idle, browsers.anonymous(expiring), targets.getValue(NORTH_ARCHITECTURE))
                                    assertEquals(beforeExpiry, Stored.of(connection, stores), "A request of an ended session changed what the platform keeps")
                                }
                                // The session used meanwhile is still open: the timeout counts idle time, not the session's age.
                                assertEquals(ACTIVE, active.send(200, SESSION).text("subject"))
                                assertTrue(keepAlive.answers.isNotEmpty() && keepAlive.answers.all { it == 200 }, "${keepAlive.answers}")
                            }
                            // Signing in again opens a new session.
                            issuer.allowRedirect(origin(expiring).port)
                            idle.browser.login(issuer, IDLE)
                            assertEquals("viewer", idle.send(200, NORTH_ARCHITECTURE.workspacePath).text("role"))
                        }
                    }
                }
            }
        }
    }

    /**
     * Each account lists, in each tenant, the workspaces it belongs to there with its role in each, and in each of them
     * that workspace's model, sets, report definitions, searches and branches only; an administrator also its members,
     * invitations, service principals and reviews. A tenant where it belongs to no workspace lists none, as an unknown
     * tenant does (TEN-01).
     */
    private fun checkLists(actors: Collection<Actor>, targets: Map<Scope, Target>) {
        val mismatches = Mismatches()
        fun ids(node: JsonNode, list: String, field: String = "id") = node.required(list).values().map { it.text(field) }
        for (actor in actors) for (tenant in TENANTS + UNKNOWN_TENANT) {
            val own = SCOPES.filter { it.tenant == tenant && actor.subject in it.members }
            val listed = actor.send(200, "/api/v1/tenants/$tenant/workspaces").required("workspaces").values()
            mismatches.expect(own.map { it.workspace to it.members.getValue(actor.subject) }, listed.map { it.text("id") to it.text("role") }) {
                "the workspaces ${actor.subject} lists in $tenant"
            }
            for (scope in own) {
                val target = targets.getValue(scope)
                val where = "${actor.subject} in ${scope.tenant}/${scope.workspace}"
                mismatches.expect(listOf(scope.model), ids(actor.send(200, "${scope.workspacePath}/models"), "models")) { "models $where" }
                mismatches.expect(listOf(target.bundle), ids(actor.send(200, "${scope.workspacePath}/asset-bundles"), "bundles")) { "sets $where" }
                mismatches.expect(listOf(target.definition), ids(actor.send(200, "${scope.modelPath}/report-definitions"), "definitions")) {
                    "report definitions $where"
                }
                mismatches.expect(listOf(target.search), ids(actor.send(200, "${scope.modelPath}/searches"), "searches")) { "searches $where" }
                mismatches.expect(setOf(target.main, target.branch), ids(actor.send(200, "${scope.modelPath}/branches"), "branches").toSet()) {
                    "branches $where"
                }
                if (scope.members[actor.subject] != "administrator") continue
                val directory = actor.send(200, "${scope.workspacePath}/members")
                mismatches.expect(scope.members.keys, ids(directory, "members", "subject").toSet()) { "members $where" }
                mismatches.expect(listOf(target.invitation), ids(directory, "invitations")) { "invitations $where" }
                mismatches.expect(listOf(target.servicePrincipal), ids(actor.send(200, "${scope.workspacePath}/service-principals"),
                    "servicePrincipals")) { "service principals $where" }
                mismatches.expect(listOf(target.review), ids(actor.send(200, "${scope.modelPath}/branches/${target.branch}/reviews"), "reviews")) {
                    "reviews $where"
                }
            }
        }
        mismatches.assertNone("Lists show the account's own workspaces and their resources only")
    }

    /**
     * In its own workspace an administrator reads everything the probes name (PD-11): what they refuse to others exists.
     * The Git status reaches the model's binding, and no forge answers it.
     */
    private fun checkHome(actors: Map<String, Actor>, targets: Map<Scope, Target>) {
        val mismatches = Mismatches()
        for ((scope, target) in targets) {
            val admin = actors.getValue(scope.administrator)
            for (probe in PROBES) probe.home?.let { status ->
                val answer = admin.answer(probe, target)
                mismatches.expect(status, answer.status) { "${admin.subject} ${probe.describe(target)}: ${answer.body.take(200)}" }
            }
            // The tenant in the route decides which of the two models named shop is read (TEN-07).
            val version = admin.send(200, "${target.modelPath}/versions/${target.version}")
            mismatches.expect(listOf(scope.namespace + "model", target.bundle), listOf(version.text("modelIri"), version.required("assetBundle").text("id"))) {
                "the version ${admin.subject} reads in ${scope.tenant}"
            }
        }
        mismatches.assertNone("Administrators read their own workspace")
    }

    /**
     * A member who names another workspace's resources by their identifiers, in its own tenant or the other one, gets
     * the answer it gets for unknown identifiers in that workspace, and for a tenant, workspace and model that do not
     * exist: nothing tells it what exists there (TEN-01). Forwarded headers and a caller's tenant claims change nothing:
     * the tenant in the route is checked against the session's account (TEN-07). A bearer token that claims an
     * administrator of the tenant is no key of the platform's: it is refused, whatever session the browser has.
     */
    private fun checkForeign(actors: Map<String, Actor>, targets: Map<Scope, Target>) {
        val mismatches = Mismatches()
        for (actor in actors.values) for ((scope, foreign) in targets) {
            if (actor.subject in scope.members) continue
            for (probe in PROBES) {
                val where = "${actor.subject} ${probe.describe(foreign)}"
                val answer = actor.answer(probe, foreign)
                mismatches.expect(404, answer.status) { "$where is refused" }
                mismatches.expect(actor.answer(probe, foreign.missing()), answer) { "$where, as for unknown resources" }
                mismatches.expect(actor.answer(probe, foreign.nowhere()), answer) { "$where, as in an unknown tenant" }
                mismatches.expect(answer, actor.answer(probe, foreign, forwarded(foreign))) { "$where, with forwarded and tenant headers" }
                val forged = actor.answer(probe, foreign, forwarded(foreign) + ("Authorization" to "Bearer ${forged(foreign)}"))
                mismatches.expect(401 to "invalid_token", forged.status to forged.code) { "$where, with a forged bearer token" }
            }
        }
        mismatches.assertNone("Members are refused other workspaces' resources")
    }

    /**
     * A service principal's key reaches its own workspace only (TEN-07, PD-23). It lists that workspace, with the
     * service principal's role, and any other tenant is unknown to it, as one that does not exist. A request with it
     * that names another workspace's resources, in its own tenant or the other one, gets the answer it gets for unknown
     * identifiers in that workspace, and for a workspace and a model that do not exist there; forwarded headers and
     * tenant claims change nothing.
     */
    private fun checkKeys(keys: Map<Scope, Actor>, targets: Map<Scope, Target>) {
        val mismatches = Mismatches()
        for ((scope, key) in keys) {
            val listed = key.send(200, "/api/v1/tenants/${scope.tenant}/workspaces").required("workspaces").values()
            mismatches.expect(listOf(scope.workspace to "editor"), listed.map { it.text("id") to it.text("role") }) {
                "the workspaces the key of ${scope.workspacePath} lists"
            }
            val elsewhere = (TENANTS + UNKNOWN_TENANT - scope.tenant).map { key.answer("/api/v1/tenants/$it/workspaces") }
            mismatches.expect(listOf(404), elsewhere.map { it.status }.distinct()) { "the key of ${scope.workspacePath} in other tenants" }
            mismatches.expect(1, elsewhere.distinct().size) { "the key of ${scope.workspacePath}: other tenants answer alike: $elsewhere" }
            for ((other, foreign) in targets) {
                if (other == scope) continue
                for (probe in PROBES) {
                    val where = "the key of ${scope.workspacePath}: ${probe.describe(foreign)}"
                    val answer = key.answer(probe, foreign)
                    mismatches.expect(404, answer.status) { "$where is refused" }
                    mismatches.expect(key.answer(probe, foreign.missing()), answer) { "$where, as for unknown resources" }
                    mismatches.expect(key.answer(probe, foreign.absent()), answer) { "$where, as in an unknown workspace" }
                    mismatches.expect(404, key.answer(probe, foreign.nowhere()).status) { "$where, in an unknown tenant" }
                    mismatches.expect(answer, key.answer(probe, foreign, forwarded(foreign))) { "$where, with forwarded and tenant headers" }
                }
            }
        }
        mismatches.assertNone("Keys are refused other workspaces' resources")
    }

    /**
     * An administrator who names, under its own workspace or model, a resource of another workspace: a branch, a version,
     * a review, a set or one of its documents, a member, an invitation, a report definition, a search, a service principal or its
     * key, or the model in a grant. Each is answered as an unknown identifier is there, and changes nothing. The editing API records every attempt
     * on the member's own model, rejected ones included (PD-18): a guess leaves the entries an unknown identifier
     * leaves, in the member's own workspace, and none in the other.
     */
    private fun checkGuesses(actors: Map<String, Actor>, targets: Map<Scope, Target>, connection: Connection) {
        val mismatches = Mismatches()
        var seen = lastAudit(connection)
        for ((scope, home) in targets) {
            val admin = actors.getValue(scope.administrator)
            for ((other, foreign) in targets) {
                if (other == scope) continue
                for (probe in PROBES) for (leaf in probe.leaves) {
                    val guessed = leaf.take(home, foreign)
                    // The same identifier names the administrator's own resource: the tenant in the route decides (TEN-07).
                    if (guessed == home) continue
                    val where = "${admin.subject} ${probe.describe(guessed)} (the ${leaf.name.lowercase()} of ${other.tenant}/${other.workspace})"
                    val answer = admin.answer(probe, guessed)
                    mismatches.expect(admin.answer(probe, leaf.take(home, home.missing())), answer) { "$where, as for an unknown one" }
                    mismatches.expect(true, answer.status in 400..499) { "$where is refused: $answer" }
                    val entries = audit(connection, seen)
                    seen = entries.maxOfOrNull { it.id } ?: seen
                    val half = entries.size / 2
                    mismatches.expect(entries.drop(half).map { it.shape }, entries.take(half).map { it.shape }) {
                        "$where records what an unknown one records"
                    }
                    mismatches.expect(true, entries.all { it.tenant == scope.tenant && it.workspace == scope.workspace && it.subject == admin.subject }) {
                        "$where is recorded in the administrator's own workspace: ${entries.map { it.shape }}"
                    }
                }
            }
        }
        mismatches.assertNone("Identifiers of another workspace are unknown under one's own")
    }

    /**
     * One session serves an account's workspaces in both tenants, with the role it holds in each (TEN-02, TEN-07): a
     * viewer in one tenant does not draft there because it is an editor in the other, and each attempt is recorded in
     * the workspace it was made in.
     */
    private fun checkSwitching(switcher: Actor, targets: Map<Scope, Target>, connection: Connection) {
        val viewing = targets.getValue(NORTH_FINANCE)
        val editing = targets.getValue(SOUTH_LOGISTICS)
        assertEquals(listOf("viewer", "editor"), listOf(viewing, editing).map { switcher.send(200, it.workspacePath).text("role") })
        assertEquals(listOf(false, true), listOf(viewing, editing).map {
            switcher.send(200, "${it.modelPath}/editing-access").required("propose").asBoolean()
        })
        val seen = lastAudit(connection)
        fun branch(target: Target) = encode(mapOf("name" to "switched", "fromVersion" to target.version))
        assertEquals("forbidden", switcher.send(403, "${viewing.modelPath}/branches", "POST", branch(viewing)).text("code"))
        val created = switcher.send(201, "${editing.modelPath}/branches", "POST", branch(editing)).text("id")
        assertEquals(listOf(
            listOf("north", "finance", "ledger", SWITCHER, "model.branch.create", "started"),
            listOf("north", "finance", "ledger", SWITCHER, "model.branch.create", "rejected"),
            listOf("south", "logistics", "depot", SWITCHER, "model.branch.create", "started"),
            listOf("south", "logistics", "depot", SWITCHER, "model.branch.create", "succeeded"),
        ), audit(connection, seen).map { it.shape })
        assertEquals(setOf(editing.main, editing.branch, created),
            switcher.send(200, "${editing.modelPath}/branches").required("branches").values().map { it.text("id") }.toSet())
        assertEquals(setOf(viewing.main, viewing.branch),
            switcher.send(200, "${viewing.modelPath}/branches").required("branches").values().map { it.text("id") }.toSet())
    }

    /**
     * After a minute idle, the session of [idle] has ended (TEN-02): its account is no longer signed in, and every
     * request, with the CSRF token the session had, is answered as the same request of a browser that never signed in.
     */
    private fun checkExpired(idle: Actor, anonymous: HostedTestBrowser, target: Target) {
        val mismatches = Mismatches()
        val signedOut = Actor("anonymous", anonymous, idle.csrf)
        mismatches.expect(401, idle.browser.status(SESSION)) { "the session of an idle account" }
        for (probe in PROBES) {
            val answer = idle.answer(probe, target)
            mismatches.expect(signedOut.answer(probe, target), answer) { "${probe.describe(target)} after the session ended, as signed out" }
            mismatches.expect(true, answer.status == 401 || answer.status == 403) { "${probe.describe(target)} after the session ended is refused: $answer" }
        }
        mismatches.assertNone("An idle session ends")
    }

    /**
     * Gives [scope] what its members make, the way they make it: the administrator publishes a metamodel set (PD-16), an
     * operator stores the model on it and binds it with each member's graph grants, and the administrator then creates
     * a branch, submits a change set (PD-08), shares a report definition and a search, invites an address and creates a service
     * principal, an editor of the model (PD-23). With the target goes the service principal's key.
     */
    private fun prepare(scope: Scope, admin: Actor, postgres: PostgreSQLContainer, issuer: String, codec: PassThroughCodec,
                        gitRoot: Path, bundles: Path): Pair<Target, String> {
        val set = admin.send(201, "${scope.workspacePath}/asset-bundles", "POST", publication(scope.tenant, scope.workspace, "boundary"))
        val (main, seed) = PublishedModelStore.git(gitRoot).use { store ->
            val branch = store.provisionNormalized(scope.tenant, scope.model, model(scope), "trig", CanonicalModelCodec(codec.entry, bundles),
                set.text("id"), set.text("sha256"))
            branch.getValue("id") as String to branch.getValue("headVersion") as String
        }
        db(postgres).use { bind(it, scope, issuer) }
        val branch = admin.send(201, "${scope.modelPath}/branches", "POST", encode(mapOf("name" to "boundary", "fromVersion" to seed))).text("id")
        val review = admin.send(201, "${scope.modelPath}/branches/$branch/change-sets", "POST", rename(scope, seed))
        assertEquals("ready", review.text("state"))
        val reports = admin.send(201, "${scope.modelPath}/report-definitions", "POST", report("Boundary report"),
            admin.send(200, "${scope.modelPath}/report-definitions").text("revision"))
        val search = admin.send(201, "${scope.modelPath}/searches", "POST", search("Boundary search"))
        val directory = admin.send(201, "${scope.workspacePath}/members/invitations", "POST",
            encode(mapOf("email" to "${scope.tenant}.${scope.workspace}@example.test", "role" to "viewer", "grants" to emptyList<Any>())),
            admin.send(200, "${scope.workspacePath}/members").text("revision"))
        val robot = admin.send(201, "${scope.workspacePath}/service-principals", "POST",
            encode(mapOf("name" to "Boundary robot", "role" to "editor", "grants" to listOf(grant(scope.model, write = true)))),
            admin.send(200, "${scope.workspacePath}/service-principals").text("revision"))
        val created = robot.required("created")
        return Target(
            tenant = scope.tenant, workspace = scope.workspace, model = scope.model,
            main = main, branch = branch, version = seed, review = review.text("id"), candidate = review.text("candidateSha256"),
            bundle = set.text("id"), pin = set.text("sha256"), document = set.required("documents").values().last().text("sha256"),
            definition = reports.text("created"), invitation = directory.required("created").text("id"),
            member = directory.required("members").values().single { it.text("subject") == admin.subject }.text("id"),
            grant = scope.model, members = directory.text("revision"), definitions = reports.text("revision"),
            servicePrincipal = created.text("servicePrincipalId"), key = created.text("keyId"), servicePrincipals = robot.text("revision"),
            search = search.text("id"), searchRevision = search.text("revision"),
        ) to created.text("key")
    }

    /**
     * The settings both installations start with. The Git bindings name repositories on a loopback port that nothing
     * listens on: a Git request that is let through reaches its binding and fails there, without a network or a forge.
     */
    private fun settings(codec: PassThroughCodec, gitRoot: Path, outbox: Path, bundles: Path): Array<String> {
        val closed = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val identity = Files.writeString(temporary.resolve("git-identity"), "")
        val knownHosts = Files.writeString(temporary.resolve("git-known-hosts"), "")
        val git = SCOPES.flatMapIndexed { index, scope ->
            val prefix = "--linked-archi.git.repositories[$index]"
            val remote = "ssh://git@127.0.0.1:$closed/${scope.tenant}-${scope.workspace}"
            listOf("$prefix.tenant-id=${scope.tenant}", "$prefix.model-id=${scope.model}", "$prefix.work-url=$remote-work",
                "$prefix.publication-url=$remote-published", "$prefix.identity-file=$identity")
        }
        return (listOf("--linked-archi.models.git-root=$gitRoot", "--linked-archi.models.codec=${codec.entry}",
            "--linked-archi.models.bundle-directory=$bundles", "--linked-archi.web.public-origin=$ORIGIN",
            "--linked-archi.git.outbox-root=$outbox", "--linked-archi.git.known-hosts=$knownHosts") + git).toTypedArray()
    }

    private fun seed(db: Connection, issuer: String) {
        db.autoCommit = false
        for (tenant in TENANTS) mutate(db, "INSERT INTO tenants (id, name) VALUES (?, ?)", tenant, "Tenant $tenant")
        for (scope in SCOPES) {
            mutate(db, "INSERT INTO workspaces (tenant_id, id, name) VALUES (?, ?, ?)", scope.tenant, scope.workspace,
                "${scope.workspace} of ${scope.tenant}")
        }
        for (subject in SCOPES.flatMap { it.members.keys }.distinct()) {
            mutate(db, "INSERT INTO principals (issuer, subject) VALUES (?, ?)", issuer, subject)
        }
        for (scope in SCOPES) for ((subject, role) in scope.members) {
            mutate(db, "INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role) VALUES (?, ?, ?, ?, ?)",
                scope.tenant, scope.workspace, issuer, subject, role)
        }
        db.commit()
    }

    /** Binds the stored model to its workspace for editing, with every graph for each member to read, and to write but for a viewer. */
    private fun bind(db: Connection, scope: Scope, issuer: String) {
        db.autoCommit = false
        mutate(db, """
            INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend, editing_enabled, require_graph_grants)
            VALUES (?, ?, ?, ?, 'git', true, true)
        """.trimIndent(), scope.tenant, scope.model, scope.workspace, scope.namespace + "model")
        for ((subject, role) in scope.members) mutate(db, """
            INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
            VALUES (?, ?, ?, ?, ?::text[], ?::text[])
        """.trimIndent(), scope.tenant, scope.model, issuer, subject, ALL_GRAPHS, if (role == "viewer") "{}" else ALL_GRAPHS)
        db.commit()
    }

    /** A workspace of the test: its tenant, its model, and its members with their roles. */
    private data class Scope(val tenant: String, val workspace: String, val model: String, val members: Map<String, String>) {
        val administrator get() = members.entries.single { it.value == "administrator" }.key
        val namespace get() = "https://example.org/$tenant/$model/"
        val workspacePath get() = "/api/v1/tenants/$tenant/workspaces/$workspace"
        val modelPath get() = "/api/v1/tenants/$tenant/models/$model"
    }

    /**
     * What a request names: a workspace and its model, resources of theirs, and the revisions a write sends in If-Match.
     * [grant] is the model a member's grant names, and [key] the id of a service principal's key. A member who guesses
     * sends what the workspace's own members send.
     */
    private data class Target(
        val tenant: String, val workspace: String, val model: String,
        val main: String, val branch: String, val version: String, val review: String, val candidate: String,
        val bundle: String, val pin: String, val document: String, val definition: String, val invitation: String,
        val member: String, val grant: String, val members: String, val definitions: String,
        val servicePrincipal: String, val key: String, val servicePrincipals: String,
        val search: String, val searchRevision: String,
    ) {
        val workspacePath get() = "/api/v1/tenants/$tenant/workspaces/$workspace"
        val modelPath get() = "/api/v1/tenants/$tenant/models/$model"

        /** The same requests in this workspace, for resources that do not exist. */
        fun missing() = copy(main = "branch-$ABSENT", branch = "branch-$ABSENT", version = "version-$ABSENT",
            review = "review-$ABSENT", candidate = "c".repeat(64), bundle = "a".repeat(64), pin = "b".repeat(64),
            document = "d".repeat(64), definition = ABSENT, invitation = ABSENT, member = "oidc-" + "e".repeat(64), grant = "absent",
            servicePrincipal = ABSENT, key = ABSENT, search = ABSENT)

        /** The same requests in this tenant, in a workspace and a model that do not exist. */
        fun absent() = copy(workspace = "atlas", model = "absent")

        /** The same requests in a tenant, a workspace and a model that do not exist. */
        fun nowhere() = absent().copy(tenant = UNKNOWN_TENANT)
    }

    /** What a request names below a workspace or a model, taken from another target into one. */
    private enum class Leaf(val take: (Target, Target) -> Target) {
        MAIN({ into, from -> into.copy(main = from.main) }),
        BRANCH({ into, from -> into.copy(branch = from.branch) }),
        VERSION({ into, from -> into.copy(version = from.version) }),
        REVIEW({ into, from -> into.copy(review = from.review, candidate = from.candidate) }),
        SET({ into, from -> into.copy(bundle = from.bundle, pin = from.pin) }),
        DOCUMENT({ into, from -> into.copy(document = from.document) }),
        DEFINITION({ into, from -> into.copy(definition = from.definition) }),
        SEARCH({ into, from -> into.copy(search = from.search) }),
        INVITATION({ into, from -> into.copy(invitation = from.invitation) }),
        MEMBER({ into, from -> into.copy(member = from.member) }),
        GRANT({ into, from -> into.copy(grant = from.grant) }),
        SERVICE_PRINCIPAL({ into, from -> into.copy(servicePrincipal = from.servicePrincipal) }),
        KEY({ into, from -> into.copy(key = from.key) }),
    }

    /**
     * One request of a route family, made against what a [Target] names. [home] is the status an administrator of the
     * target's own workspace is answered, for a request that changes nothing there; [leaves] are what the request names
     * below the workspace or model.
     */
    private class Probe(
        val method: String, val home: Int?, val leaves: Set<Leaf>, val accept: String? = null,
        val ifMatch: ((Target) -> String)? = null, val body: ((Target) -> String)? = null, val path: (Target) -> String,
    ) {
        fun describe(target: Target) = "$method ${path(target)}"
    }

    /** What a request was answered: its status, media type and body, without the time and path a framework error adds. */
    private data class Answer(val status: Int, val type: String?, val body: String) {
        /** The code of an error the API answers in JSON. */
        val code: String? get() = runCatching { json.readTree(body).path("code").stringValue() }.getOrNull()

        companion object {
            fun of(response: HttpResponse<ByteArray>): Answer {
                val type = response.headers().firstValue("Content-Type").orElse(null)
                val text = response.body().decodeToString()
                val parsed = if (type?.startsWith("application/json") == true) runCatching { json.readTree(text) }.getOrNull() else null
                val body = (parsed as? ObjectNode)?.apply { remove("timestamp"); remove("path") }?.toString() ?: text
                return Answer(response.statusCode(), type, body)
            }
        }
    }

    /**
     * A signed-in account, with its browser and its session's CSRF token; or a program, with a service principal's
     * [key] and no session, which sends no CSRF token (PD-23).
     */
    private class Actor(val subject: String, val browser: HostedTestBrowser, val csrf: HostedCsrf?, val key: String? = null) {
        private val authorization = key?.let { mapOf("Authorization" to "Bearer $it") }.orEmpty()

        /** A request as a page of the account sends it: a write with the session's CSRF token and the revision it read. */
        fun send(status: Int, path: String, method: String = "GET", body: String? = null, ifMatch: String? = null): JsonNode {
            val headers = authorization + ifMatch?.let { mapOf("If-Match" to "\"$it\"") }.orEmpty()
            val response = browser.expectResponse(status, path, method, body, csrf?.takeIf { method != "GET" }, headers)
            return json.readTree(response.body())
        }

        fun answer(path: String): Answer = Answer.of(browser.response(path, headers = authorization))

        fun answer(probe: Probe, target: Target, headers: Map<String, String> = emptyMap()): Answer {
            val sent = buildMap {
                putAll(authorization)
                probe.accept?.let { put("Accept", it) }
                probe.ifMatch?.let { put("If-Match", "\"${it(target)}\"") }
                putAll(headers)
            }
            return Answer.of(browser.response(probe.path(target), probe.method, probe.body?.invoke(target),
                csrf?.takeIf { probe.method != "GET" }, sent))
        }
    }

    /** The browsers of the test, closed together. */
    private class Browsers : AutoCloseable {
        private val opened = mutableListOf<HostedTestBrowser>()

        fun signIn(app: ConfigurableApplicationContext, issuer: SyntheticOidcIssuer, subject: String): Actor =
            browser(app).also(opened::add).let { Actor(subject, it, it.login(issuer, subject)) }

        /** A program with the key of the service principal of [scope]: a client that never signed in. */
        fun withKey(app: ConfigurableApplicationContext, scope: Scope, key: String): Actor =
            Actor("key of ${scope.tenant}/${scope.workspace}", anonymous(app), null, key)

        fun anonymous(app: ConfigurableApplicationContext): HostedTestBrowser = browser(app).also(opened::add)

        override fun close() = opened.forEach(HostedTestBrowser::close)
    }

    /** Uses a session every 20 seconds, as an open page does, and keeps the statuses it is answered. */
    private class KeepAlive(browser: HostedTestBrowser) : AutoCloseable {
        val answers: MutableList<Int> = CopyOnWriteArrayList()
        private val timer = Executors.newSingleThreadScheduledExecutor()

        init {
            timer.scheduleWithFixedDelay({ answers += runCatching { browser.status(SESSION) }.getOrDefault(-1) }, 20, 20, TimeUnit.SECONDS)
        }

        override fun close() {
            timer.shutdownNow()
            timer.awaitTermination(20, TimeUnit.SECONDS)
        }
    }

    /** The mismatches of one check, reported together: a run names every route that answers otherwise. */
    private class Mismatches {
        private val found = mutableListOf<String>()

        fun expect(expected: Any?, actual: Any?, where: () -> String) {
            if (expected != actual) found += "${where()}: expected $expected, was $actual"
        }

        fun assertNone(check: String) =
            assertTrue(found.isEmpty(), "$check: ${found.size} mismatches\n" + found.take(40).joinToString("\n"))
    }

    /**
     * What the platform keeps: every table's rows, and every file of the model store, the Git outbox and the set
     * directory. The minute a key was last used is left out: each request with the key records it, refused or not.
     */
    private data class Stored(val tables: Map<String, String>, val files: Map<String, String>) {
        fun without(table: String) = copy(tables = tables - table)

        companion object {
            fun of(connection: Connection, roots: List<Path>): Stored {
                val tables = connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT tablename FROM pg_tables WHERE schemaname = 'public' ORDER BY tablename").use { rows ->
                        buildList { while (rows.next()) add(rows.getString(1)) }
                    }
                }
                return Stored(tables.associateWith { table ->
                    val row = if (table == "service_keys") "(to_jsonb(t) - 'last_used_at')::text" else "CAST(t AS text)"
                    connection.createStatement().use { statement ->
                        statement.executeQuery("""
                            SELECT count(*) || ' ' || coalesce(md5(string_agg($row, E'\n' ORDER BY $row)), '')
                              FROM public."$table" t
                        """.trimIndent()).use { rows -> rows.next(); rows.getString(1) }
                    }
                }, roots.flatMap { root ->
                    Files.walk(root).use { paths ->
                        paths.filter(Files::isRegularFile).map { "$root/${root.relativize(it)}" to digest(Files.readAllBytes(it)) }.toList()
                    }
                }.toMap())
            }
        }
    }

    private data class AuditEntry(val id: Long, val tenant: String, val workspace: String, val model: String?, val subject: String,
                                  val action: String, val outcome: String) {
        val shape get() = listOf(tenant, workspace, model, subject, action, outcome)
    }

    private companion object {
        const val ORIGIN = "https://platform.boundary.example.org"
        const val SESSION = "/api/v1/session"
        const val UNKNOWN_TENANT = "west"
        const val ABSENT = "00000000-0000-4000-8000-000000000000"
        const val AUDIT = "audit_events"
        const val ALL_GRAPHS = "{model,semantic,views,provenance}"
        const val LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel"
        const val TRIG = "application/trig"
        const val TURTLE = "text/turtle"

        /** Tomcat compares a session's idle time with its timeout in whole seconds: a margin past the minute. */
        val IDLE_LIMIT: Duration = Duration.ofSeconds(63)
        val json: JsonMapper = JsonMapper.builder().build()

        // Accounts of the synthetic issuer, named for what they are here.
        /** A member of a workspace in each tenant: a viewer in one and an editor in the other. */
        const val SWITCHER = "scoped-curator"
        /** Signed in to the installation with the one-minute timeout: one session is left idle, the other kept in use. */
        const val IDLE = "viewer"
        const val ACTIVE = "editor"

        val NORTH_ARCHITECTURE = Scope("north", "architecture", "shop",
            mapOf("admin" to "administrator", ACTIVE to "editor", IDLE to "viewer"))
        val NORTH_FINANCE = Scope("north", "finance", "ledger", mapOf("curator" to "administrator", SWITCHER to "viewer"))
        val SOUTH_ARCHITECTURE = Scope("south", "architecture", "shop", mapOf("outsider" to "administrator", "git-editor" to "editor"))
        val SOUTH_LOGISTICS = Scope("south", "logistics", "depot", mapOf("analyst" to "administrator", SWITCHER to "editor"))
        val SCOPES = listOf(NORTH_ARCHITECTURE, NORTH_FINANCE, SOUTH_ARCHITECTURE, SOUTH_LOGISTICS)
        val TENANTS = SCOPES.map { it.tenant }.distinct()

        /** A statement the guessed writes send: no request that names another workspace's resource reads it. */
        val GUESSED = "<https://example.org/guessed/graph/semantic> { <https://example.org/guessed/payments> <$LABEL> \"Guessed\"@en . }\n"
        val GUESSED_AFTER = GUESSED.replace("\"Guessed\"", "\"Guessed again\"")

        /** A request of each route of each hosted family: workspaces and models, versions and their exports, members and
         * invitations, service principals and their keys, report definitions, searches, metamodel sets and their documents, Git,
         * and editing. */
        val PROBES: List<Probe> = listOf(
            Probe("GET", 200, emptySet()) { it.workspacePath },
            Probe("PATCH", null, emptySet(), body = { encode(mapOf("name" to "Renamed by a guess")) }) { it.workspacePath },
            Probe("GET", 200, emptySet()) { "${it.workspacePath}/models" },
            Probe("POST", null, emptySet(), body = { newModel() }) { "${it.workspacePath}/models" },
            // A new model on a metamodel set names the set: only one its own workspace published (PD-16, PD-29).
            Probe("POST", null, setOf(Leaf.SET), body = {
                newModel(mapOf("assetBundle" to mapOf("id" to it.bundle, "sha256" to it.pin)))
            }) { "${it.workspacePath}/models" },
            Probe("PATCH", null, setOf(Leaf.GRANT), body = { encode(mapOf("editingEnabled" to true)) }) {
                "${it.workspacePath}/models/${it.grant}"
            },
            Probe("DELETE", null, setOf(Leaf.GRANT)) { "${it.workspacePath}/models/${it.grant}" },
            Probe("GET", 200, emptySet()) { "${it.modelPath}/editing-access" },
            Probe("GET", 200, emptySet()) { "${it.modelPath}/branches" },
            Probe("GET", 200, setOf(Leaf.BRANCH)) { "${it.modelPath}/branches/${it.branch}" },

            Probe("GET", 200, setOf(Leaf.VERSION)) { "${it.modelPath}/versions/${it.version}" },
            Probe("GET", 200, setOf(Leaf.VERSION), accept = TRIG) { "${it.modelPath}/versions/${it.version}/rdf" },
            Probe("GET", 200, setOf(Leaf.VERSION), accept = TURTLE) { "${it.modelPath}/versions/${it.version}/turtle" },
            Probe("GET", 200, setOf(Leaf.VERSION)) { "${it.modelPath}/versions/${it.version}/storage-manifest" },
            Probe("GET", 200, setOf(Leaf.VERSION)) { "${it.modelPath}/versions/${it.version}/asset-bundle" },
            Probe("GET", 200, setOf(Leaf.VERSION, Leaf.DOCUMENT), accept = TURTLE) {
                "${it.modelPath}/versions/${it.version}/asset-bundle/documents/${it.document}"
            },

            Probe("GET", 200, emptySet()) { "${it.workspacePath}/members" },
            Probe("POST", null, setOf(Leaf.GRANT), ifMatch = { it.members }, body = {
                encode(mapOf("subject" to "invitee", "role" to "viewer", "grants" to listOf(grant(it.grant))))
            }) { "${it.workspacePath}/members" },
            Probe("PUT", null, setOf(Leaf.MEMBER), ifMatch = { it.members }, body = {
                encode(mapOf("role" to "viewer", "grants" to emptyList<Any>()))
            }) { "${it.workspacePath}/members/${it.member}" },
            Probe("DELETE", null, setOf(Leaf.MEMBER), ifMatch = { it.members }) { "${it.workspacePath}/members/${it.member}" },
            Probe("POST", null, setOf(Leaf.GRANT), ifMatch = { it.members }, body = {
                encode(mapOf("email" to "guessed@example.test", "role" to "administrator", "grants" to listOf(grant(it.grant))))
            }) { "${it.workspacePath}/members/invitations" },
            Probe("DELETE", null, setOf(Leaf.INVITATION), ifMatch = { it.members }) {
                "${it.workspacePath}/members/invitations/${it.invitation}"
            },

            Probe("GET", 200, emptySet()) { "${it.workspacePath}/service-principals" },
            Probe("POST", null, setOf(Leaf.GRANT), ifMatch = { it.servicePrincipals }, body = {
                encode(mapOf("name" to "Guessed robot", "role" to "viewer", "grants" to listOf(grant(it.grant))))
            }) { "${it.workspacePath}/service-principals" },
            Probe("PUT", null, setOf(Leaf.SERVICE_PRINCIPAL), ifMatch = { it.servicePrincipals }, body = {
                encode(mapOf("name" to "Renamed robot", "role" to "viewer", "grants" to emptyList<Any>()))
            }) { "${it.workspacePath}/service-principals/${it.servicePrincipal}" },
            Probe("DELETE", null, setOf(Leaf.SERVICE_PRINCIPAL), ifMatch = { it.servicePrincipals }) {
                "${it.workspacePath}/service-principals/${it.servicePrincipal}"
            },
            Probe("POST", null, setOf(Leaf.SERVICE_PRINCIPAL), ifMatch = { it.servicePrincipals }) {
                "${it.workspacePath}/service-principals/${it.servicePrincipal}/keys"
            },
            Probe("DELETE", null, setOf(Leaf.SERVICE_PRINCIPAL, Leaf.KEY), ifMatch = { it.servicePrincipals }) {
                "${it.workspacePath}/service-principals/${it.servicePrincipal}/keys/${it.key}"
            },

            Probe("GET", 200, emptySet()) { "${it.modelPath}/report-definitions" },
            Probe("POST", null, emptySet(), ifMatch = { it.definitions }, body = { report("Guessed report") }) {
                "${it.modelPath}/report-definitions"
            },
            Probe("DELETE", null, setOf(Leaf.DEFINITION), ifMatch = { it.definitions }) {
                "${it.modelPath}/report-definitions/${it.definition}"
            },
            Probe("PUT", null, setOf(Leaf.DEFINITION), ifMatch = { it.definitions }) {
                "${it.modelPath}/report-definitions/${it.definition}/shared"
            },
            Probe("DELETE", null, setOf(Leaf.DEFINITION), ifMatch = { it.definitions }) {
                "${it.modelPath}/report-definitions/${it.definition}/shared"
            },

            Probe("GET", 200, emptySet()) { "${it.modelPath}/searches" },
            Probe("POST", null, emptySet(), body = { search("Guessed search") }) { "${it.modelPath}/searches" },
            Probe("PATCH", null, setOf(Leaf.SEARCH), ifMatch = { it.searchRevision }, body = { encode(mapOf("name" to "Renamed by a guess")) }) {
                "${it.modelPath}/searches/${it.search}"
            },
            Probe("DELETE", null, setOf(Leaf.SEARCH), ifMatch = { it.searchRevision }) { "${it.modelPath}/searches/${it.search}" },
            Probe("PUT", null, setOf(Leaf.SEARCH)) { "${it.modelPath}/searches/${it.search}/favourite" },
            Probe("DELETE", null, setOf(Leaf.SEARCH)) { "${it.modelPath}/searches/${it.search}/favourite" },
            Probe("PUT", null, setOf(Leaf.SEARCH)) { "${it.modelPath}/searches/${it.search}/opens-first" },
            Probe("DELETE", null, setOf(Leaf.SEARCH)) { "${it.modelPath}/searches/${it.search}/opens-first" },

            Probe("GET", 200, emptySet()) { "${it.workspacePath}/asset-bundles" },
            Probe("POST", null, emptySet(), body = { publication(it.tenant, it.workspace, "guessed") }) { "${it.workspacePath}/asset-bundles" },
            Probe("GET", 200, setOf(Leaf.SET)) { "${it.workspacePath}/asset-bundles/${it.bundle}" },
            Probe("POST", 200, setOf(Leaf.SET)) { "${it.workspacePath}/asset-bundles/${it.bundle}/check" },
            Probe("GET", 200, setOf(Leaf.SET, Leaf.DOCUMENT), accept = TURTLE) {
                "${it.workspacePath}/asset-bundles/${it.bundle}/documents/${it.document}"
            },

            // No forge answers the bound repositories: the status of a member's own branch is 503, not 404.
            Probe("GET", 503, setOf(Leaf.BRANCH)) { "${it.modelPath}/branches/${it.branch}/git" },
            Probe("POST", null, setOf(Leaf.BRANCH, Leaf.VERSION), body = {
                encode(mapOf("expectedHeadVersion" to it.version, "gitCommit" to "0".repeat(40)))
            }) { "${it.modelPath}/branches/${it.branch}/git" },
            Probe("POST", null, setOf(Leaf.BRANCH, Leaf.VERSION), body = { encode(mapOf("expectedHeadVersion" to it.version)) }) {
                "${it.modelPath}/branches/${it.branch}/git-publication"
            },

            Probe("POST", null, setOf(Leaf.VERSION), body = { encode(mapOf("name" to "guessed", "fromVersion" to it.version)) }) {
                "${it.modelPath}/branches"
            },
            Probe("POST", null, setOf(Leaf.BRANCH, Leaf.VERSION), body = { change(it.version, GUESSED, GUESSED_AFTER) }) {
                "${it.modelPath}/branches/${it.branch}/change-sets"
            },
            // A change that puts the model on a set names the set: only one its own workspace published (PD-16).
            Probe("POST", null, setOf(Leaf.SET), body = {
                change(it.version, GUESSED, GUESSED_AFTER, mapOf("assetBundle" to mapOf("id" to it.bundle, "sha256" to it.pin)))
            }) { "${it.modelPath}/branches/${it.branch}/change-sets" },
            Probe("POST", null, setOf(Leaf.BRANCH, Leaf.VERSION), body = {
                encode(mapOf("expectedHeadVersion" to it.version, "sourceRevision" to "guessed-revision", "snapshot" to part(GUESSED)))
            }) { "${it.modelPath}/branches/${it.branch}/source-refresh" },
            Probe("POST", null, setOf(Leaf.MAIN, Leaf.BRANCH, Leaf.VERSION), body = {
                encode(mapOf("sourceBranchId" to it.branch, "sourceVersion" to it.version, "expectedHeadVersion" to it.version))
            }) { "${it.modelPath}/branches/${it.main}/merges" },
            Probe("GET", 200, setOf(Leaf.BRANCH)) { "${it.modelPath}/branches/${it.branch}/reviews" },
            Probe("GET", 200, setOf(Leaf.BRANCH)) { "${it.modelPath}/branches/${it.branch}/versions" },
            Probe("GET", 200, setOf(Leaf.REVIEW)) { "${it.modelPath}/reviews/${it.review}" },
            Probe("GET", 200, setOf(Leaf.REVIEW), accept = TRIG) { "${it.modelPath}/reviews/${it.review}/rdf" },
            Probe("POST", null, setOf(Leaf.REVIEW, Leaf.VERSION), body = {
                encode(mapOf("expectedHeadVersion" to it.version, "expectedSourceHeadVersion" to it.version,
                    "choices" to listOf(mapOf("id" to "f".repeat(64), "side" to "source"))))
            }) { "${it.modelPath}/reviews/${it.review}/resolve" },
            Probe("POST", null, setOf(Leaf.REVIEW, Leaf.VERSION), body = {
                encode(mapOf("expectedHeadVersion" to it.version, "candidateSha256" to it.candidate))
            }) { "${it.modelPath}/reviews/${it.review}/publish" },
        )

        fun encode(value: Any): String = json.writeValueAsString(value)

        fun digest(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        fun part(trig: String) = mapOf("trig" to trig, "sha256" to digest(trig.toByteArray()))

        fun change(base: String, removed: String, added: String, extra: Map<String, Any> = emptyMap()) =
            encode(mapOf("baseVersion" to base, "removed" to part(removed), "added" to part(added)) + extra)

        fun grant(model: String, write: Boolean = false): Map<String, Any> {
            val graphs = listOf("model", "semantic", "views", "provenance")
            return mapOf("modelId" to model, "readRoles" to graphs, "writeRoles" to if (write) graphs else emptyList())
        }

        /** A request that adds a model under an identifier that nothing has. */
        fun newModel(extra: Map<String, Any> = emptyMap()) = encode(mapOf("id" to "guessed-model", "access" to "members", "rdf" to
            "<https://example.org/guessed/graph/model> { <https://example.org/guessed/model> a <https://meta.linked.archi/core#Model> . }\n") + extra)

        fun report(name: String) = encode(mapOf("name" to name, "assets" to "0".repeat(64), "definition" to mapOf("kind" to "element-list")))

        /** A search that is shared with everybody who reads the model. */
        fun search(name: String) = encode(mapOf("name" to name, "shared" to true, "definition" to mapOf("kind" to "inventory")))

        /** A set of two documents under the workspace's address, as an authoring tool generates one (PD-16). */
        fun publication(tenant: String, workspace: String, extension: String): String {
            val namespace = "$ORIGIN/meta/$tenant/$workspace/$extension/1.0.0/"
            return encode(mapOf("public" to true, "documents" to listOf("metamodel#Boundary", "onto#").map { local ->
                val iri = namespace + local
                mapOf("iri" to iri, "name" to "$extension-${local.substringBefore('#')}.ttl",
                    "content" to "<$iri> a <http://www.w3.org/2002/07/owl#Ontology> .\n")
            }))
        }

        /** A model of one element under the workspace's own IRIs: the two models named shop are different models. */
        fun model(scope: Scope) = """
            <${scope.namespace}graph/model> { <${scope.namespace}model> a <https://meta.linked.archi/core#Model> . }
            <${scope.namespace}graph/semantic> { <${scope.namespace}payments> <$LABEL> "Payments"@en . }
        """.trimIndent() + "\n"

        fun rename(scope: Scope, base: String): String {
            fun label(text: String) = "<${scope.namespace}graph/semantic> { <${scope.namespace}payments> <$LABEL> \"$text\"@en . }\n"
            return change(base, label("Payments"), label("Reviewed payments"))
        }

        /** What a proxy, or a caller, could add to a request to name the target's tenant and workspace (TEN-07). */
        fun forwarded(target: Target): Map<String, String> = mapOf(
            "X-Forwarded-For" to "203.0.113.7", "X-Forwarded-Host" to "platform.boundary.example.org", "X-Forwarded-Proto" to "https",
            "X-Forwarded-Prefix" to "/api/v1/tenants/${target.tenant}",
            "Forwarded" to "for=203.0.113.7;host=platform.boundary.example.org;proto=https",
            "X-Tenant-Id" to target.tenant, "X-Workspace-Id" to target.workspace,
        )

        /** An unsigned token a caller could make, claiming an administrator of the target's workspace (TEN-07). */
        fun forged(target: Target): String {
            fun segment(value: Map<String, Any>) = Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsBytes(value))
            return segment(mapOf("alg" to "none", "typ" to "JWT")) + "." +
                segment(mapOf("sub" to "admin", "tenant" to target.tenant, "workspace" to target.workspace, "role" to "administrator")) + "."
        }

        fun lastAudit(connection: Connection): Long = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT coalesce(max(id), 0) FROM audit_events").use { rows -> rows.next(); rows.getLong(1) }
        }

        fun audit(connection: Connection, after: Long): List<AuditEntry> = connection.prepareStatement("""
            SELECT id, tenant_id, workspace_id, model_id, actor_subject, action, outcome FROM audit_events WHERE id > ? ORDER BY id
        """.trimIndent()).use { statement ->
            statement.setLong(1, after)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(AuditEntry(rows.getLong(1), rows.getString(2), rows.getString(3), rows.getString(4),
                        rows.getString(5), rows.getString(6), rows.getString(7)))
                }
            }
        }

        fun JsonNode.text(name: String): String = checkNotNull(required(name).stringValue())
    }
}
