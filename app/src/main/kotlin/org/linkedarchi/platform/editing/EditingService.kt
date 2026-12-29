package org.linkedarchi.platform.editing

import java.util.ArrayDeque
import java.util.UUID
import org.eclipse.rdf4j.model.Model
import org.eclipse.rdf4j.model.Statement
import org.eclipse.rdf4j.model.impl.SimpleValueFactory
import org.eclipse.rdf4j.model.vocabulary.RDF

internal data class Editor(
    val id: String, val tenantId: String, val privileges: Set<String>,
    val read: Set<String>, val write: Set<String>,
    val workspaceReview: WorkspaceReview? = null,
) {
    fun requirePrivilege(privilege: String) {
        if (privilege !in privileges) throw EditingFailure(403, "forbidden", "This principal cannot perform the operation.")
    }
}

internal data class WorkspaceReview(val selfPublish: Boolean, val sourceBranchId: String? = null, val optional: Boolean = false)

/**
 * [revisions] answers which revision of a published metamodel set a bundle is, for the sets of the model's
 * workspace: a model on a set moves to another revision of it, and a branch takes a merge from an earlier one.
 * [authorNames] answers the name of a review's author by the author's id, or `null` when the caller knows no
 * name. Every review that this service returns carries that name. [historyRead] is the maximum number of version
 * records that one page of History reads (PD-24).
 */
internal class EditingService(
    private val store: EditingStore, private val rdf: EditingRdf, private val gitOutbox: GitOutbox? = null,
    private val revisions: (String) -> SetRevision? = { null },
    private val authorNames: (String) -> String? = { null },
    private val historyRead: Int = HISTORY_READ,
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
        return provisionModelSeed(store, key, definition, trig, gitSeed)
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
        val snapshot = scopedVersion(key, definition, version, editor.read)
        return snapshot.manifest to snapshot.trig
    }

    /**
     * Stages a change set. With [adopt] the change puts the model on that metamodel set: the candidate is
     * validated against the set and the review records it. The caller has checked that the set is one this
     * model may take. A version on the bundled assets adopts a set once, declaring its metamodels; a version
     * on a set moves to another revision of it, later or earlier, and declares what it declared.
     */
    fun submit(key: ModelKey, editor: Editor, branchId: String, base: String, removed: String, removedSha: String,
               added: String, addedSha: String, origin: String, message: String? = null, adopt: AssetBundle? = null): Review {
        editor.requirePrivilege("edit")
        val definition = definition(key, editor)
        val branch = branch(key, editor, branchId)
        requireEditableTarget(editor, branch.id)
        // A set decides how every graph of the model is read and checked: whoever adopts one writes all of them.
        if (adopt != null) checkWrite(editor, definition, definition.graphs.values)
        requireHead(branch, base)
        verifyDigest(removed, removedSha)
        verifyDigest(added, addedSha)
        val target = version(key, base)
        val pinned = target.pinnedAssets(definition)
        if (adopt != null) {
            if (pinned.id == adopt.id) throw EditingFailure(409, "already_integrated", "This version is on that metamodel set already.")
            val from = revisions(pinned.id)
            val to = revisions(adopt.id)
            if (pinned.id != BUNDLED_ASSETS_ID && (from == null || to == null || from.address != to.address))
                throw EditingFailure(422, "invalid_change_set",
                    "This model is on a metamodel set already. It takes another revision of that set, not another set.")
        }
        val before = rdf.read(target.trig, definition.graphs.values)
        val subtractions = rdf.read(removed, definition.graphs.values)
        val additions = rdf.read(added, definition.graphs.values)
        return stageDelta(key, editor, definition, branch, target, before, subtractions, additions, origin,
            message = message?.trim()?.takeIf(String::isNotEmpty), adopt = adopt,
            adoption = adopt != null && pinned.id == BUNDLED_ASSETS_ID)
    }

    fun refreshSource(key: ModelKey, editor: Editor, branchId: String, expected: String, revision: String,
                      trig: String, sha: String): Review {
        val definition = definition(key, editor)
        if (editor.workspaceReview?.sourceBranchId != branchId) missing()
        editor.requirePrivilege("refresh-source")
        val branch = branch(key, editor, branchId)
        if (branch.name == "main")
            throw EditingFailure(403, "forbidden", "Source refresh requires a dedicated branch.")
        checkWrite(editor, definition, definition.graphs.values)
        requireHead(branch, expected)
        if (!sourceRevisionId.matches(revision))
            throw EditingFailure(422, "invalid_change_set", "The source revision must be an opaque identifier of up to 128 characters.")
        verifyDigest(trig, sha)
        val target = version(key, expected)
        if (target.parents.isNotEmpty() && target.sourceRefresh == null)
            throw EditingFailure(422, "invalid_change_set", "The source branch must start from the imported seed or an approved source refresh.")
        val before = rdf.read(target.trig, definition.graphs.values)
        val incoming = rdf.read(trig, definition.graphs.values)
        val removed = before - incoming
        val added = incoming - before
        if (removed.isEmpty() && added.isEmpty())
            throw EditingFailure(409, "already_integrated", "The source branch already contains this RDF snapshot.")
        return stageDelta(key, editor, definition, branch, target, before, removed, added,
            "import", SourceRefresh(revision, sha))
    }

    /** [adoption]: the change declares the metamodels of [adopt], which the version is the first to take. */
    private fun stageDelta(key: ModelKey, editor: Editor, definition: ModelDefinition, branch: Branch, target: Version,
                           before: Model, subtractions: Collection<Statement>, additions: Collection<Statement>,
                           origin: String, sourceRefresh: SourceRefresh? = null, message: String? = null,
                           adopt: AssetBundle? = null, adoption: Boolean = false): Review {
        val touched = (subtractions.asSequence() + additions.asSequence()).map { checkNotNull(it.context).stringValue() }.toSet()
        checkWrite(editor, definition, touched)
        if (!before.containsAll(subtractions))
            throw EditingFailure(422, "invalid_change_set", "A removed RDF quad is missing from the base version.")
        val candidate = rdf.write((before - subtractions) + additions)
        return saveCandidate(key, editor, definition.copy(assetBundle = adopt ?: target.pinnedAssets(definition)),
            branch, target.id, null, candidate, origin, targetTriG = target.trig, sourceRefresh = sourceRefresh, message = message,
            adopt = adopt, adoption = adoption)
    }

    fun previewMerge(key: ModelKey, editor: Editor, targetBranch: String, sourceBranch: String,
                     target: String, source: String): Review {
        editor.requirePrivilege("edit")
        val definition = definition(key, editor)
        checkWrite(editor, definition, definition.graphs.values)
        val branch = branch(key, editor, targetBranch)
        requireEditableTarget(editor, branch.id)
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
        val pinned = definition.copy(assetBundle = get(target).pinnedAssets(definition))
        // The target decides the set. A source from before the target adopted one is on the bundled assets, and a
        // source from before the target moved to a later revision of its set is on an earlier one.
        val sourceAssets = get(source).pinnedAssets(definition)
        if (sourceAssets.id != pinned.assetBundle.id && sourceAssets.id != BUNDLED_ASSETS_ID) {
            val from = revisions(sourceAssets.id)
            val to = revisions(pinned.assetBundle.id)
            if (from == null || to == null || from.address != to.address)
                throw EditingFailure(409, "merge_conflict", "The source branch is on a metamodel set this branch has not adopted. Adopt the set on this branch first.")
            if (from.number > to.number)
                throw EditingFailure(409, "merge_conflict", "The source branch is on a later revision of this branch's metamodel set. Move this branch to that revision first.")
        }
        val result = rdf.merge(get(base).trig, get(target).trig, get(source).trig, pinned)
        return if (result.trig != null) saveCandidate(key, editor, pinned, branch, base, source, result.trig, "merge",
            targetTriG = get(target).trig)
        else Review(newId("review"), targetBranch, base, target, source, "conflicted", editor.id,
            "merge", null, conflicts = result.conflicts,
            resolution = result.resolutionGroups.takeIf { it.isNotEmpty() }?.let { ReviewResolution(sourceBranch, sourceHead, it) },
        ).also { store.saveReview(key, it) }
    }

    fun resolveMerge(key: ModelKey, editor: Editor, reviewId: String, expected: String,
                     expectedSource: String, choices: Map<String, String>): Review {
        editor.requirePrivilege("edit")
        val definition = definition(key, editor)
        checkWrite(editor, definition, definition.graphs.values)
        val review = visibleReview(key, editor, reviewId)
        requireEditableTarget(editor, review.branchId)
        val resolution = review.resolution
        val source = review.sourceVersion
        if (review.state != "conflicted" || resolution == null || source == null)
            throw EditingFailure(409, "merge_conflict", "This review requires a new merge preview or edits on a branch.")
        val targetBranch = branch(key, editor, review.branchId)
        if (expected != review.targetVersion) headChanged()
        requireHead(targetBranch, expected)
        requireSourceHead(key, editor, resolution, expectedSource)
        if (choices.keys != resolution.groups.map { it.id }.toSet() || choices.values.any { it != "target" && it != "source" })
            throw EditingFailure(422, "invalid_change_set", "Choose a side for every displayed conflict group.")

        val target = version(key, expected)
        val pinned = definition.copy(assetBundle = target.pinnedAssets(definition))
        val candidate = rdf.merge(version(key, review.baseVersion).trig, target.trig, version(key, source).trig,
            pinned, choices).trig ?: throw EditingFailure(422, "validation_failed", "The choices leave unresolved conflicts.")
        return saveCandidate(key, editor, pinned, targetBranch, review.baseVersion, source, candidate, "merge",
            targetTriG = target.trig, resolution = resolution.copy(groups = emptyList()), resolvedFrom = review.id)
    }

    fun ingestGit(key: ModelKey, editor: Editor, branchId: String, expected: String, commit: String, git: GitInbox): Review {
        editor.requirePrivilege("ingest")
        val definition = definition(key, editor)
        checkWrite(editor, definition, definition.graphs.values)
        val branch = branch(key, editor, branchId)
        requireHead(branch, expected)
        val base = version(key, expected)
        val bases = setOfNotNull(base.gitCommit, gitOutbox?.publishedCommit(key, base.id))
        if (bases.isEmpty())
            throw EditingFailure(422, "invalid_change_set", "The branch base is missing its Git binding.")
        val trig = git.read(key, branch.name, commit, bases)
        rdf.read(trig, definition.graphs.values)
        return saveCandidate(key, editor, definition.copy(assetBundle = base.pinnedAssets(definition)),
            branch, expected, null, trig, "la-gram", commit, targetTriG = base.trig)
    }

    fun ingestHostedGit(key: ModelKey, editor: Editor, branchId: String, expected: String, commit: String,
                        git: HostedGitBinding): Review {
        editor.requirePrivilege("ingest")
        val definition = definition(key, editor)
        checkWrite(editor, definition, definition.graphs.values)
        val branch = branch(key, editor, branchId)
        requireEditableTarget(editor, branch.id)
        requireHead(branch, expected)
        val base = version(key, expected)
        val trig = git.read(key, branch, base, commit)
        return saveCandidate(key, editor, definition.copy(assetBundle = base.pinnedAssets(definition)),
            branch, expected, null, trig, "la-gram", commit, targetTriG = base.trig)
    }

    fun listReviews(key: ModelKey, editor: Editor, branchId: String): List<Map<String, Any>> {
        val branch = branch(key, editor, branchId)
        val fullRead = editor.read.containsAll(definition(key, editor).graphs.keys)
        return store.reviewSummaries(key, branchId).asSequence()
            .filter { canSeeReview(editor, it.authorId, fullRead) }
            .map { if (it.state != "published" && it.targetVersion != branch.headVersion) it.copy(state = "stale") else it }
            .sortedWith(compareBy<ReviewSummary> { it.state == "published" || it.state == "stale" }
                .thenByDescending { it.createdAt }.thenBy { it.id })
            .map { it.json(authorNames(it.authorId)) }.toList()
    }

    /**
     * Lists the versions of branch [branchId] for History, newest first along their first parents (PD-24). The list
     * starts at the branch's head, or after version [before], which is the `next` of the page before. With
     * [element] it holds only the versions that changed that element or a relationship with an end at it, each
     * with those changes, and ends with the version that added the element.
     *
     * One call reads at most [historyRead] versions' records and gives the last one it read as `next`, so a long
     * search takes several calls. A change with a line in a graph the editor does not read is left out, and so is
     * a version that is left with no change to show.
     */
    fun versions(key: ModelKey, editor: Editor, branchId: String, element: String?, before: String?, limit: Int): Map<String, Any> {
        val definition = definition(key, editor)
        val branch = branch(key, editor, branchId)
        if (limit !in 1..MAX_HISTORY_PAGE)
            throw EditingFailure(422, "invalid_change_set", "Ask for 1 to $MAX_HISTORY_PAGE versions at a time.")
        if (element != null && !absoluteIri.matches(element))
            throw EditingFailure(422, "invalid_change_set", "Name the element by its absolute IRI.")
        val fullRead = editor.read.containsAll(definition.graphs.keys)
        val page = mutableListOf<Pair<VersionRecord, List<ConceptChange>?>>()
        var next: String? = null
        var unrecorded = false
        var hidden = false
        var started = before == null
        var read = 0
        store.firstParents(key, before ?: branch.headVersion, if (before == null) historyRead else historyRead + 1) { record ->
            // The walk from [before] starts with that version, which the page before listed.
            if (!started) {
                started = true
                return@firstParents true
            }
            read++
            val first = record.parents.isEmpty()
            if (!first && record.changes == null) unrecorded = true
            val concerning = record.changes?.filter { element == null || it.concerns(element) }
            val shown = concerning?.filter { change -> change.graphs.all(editor.read::contains) }
            if (concerning != null && shown != null && shown.size < concerning.size) hidden = true
            val listed = when {
                element != null -> !shown.isNullOrEmpty() || (first && inFirstVersion(key, definition, editor, record.id, element,
                    known = before == null && !unrecorded && !hidden))
                // Without an element every version is listed, unless all its changes are in graphs the editor does not read.
                else -> shown == null || shown.isNotEmpty() || concerning.isNullOrEmpty()
            }
            if (listed) page.add(record to shown)
            // Nothing older concerns the element than the version that added it, whether or not the editor sees that change.
            val added = element != null && concerning.orEmpty().any { it.subject == element && it.status == "added" }
            when {
                added || first -> false
                page.size == limit || read == historyRead -> {
                    next = record.id
                    false
                }
                else -> true
            }
        }
        if (!started) missing()
        // A version published before versions named their review has the review's id in its own.
        val reviews = page.mapNotNull { (record, _) -> reviewOf(record) }.toSet()
        val summaries = store.reviewSummariesOf(key, reviews)
        val versions = page.map { (record, shown) ->
            buildMap {
                put("id", record.id)
                put("parents", record.parents)
                record.publishedAt?.let { put("publishedAt", it.toString()) }
                record.publishedBy?.let { put("publishedBy", it) }
                reviewOf(record)?.let(summaries::get)?.let { summary ->
                    put("origin", summary.origin)
                    put("authorId", summary.authorId)
                    authorNames(summary.authorId)?.let { put("authorName", it) }
                    summary.message?.let { put("message", it) }
                    summary.createdAt?.let { put("createdAt", it.toString()) }
                    // The review itself is opened as Review allows, while what it published is shown to every reader.
                    if (canSeeReview(editor, summary.authorId, fullRead)) put("review", summary.id)
                }
                if (record.parents.isNotEmpty()) when {
                    shown == null -> put("recorded", false)
                    element == null -> put("counts", changeStatuses.associateWith { status -> shown.count { it.status == status } })
                    else -> put("changes", shown.map(ConceptChange::json))
                }
            }
        }
        return buildMap {
            put("versions", versions)
            next?.let { put("next", it) }
            put("unrecorded", unrecorded)
        }
    }

    /**
     * Returns true when the model's first version [id] has [element] in a graph that [editor] reads. The list of an
     * element ends with that version when no recorded version added the element. [known] is true when the walk read
     * every later version, found each one's changes recorded and hid none of the element's from [editor]: the element
     * was then in the first version, and its RDF is not read. Otherwise the version is read, for example on a page
     * that starts where an earlier page ended.
     */
    private fun inFirstVersion(key: ModelKey, definition: ModelDefinition, editor: Editor, id: String, element: String,
                               known: Boolean): Boolean {
        if (known) return true
        val readable = definition.graphs.filterKeys(editor.read::contains).values.toSet()
        val subject = SimpleValueFactory.getInstance().createIRI(element)
        return readModelTriG(version(key, id).trig, definition.graphs.values).filter(subject, null, null)
            .any { it.context?.stringValue() in readable }
    }

    private fun reviewOf(record: VersionRecord): String? =
        record.reviewId ?: record.id.removePrefix("version-").takeIf { record.parents.isNotEmpty() && it.startsWith("review-") }

    private fun canSeeReview(editor: Editor, authorId: String, fullRead: Boolean): Boolean {
        val own = authorId == editor.id
        if (editor.workspaceReview == null) return fullRead || own
        return (own && "edit" in editor.privileges) || (fullRead && "publish" in editor.privileges)
    }

    fun getReview(key: ModelKey, editor: Editor, reviewId: String): Map<String, Any> =
        reviewJson(key, visibleReview(key, editor, reviewId))

    /** Returns the fields of [review] for an answer, with the author's name when [authorNames] knows it. */
    fun reviewJson(key: ModelKey, review: Review): Map<String, Any> = review.json(key, authorNames(review.authorId))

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
        val fullRead = editor.read.containsAll(definition.graphs.keys)
        if (!canSeeReview(editor, review.authorId, fullRead)) missing()
        if (fullRead) return if ("edit" in editor.privileges && editor.write.containsAll(definition.graphs.keys)) review
            else review.copy(resolution = null)
        // Findings may describe graph content that is out of this editor's scope.
        val visible = definition.graphs.filterKeys { it in editor.read }
        return review.copy(candidate = review.candidate?.let { scopedModelTriG(it, definition, visible.values) },
            findings = emptyList(), conflicts = emptyList(), resolution = null, sourceRefresh = null)
    }

    fun publish(key: ModelKey, editor: Editor, reviewId: String, expected: String, sha: String): Map<String, Any> {
        return publishVersion(key, editor, reviewId, expected, sha).manifest
    }

    fun publishVersion(key: ModelKey, editor: Editor, reviewId: String, expected: String, sha: String,
                       operationId: UUID? = null, direct: Boolean = false): PublishedModelPublication {
        if (direct) {
            editor.requirePrivilege("edit")
            if (editor.workspaceReview?.optional != true)
                throw EditingFailure(403, "review_policy", "Direct saves require optional workspace review.")
        } else editor.requirePrivilege("publish")
        val definition = definition(key, editor)
        if (editor.workspaceReview == null) checkWrite(editor, definition, definition.graphs.values)
        else if (!editor.read.containsAll(definition.graphs.keys))
            throw EditingFailure(403, "forbidden_graph", "Publication requires access to the full reviewed candidate.")
        val review = store.review(key, reviewId) ?: missing()
        if (direct) {
            if (editor.id != review.authorId) missing()
            if (review.origin != "workspace" || review.sourceVersion != null || review.gitCommit != null || review.sourceRefresh != null)
                throw EditingFailure(403, "review_policy", "Only the author's own workspace change set can be saved directly.")
        }
        if (review.sourceRefresh == null) {
            requireEditableTarget(editor, review.branchId)
        } else if (editor.workspaceReview?.sourceBranchId != review.branchId || branch(key, editor, review.branchId).name == "main") {
            throw EditingFailure(403, "forbidden", "This review requires a current source-branch binding.")
        }
        if (!direct && editor.id == review.authorId && editor.workspaceReview?.selfPublish != true)
            throw EditingFailure(403, "review_policy", "A separate reviewer must publish this candidate.")
        if (review.state == "conflicted")
            throw EditingFailure(409, "merge_conflict", "Resolve the merge conflict before publication.")
        if (review.state != "ready" || review.candidate == null)
            throw EditingFailure(422, "validation_failed", "The candidate is blocked by validation.")
        if (expected != review.targetVersion) headChanged()
        if (sha != sha256(review.candidate))
            throw EditingFailure(409, "candidate_mismatch", "The digest does not identify the reviewed candidate.")
        val target = version(key, expected)
        if (editor.workspaceReview != null) {
            val before = rdf.read(target.trig, definition.graphs.values)
            val after = rdf.read(review.candidate, definition.graphs.values)
            val changedGraphs = ((before - after) + (after - before)).map { checkNotNull(it.context).stringValue() }.toSet()
            checkWrite(editor, definition, changedGraphs)
        }
        // A set decides how every graph is read and checked: whoever publishes its adoption writes all of them.
        if (review.assetBundle != null) checkWrite(editor, definition, definition.graphs.values)
        val versionId = "version-${review.id}"
        val pin = review.assetBundle ?: target.pinnedAssets(definition)
        val onBundled = pin.id == BUNDLED_ASSETS_ID
        // The pin of the bundled assets records what validated the version: the set of the kernel that validated
        // this candidate, which is a later one than the target's after the installation took a newer kernel.
        val pinned = review.bundledAssetsSha256?.takeIf { onBundled }?.let { AssetBundle(BUNDLED_ASSETS_ID, it) } ?: pin
        val candidate = Version(versionId, listOfNotNull(expected, review.sourceVersion), review.candidate,
            review.gitCommit, editor.id, pinned, review.sourceRefresh, operationId,
            if (onBundled) null else review.bundledAssetsSha256 ?: target.bundledAssets(definition),
            reviewId = review.id, changes = review.changes, names = review.names)
        val created = if (store.version(key, versionId) == null) {
            requireHead(branch(key, editor, review.branchId), expected)
            if (review.resolvedFrom != null) {
                val resolution = checkNotNull(review.resolution)
                requireSourceHead(key, editor, resolution, resolution.sourceHeadVersion)
            }
            store.publish(key, review.branchId, expected, candidate).also { published ->
                if (!published && store.version(key, versionId) == null) headChanged()
            }
        } else false
        val (bundled, previous) = bundledAssetsChange(definition, target, candidate, review.assetBundle != null)
        return PublishedModelPublication(snapshot(key, editor, versionId).first, review.branchId, created,
            review.assetBundle?.id, bundled, previous)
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
            versionManifest(key, definition, it)
        }
    }

    fun deliverHostedGit(key: ModelKey, editor: Editor, branchId: String, expected: String,
                         git: HostedGitBinding): Map<String, Any> {
        editor.requirePrivilege("export")
        val definition = definition(key, editor)
        if (!editor.read.containsAll(definition.graphs.keys))
            throw EditingFailure(403, "forbidden_graph", "Git publication requires read access to all model graphs.")
        val branch = branch(key, editor, branchId)
        requireHead(branch, expected)
        return git.deliver(key, branch, { version(key, it) }, { versionManifest(key, definition, it) }) {
            reviewedGitCommits(key, branch.headVersion)
        }
    }

    /** The forge state of a branch, for a member who could deliver it or submit its working commit. */
    fun hostedGitStatus(key: ModelKey, editor: Editor, branchId: String, git: HostedGitBinding): Map<String, Any> {
        if ("export" !in editor.privileges) editor.requirePrivilege("ingest")
        val definition = definition(key, editor)
        if (!editor.read.containsAll(definition.graphs.keys))
            throw EditingFailure(403, "forbidden_graph", "Git access requires read access to all model graphs.")
        val branch = branch(key, editor, branchId)
        return git.status(key, branch, reviewedGitCommits(key, branch.headVersion))
    }

    /** Git commits already reviewed into this version's recent history: a working ref on one of them holds no new work. */
    private fun reviewedGitCommits(key: ModelKey, head: String): Set<String> {
        val commits = mutableSetOf<String>()
        val seen = mutableSetOf<String>()
        val queue = ArrayDeque(listOf(head))
        while (queue.isNotEmpty() && seen.size < REVIEWED_HISTORY) {
            val id = queue.removeFirst()
            if (!seen.add(id)) continue
            val version = store.version(key, id) ?: continue
            version.gitCommit?.let(commits::add)
            queue.addAll(version.parents)
        }
        return commits
    }

    private fun saveCandidate(key: ModelKey, editor: Editor, definition: ModelDefinition, branch: Branch, base: String,
                              source: String?, candidate: String, origin: String, commit: String? = null,
                              targetTriG: String, resolution: ReviewResolution? = null, resolvedFrom: String? = null,
                              sourceRefresh: SourceRefresh? = null, message: String? = null, adopt: AssetBundle? = null,
                              adoption: Boolean = false): Review {
        verifyModel(candidate, definition)
        val validation = rdf.validate(candidate, definition, targetTriG, adoption = adoption, reveal = adopt != null)
        val portable = if (commit == null) validation.canonical ?: candidate else candidate
        return Review(newId("review"), branch.id, base, branch.headVersion, source,
            if (validation.blocked) "blocked" else "ready", editor.id, origin,
            if (validation.blocked) null else portable, commit, findings = validation.findings,
            resolution = resolution, resolvedFrom = resolvedFrom, sourceRefresh = sourceRefresh, message = message,
            assetBundle = adopt, bundledAssetsSha256 = validation.bundledAssets,
            // A blocked candidate is never published, so its changes and the model's names are not kept.
            changes = validation.changes.takeUnless { validation.blocked },
            names = validation.names.takeUnless { validation.blocked }).also { store.saveReview(key, it) }
    }

    private fun requireEditableTarget(editor: Editor, branchId: String) {
        if (editor.workspaceReview?.sourceBranchId == branchId)
            throw EditingFailure(403, "forbidden", "This branch accepts only reviewed source refreshes.")
    }

    private fun requireSourceHead(key: ModelKey, editor: Editor, resolution: ReviewResolution, expected: String) {
        if (expected != resolution.sourceHeadVersion || branch(key, editor, resolution.sourceBranchId).headVersion != expected)
            throw EditingFailure(409, "head_changed", "The source head differs from the preview. Preview the merge again.")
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
        /** Versions read back from a head when looking for reviewed Git submissions. */
        const val REVIEWED_HISTORY = 24

        /** Maximum number of version records that one page of History reads by default (PD-24). */
        const val HISTORY_READ = 500

        /** Maximum number of versions on one page of History. */
        const val MAX_HISTORY_PAGE = 100
        val branchName = Regex("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}")
        fun missing(): Nothing = throw EditingFailure(404, "not_found", "The requested resource was not found.")
        fun headChanged(): Nothing = throw EditingFailure(409, "head_changed", "The target head differs from the reviewed version.")
        fun verifyDigest(text: String, expected: String) {
            if (sha256(text) != expected)
                throw EditingFailure(422, "invalid_change_set", "The supplied RDF digest does not match the payload.")
        }
    }
}

internal fun verifyModel(trig: String, definition: ModelDefinition) {
    val quads = readModelTriG(trig, definition.graphs.values)
    val vf = SimpleValueFactory.getInstance()
    val modelType = vf.createIRI("https://meta.linked.archi/core#Model")
    val modelTypes = quads.filter(null, RDF.TYPE, modelType)
    if (modelTypes.size != 1 || !modelTypes.contains(vf.createIRI(definition.modelIri), RDF.TYPE,
            modelType, vf.createIRI(definition.graphs.getValue("model"))))
        throw EditingFailure(422, "unsupported_dataset", "The version must preserve exactly one model identity in the model graph.")
}

internal fun provisionModelSeed(store: EditingStore, key: ModelKey, definition: ModelDefinition, trig: String,
                                gitSeed: String? = null, bundledAssets: String? = null, names: List<ModelName>? = null): Branch {
    val seed = Version(newId("version"), emptyList(), trig, gitSeed, assetBundle = definition.assetBundle,
        bundledAssetsSha256 = bundledAssets.takeIf { definition.assetBundle.id != BUNDLED_ASSETS_ID }, names = names)
    val main = Branch(newId("branch"), "main", seed.id)
    if (!store.provision(key, definition, main, seed))
        throw EditingFailure(409, "branch_exists", "This model identifier is already in use.")
    return main
}

private fun newId(prefix: String) = "$prefix-${UUID.randomUUID()}"
