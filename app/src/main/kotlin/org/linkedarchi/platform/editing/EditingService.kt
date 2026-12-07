package org.linkedarchi.platform.editing

import java.util.ArrayDeque
import java.util.UUID
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.RDF

internal data class Editor(
    val id: String, val tenantId: String, val privileges: Set<String>,
    val read: Set<String>, val write: Set<String>,
) {
    fun requirePrivilege(privilege: String) {
        if (privilege !in privileges) throw EditingFailure(403, "forbidden", "This principal cannot perform the operation.")
    }
}

internal class EditingService(
    private val store: EditingStore, private val rdf: EditingRdf, private val gitOutbox: GitOutbox? = null,
) : AutoCloseable {
    fun bootstrap(key: ModelKey, editor: Editor, modelIri: String, trig: String, sha: String, gitSeed: String?): Branch {
        editor.requirePrivilege("provision")
        verifyDigest(trig, sha)
        if (!modelIri.endsWith("/model") || !runCatching { java.net.URI.create(modelIri).isAbsolute }.getOrDefault(false))
            throw EditingFailure(422, "unsupported_dataset", "A model needs an absolute Linked.Archi model IRI.")
        val namespace = modelIri.removeSuffix("model")
        val definition = ModelDefinition(modelIri, rdf.assetBundle, graphRoles.associateWith { "${namespace}graph/$it" })
        verifyModel(trig, definition)
        if (rdf.validate(trig, definition).blocked)
            throw EditingFailure(422, "validation_failed", "The initial model did not pass its pinned shape validation.")
        val seed = Version(newId("version"), emptyList(), trig, gitSeed)
        val main = Branch(newId("branch"), "main", seed.id)
        if (!store.provision(key, definition, main, seed))
            throw EditingFailure(409, "branch_exists", "This model identifier is already in use.")
        return main
    }

    fun list(key: ModelKey, editor: Editor): List<Branch> {
        definition(key, editor)
        return store.branches(key)
    }

    fun branch(key: ModelKey, editor: Editor, id: String): Branch =
        list(key, editor).firstOrNull { it.id == id } ?: missing()

    fun createBranch(key: ModelKey, editor: Editor, name: String, fromVersion: String): Branch {
        editor.requirePrivilege("edit")
        definition(key, editor)
        version(key, fromVersion)
        if (!branchName.matches(name)) throw EditingFailure(422, "invalid_change_set", "Use a branch name of 1–128 letters, digits, dots, underscores or hyphens.")
        val branch = Branch(newId("branch"), name, fromVersion)
        if (!store.createBranch(key, branch))
            throw EditingFailure(409, "branch_exists", "This branch name is already in use.")
        return branch
    }

    fun snapshot(key: ModelKey, editor: Editor, id: String): Pair<Map<String, Any>, String> {
        val definition = definition(key, editor)
        val version = version(key, id)
        val visible = definition.graphs.filterKeys { it in editor.read }
        val trig = if (visible == definition.graphs) version.trig else scopedRdf(version.trig, definition, visible.values)
        return manifest(key, definition, version, visible, trig) to trig
    }

    private fun manifest(key: ModelKey, definition: ModelDefinition, version: Version,
                         visible: Map<String, String>, trig: String): Map<String, Any> = buildMap {
        val complete = visible == definition.graphs
        put("id", version.id)
        put("modelId", key.modelId)
        put("modelIri", definition.modelIri)
        put("parents", version.parents)
        put("assetBundle", definition.assetBundle.json())
        put("graphs", visible.map { (role, graph) -> mapOf("role" to role, "iri" to graph) })
        put("sha256", sha256(trig))
        put("complete", complete)
        version.gitCommit?.takeIf { complete }?.let { put("gitCommit", it) }
    }

    fun submit(key: ModelKey, editor: Editor, branchId: String, base: String, removed: String, removedSha: String,
               added: String, addedSha: String, origin: String): Review {
        editor.requirePrivilege("edit")
        val definition = definition(key, editor)
        val branch = branch(key, editor, branchId)
        requireHead(branch, base)
        verifyDigest(removed, removedSha)
        verifyDigest(added, addedSha)
        val before = rdf.read(version(key, base).trig, definition.graphs.values)
        val subtractions = rdf.read(removed, definition.graphs.values)
        val additions = rdf.read(added, definition.graphs.values)
        checkWrite(editor, definition, (subtractions.contexts() + additions.contexts()).map { it.stringValue() })
        if (!before.containsAll(subtractions))
            throw EditingFailure(422, "invalid_change_set", "A removed RDF quad is missing from the base version.")
        val candidate = rdf.write((before - subtractions) + additions)
        return saveCandidate(key, editor, definition, branch, base, null, candidate, origin)
    }

    fun previewMerge(key: ModelKey, editor: Editor, targetBranch: String, sourceBranch: String,
                     target: String, source: String): Review {
        editor.requirePrivilege("edit")
        val definition = definition(key, editor)
        checkWrite(editor, definition, definition.graphs.values)
        val branch = branch(key, editor, targetBranch)
        requireHead(branch, target)
        val sourceHead = branch(key, editor, sourceBranch).headVersion
        val history = mutableMapOf<String, Version>()
        fun get(id: String): Version = history.getOrPut(id) { version(key, id) }
        if (source !in ancestors(sourceHead, ::get)) missing()
        val targetAncestors = ancestors(target, ::get)
        if (source in targetAncestors)
            throw EditingFailure(409, "already_integrated", "The target already contains the source version.")
        val shared = targetAncestors.intersect(ancestors(source, ::get))
        val superseded = shared.flatMap { get(it).parents }.toSet()
        val base = (shared - superseded).singleOrNull()
            ?: throw EditingFailure(409, "merge_conflict", "This merge requires one unambiguous common ancestor.")
        val result = rdf.merge(get(base).trig, get(target).trig, get(source).trig, definition)
        return if (result.trig != null) saveCandidate(key, editor, definition, branch, base, source, result.trig, "merge")
        else Review(newId("review"), targetBranch, base, target, source, "conflicted", editor.id,
            "merge", null, conflicts = result.conflicts).also { store.saveReview(key, it) }
    }

    fun ingestGit(key: ModelKey, editor: Editor, branchId: String, expected: String, commit: String, git: GitInbox): Review {
        editor.requirePrivilege("ingest")
        val definition = definition(key, editor)
        checkWrite(editor, definition, definition.graphs.values)
        val branch = branch(key, editor, branchId)
        requireHead(branch, expected)
        val base = version(key, expected)
        val publishedParent by lazy { gitOutbox?.publishedCommit(key, base.id) }
        if (base.gitCommit == null && publishedParent == null)
            throw EditingFailure(422, "invalid_change_set", "The branch base is missing its Git binding.")
        val trig = git.read(key, branch.name, commit) { parent -> parent == base.gitCommit || parent == publishedParent }
        rdf.read(trig, definition.graphs.values)
        return saveCandidate(key, editor, definition, branch, expected, null, trig, "la-gram", commit)
    }

    fun getReview(key: ModelKey, editor: Editor, reviewId: String): Map<String, Any> =
        visibleReview(key, editor, reviewId).json(key)

    fun reviewRdf(key: ModelKey, editor: Editor, reviewId: String): String {
        val review = visibleReview(key, editor, reviewId)
        if (review.state == "conflicted")
            throw EditingFailure(409, "merge_conflict", "This review needs conflict resolution.")
        return review.candidate
            ?: throw EditingFailure(422, "validation_failed", "This review has no publishable candidate.")
    }

    private fun visibleReview(key: ModelKey, editor: Editor, reviewId: String): Review {
        val definition = definition(key, editor)
        val review = store.review(key, reviewId) ?: missing()
        if (definition.graphs.keys.all { it in editor.read }) return review
        if (review.authorId != editor.id) missing()
        // Findings may describe graph content that is out of this editor's scope.
        val visible = definition.graphs.filterKeys { it in editor.read }
        return review.copy(candidate = review.candidate?.let { scopedRdf(it, definition, visible.values) },
            findings = emptyList(), conflicts = emptyList())
    }

    fun publish(key: ModelKey, editor: Editor, reviewId: String, expected: String, sha: String): Map<String, Any> {
        editor.requirePrivilege("publish")
        val definition = definition(key, editor)
        checkWrite(editor, definition, definition.graphs.values)
        val review = store.review(key, reviewId) ?: missing()
        if (editor.id == review.authorId)
            throw EditingFailure(403, "review_policy", "A separate reviewer must publish this candidate.")
        if (review.state == "conflicted")
            throw EditingFailure(409, "merge_conflict", "Resolve the merge conflict before publication.")
        if (review.state != "ready" || review.candidate == null)
            throw EditingFailure(422, "validation_failed", "The candidate is blocked by validation.")
        if (expected != review.targetVersion) headChanged()
        if (sha != sha256(review.candidate))
            throw EditingFailure(409, "candidate_mismatch", "The digest does not identify the reviewed candidate.")
        val versionId = "version-${review.id}"
        val candidate = Version(versionId, listOfNotNull(expected, review.sourceVersion), review.candidate,
            review.gitCommit, editor.id)
        if (store.version(key, versionId) == null) {
            requireHead(branch(key, editor, review.branchId), expected)
            if (!store.publish(key, review.branchId, expected, candidate) && store.version(key, versionId) == null)
                headChanged()
        }
        return snapshot(key, editor, versionId).first
    }

    fun publishGit(key: ModelKey, editor: Editor, branchId: String, expected: String): GitPublication {
        val outbox = gitOutbox ?: missing()
        editor.requirePrivilege("export")
        val definition = definition(key, editor)
        if (!editor.read.containsAll(definition.graphs.keys))
            throw EditingFailure(403, "forbidden_graph", "Git publication requires read access to all model graphs.")
        val branch = branch(key, editor, branchId)
        requireHead(branch, expected)
        return outbox.publish(key, branch, { version(key, it) }) {
            manifest(key, definition, it, definition.graphs, it.trig)
        }
    }

    private fun saveCandidate(key: ModelKey, editor: Editor, definition: ModelDefinition, branch: Branch, base: String,
                              source: String?, candidate: String, origin: String, commit: String? = null): Review {
        verifyModel(candidate, definition)
        val validation = rdf.validate(candidate, definition)
        return Review(newId("review"), branch.id, base, branch.headVersion, source,
            if (validation.blocked) "blocked" else "ready", editor.id, origin,
            if (validation.blocked) null else candidate, commit, findings = validation.findings).also { store.saveReview(key, it) }
    }

    private fun scopedRdf(trig: String, definition: ModelDefinition, graphs: Collection<String>): String =
        rdf.write(rdf.read(trig, definition.graphs.values).filter { it.context?.stringValue() in graphs })

    private fun verifyModel(trig: String, definition: ModelDefinition) {
        val quads = rdf.read(trig, definition.graphs.values)
        val vf = SimpleValueFactory.getInstance()
        val modelTypes = quads.filter(null, RDF.TYPE, vf.createIRI("https://meta.linked.archi/core#Model"))
        if (modelTypes.size != 1 || !modelTypes.contains(vf.createIRI(definition.modelIri), RDF.TYPE,
                vf.createIRI("https://meta.linked.archi/core#Model"), vf.createIRI(definition.graphs.getValue("model"))))
            throw EditingFailure(422, "unsupported_dataset", "The version must preserve exactly one model identity in the model graph.")
    }

    private fun definition(key: ModelKey, editor: Editor): ModelDefinition {
        if (editor.tenantId != key.tenantId || editor.read.isEmpty()) missing()
        return store.model(key) ?: missing()
    }

    private fun version(key: ModelKey, id: String): Version = store.version(key, id) ?: missing()

    private fun checkWrite(editor: Editor, definition: ModelDefinition, iris: Collection<String>) {
        if (definition.graphs.any { (role, iri) -> iri in iris && (role !in editor.write || role !in editor.read) })
            throw EditingFailure(403, "forbidden_graph", "The operation includes a graph outside the permitted write scope.")
    }

    private fun ancestors(start: String, lookup: (String) -> Version): Set<String> {
        val seen = linkedSetOf<String>()
        val remaining = ArrayDeque(listOf(start))
        while (remaining.isNotEmpty()) {
            val id = remaining.removeFirst()
            if (seen.add(id)) remaining.addAll(lookup(id).parents)
        }
        return seen
    }

    private fun requireHead(branch: Branch, expected: String) {
        if (branch.headVersion != expected) headChanged()
    }

    override fun close() = store.close()

    private companion object {
        val branchName = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
        fun newId(prefix: String) = "$prefix-${UUID.randomUUID()}"
        fun missing(): Nothing = throw EditingFailure(404, "not_found", "The requested resource was not found.")
        fun headChanged(): Nothing = throw EditingFailure(409, "head_changed", "The target head differs from the reviewed version.")
        fun verifyDigest(text: String, expected: String) {
            if (sha256(text) != expected)
                throw EditingFailure(422, "invalid_change_set", "The supplied RDF digest does not match the payload.")
        }
    }
}
