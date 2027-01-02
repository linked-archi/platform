# Decision register

Platform decisions with their status, the reason for each, and what it commits us to. The superseded
evaluations further down this section of the site are kept as history.

| Status | Means |
|---|---|
| **Proposed** | recommended and used as the working baseline; to be accepted, changed or rejected before the gate named |
| **Accepted** | agreed; the plan and the code follow it |
| **Superseded** | replaced by a later decision, which names it; kept, never deleted or renumbered |

A new decision takes the next number. A changed decision is a new entry that supersedes the old one.

| ID | Decision | Status | Gate |
|---|---|---|---|
| [PD-01](#pd-01) | Build on the existing platform, not from scratch | Accepted, 2026-11-20; workspace location superseded by PD-13 | — |
| [PD-02](#pd-02) | Phase two is a LeanIX-familiar EA workspace over Linked.Archi models | Accepted, 2026-11-18; default metamodel superseded by PD-17 | — |
| [PD-03](#pd-03) | Clean-room rule: no Turbo EA or SAP LeanIX code, text or assets | Accepted, 2026-11-18 | — |
| [PD-04](#pd-04) | Licence: Apache-2.0 for every repository | Accepted, 2026-11-20 | — |
| [PD-05](#pd-05) | One kernel shared with la-gram | Superseded by PD-14, 2026-11-20 | — |
| [PD-06](#pd-06) | Logical graph roles for editable models, physical contexts by manifest | Accepted, 2026-11-20; roles of a model version extended by PD-18 | — |
| [PD-07](#pd-07) | IRIs are minted by the kernel, in the DD-41 layout | Accepted, 2026-11-20 | — (open item before F02) |
| [PD-08](#pd-08) | Every mutation is a change set | Accepted, 2026-11-20; graph limit extended by PD-18, document superseded by PD-20 | — |
| [PD-09](#pd-09) | Screens are generated from the metamodel assets | Accepted, 2026-11-20 | — |
| [PD-10](#pd-10) | Editing track before V1 breadth | Accepted, 2026-11-20 | — |
| [PD-11](#pd-11) | Authorize edits per workspace and graph scope, with an editor role | Accepted, 2026-11-20 | — |
| [PD-12](#pd-12) | la-gram interoperates through Git first, rooms later | Accepted, 2026-11-20; binding, delivery and ingress superseded by PD-20 | — |
| [PD-13](#pd-13) | The EA workspace is a separate, embeddable app | Accepted, 2026-11-20 | — |
| [PD-14](#pd-14) | The kernel is its own repository; la-gram migrates to it | Accepted, 2026-11-20 | — |
| [PD-15](#pd-15) | Shared view renderers are published from this repository | Accepted, 2026-12-15 | — |
| [PD-16](#pd-16) | One metamodel authoring engine, from the Metamodel Studio | Accepted, 2026-11-24; W08's screens on the engine superseded by PD-21 | — |
| [PD-17](#pd-17) | Any Linked.Archi metamodel, ArchiMate 4.0 the bundled default; fixed screens; two-tool gates | Accepted, 2026-11-24; reworded the same day | E1/A, E2/B |
| [PD-18](#pd-18) | Preserve model provenance separately from platform audit | Accepted, 2026-12-15 | — |
| [PD-19](#pd-19) | la-gram's preview and editing packages are released with la-gram, under its version | Accepted, 2026-12-05; the workspace's kernel superseded by PD-22 | — |
| [PD-20](#pd-20) | Independent model branches and reviewed graph-aware merges | Accepted, 2026-12-15 | — |
| [PD-21](#pd-21) | Administration edits extensions in the Metamodel Studio's own page | Accepted, 2026-12-15; which revisions the studio opens superseded by PD-25 | — |
| [PD-22](#pd-22) | The workspace may take a newer kernel before la-gram's packages are released on it | Accepted, 2026-12-17 | — |
| [PD-23](#pd-23) | Service principals belong to a workspace, get keys from its administrators, and only propose | Accepted, 2026-12-18 | — |
| [PD-24](#pd-24) | History is recorded when a change is validated, and read along a branch's first parents | Accepted, 2026-12-22 | — |
| [PD-25](#pd-25) | The studio may replace the descriptions it writes in its own words when it edits a revision | Accepted, 2026-12-23 | — |
| [PD-26](#pd-26) | A release is an image and a starter, under a version that says when an integrator has to act | Accepted, 2026-12-26 | — |
| [PD-27](#pd-27) | Models are listed by the names they give themselves, which each version records | Accepted, 2026-12-28 | — |
| [PD-28](#pd-28) | The database keeps settings, access and what people say about a model; the model keeps the architecture | Accepted, 2026-12-29 | — |
| [PD-29](#pd-29) | An administrator adds a model with one checked request that can be repeated | Accepted, 2026-12-29 | — |
| [PD-30](#pd-30) | An administrator turns editing on for a model and removes one, and a removed model keeps its data | Accepted, 2026-12-30 | — |
| [PD-31](#pd-31) | Members see each other's names and never the addresses, and each account keeps its own settings | Accepted, 2026-12-30 | — |
| [PD-32](#pd-32) | An account keeps searches for a model and shares them, and a search is changed in place | Accepted, 2027-01-02 | — |
| [PD-33](#pd-33) | An account keeps report definitions of its own, and sharing one moves it | Accepted, 2027-01-02 | — |

## PD-01 Build on the existing platform, not from scratch {#pd-01}

**Status:** Accepted, 2026-11-20. Where the EA workspace lives is superseded by [PD-13](#pd-13): it is its own
repository, not `ui/apps/workspace`. The rest of this decision stands.

**Context.** The repository holds the requirements, architecture, plan, catalog contract, OpenAPI and JSON
Schemas, twelve adapter descriptors and qualification fixtures. Its code is small: about 1 400 lines of Kotlin with
about 1 300 lines of tests in `app/`, and about 1 900 lines of Vue packages in `ui/packages/`. The backend is an
unauthenticated JDK `HttpServer` bound to loopback, and its data model is import-only (acquired versions,
datasets).

**Decision.** Keep the repository and build on it. Keep the documentation, contracts, qualification fixtures, the
RDF4J store code and its RDF 1.2 compatibility tests, the import pipeline (it becomes one way to bring a model in),
and the `graph-view`, `capability-map` and `report-view` packages. Replace what cannot carry editing: the hosted API
uses Spring Boot, as the [architecture](architecture.md#runtime-and-ownership) already plans, and the EA workspace
is a new app, `ui/apps/workspace`, beside `ui/apps/portal`. The prototype stays runnable until its replacement
journey passes, as M1 already requires.

**Consequences.** One documentation set and one set of contracts. New code is held to the existing contract tests.

**Alternatives.** *Start from scratch*: rejected, because it would re-derive the same requirements and architecture.
*Extend the prototype server*: rejected, because it has no authentication, no framework and no notion of an
editable model.

## PD-02 Phase two is a LeanIX-familiar EA workspace over Linked.Archi models {#pd-02}

**Status:** Accepted, 2026-11-18.

**Decision.** Phase two (V2, [MOD-01–MOD-07](requirements.md#phase-two-model-modification)) is an enterprise
architecture workspace whose navigation a LeanIX user recognises: Home, Inventory, Reports, Diagrams and
Administration, a search that jumps straight to a fact sheet, and a fact-sheet page with its sections, relations,
subscriptions, comments, to-dos and resources. Underneath, it edits **the same RDF models la-gram opens**, under
la-gram's principles:

1. the RDF store is the model of record, and every screen is a projection of it;
2. the metamodel is data: types, fields, permitted relationships, lifecycle, notation, viewpoints and reports come
   from loaded Linked.Archi assets;
3. SHACL is the contract for what a form offers and what validation reports;
4. the published vocabulary is used exactly (`arch:inModel`, `arch:inView`, qualified relationships with the plain
   triple, `arch-vis` geometry).

**Default superseded by [PD-17](#pd-17), 2026-11-24.** The original choice was:
LeanIX v4 (`linked-archi-meta/modelingLanguages/leanIX`) is the first metamodel loaded, not a special case.
ArchiMate, C4, Backstage and the other published languages use the same screens.

**Consequences.** No screen hard-codes a type, field or relationship. A gap found in an asset is fixed in
`linked-archi-meta`, not in UI code.

**Alternatives.** *Rewrite Turbo EA's features*: rejected, because of its licence (PD-03), its size and pace (630
releases from December 2025 to November 2026), and because its metamodel is JSONB, not a published vocabulary.
*la-gram alone*: rejected, because it is a single-user modeller with no inventory, review or multi-user access.

## PD-03 Clean-room rule {#pd-03}

**Status:** Accepted, 2026-11-18.

**Decision.** Nothing is taken from Turbo EA (FSL-1.1-MIT) or SAP LeanIX: no code, UI text, documentation, seed or
demo data, catalogues, icons, screenshots or visual design, and no product names or marks. Features and navigation
are specified from public documentation and our own requirements. The only LeanIX-specific input is the LeanIX
vocabulary in `linked-archi-meta`, derived from SAP's public meta-model documentation.

**Consequences.** The platform can carry its own licence (PD-04). Reviews check that new screens and texts are
written from our specifications.

## PD-04 Licence: Apache-2.0 for every repository {#pd-04}

**Status:** Accepted, 2026-11-20.

**Context.** This repository has no `LICENSE` file, and the UI packages declare `UNLICENSED`. la-gram is
Apache-2.0. The kernel ([PD-14](#pd-14)) is copied from la-gram's code, and the workspace ([PD-13](#pd-13)) is meant
to be embedded in other organisations' solutions.

**Decision.** Apache-2.0 for the kernel, the workspace, the shared view renderers ([PD-15](#pd-15)) and the
platform server.

- **Why it suits the workspace and renderers.** They are embedded in other organisations' solutions. A permissive
  licence with a patent grant is what corporate legal departments approve fastest.
- **Why not AGPL-3.0 for the server.** It would oblige hosted forks to publish their changes, but it is commonly on
  enterprise deny lists. That would keep the server out of the in-house use the workspace is for.

**Consequences.**

- Every new repository gets `LICENSE`, `NOTICE` and package metadata at creation: the workspace now, the kernel in
  K01.
- This repository gets its root `LICENSE` and `NOTICE` with P01.
- Its UI packages change from `UNLICENSED` with R01.
- Contributions are accepted under the same licence; no contributor agreement is required.

**Alternatives.** *AGPL-3.0 for the server*: rejected, for the adoption reason above.

## PD-05 One kernel shared with la-gram {#pd-05}

**Status:** Superseded, 2026-11-20, by [PD-14](#pd-14): the kernel is its own repository instead of a package
inside la-gram. Kept as proposed.

**Context.** la-gram's `src/rdf-engine`, `src/metamodel-manager` and `src/model-manager` import only `n3`,
`oxigraph`, `rdf-validate-shacl` and `@rdfjs/types` (checked 2026-11-18): no canvas and no UI. Between them they
load metamodels, decide permitted relationships, mint IRIs, create and delete concepts with the triples la-gram
writes, diff and merge models, validate, and run model questions.

**Proposal.** Extract them into one package, `@linked-archi/kernel`, which la-gram and the workspace both consume.
la-gram's diagram canvas follows later as a separately packaged web component for the Diagrams area (E10). The
extraction is a la-gram task, following la-gram's own workflow.

**Consequences.** Both tools produce the same IRIs, the same relationship resources, the same Turtle and the same
findings, because they run the same code. A shared conformance suite (M0) checks that the Kotlin validator agrees.
The kernel is versioned, and a breaking change takes a major version.

**Alternatives.** *Reimplement the rules in the workspace*: rejected, because the two would drift. *Copy la-gram
sources into this repository*: rejected for the same reason.

## PD-06 Logical graph roles for editable models, physical contexts by manifest {#pd-06}

**2026-11-24 compatibility finding:** la-gram now writes a fourth model graph, `provenance`.
The original role list below needs a versioned contract revision before F02 completes; see [PD-18](#pd-18).
Resolved by PD-18 on 2026-12-15: a model version has the roles `model`, `semantic`, `views` and
`provenance`, in `contracts/schemas/model-version-manifest.schema.json`.

**Status:** Accepted, 2026-11-20. The roles of a model version are extended by [PD-18](#pd-18), 2026-12-15.

**Context.** A la-gram file holds a model in three graphs: `{ns}graph/model`, `{ns}graph/semantic` and
`{ns}graph/views` (DD-15). On load, la-gram merges every graph into one and splits them again on save, so any other
graph in a file comes back inside `semantic`. The prototype stores imports in platform contexts,
`https://model.localhost/imports/{importId}/graphs/{index}`, mapped by a manifest, and consumers must not guess
graph IRIs ([capability inventory](capability-inventory.md#compatibility-findings-that-determine-the-implementation-order),
finding 1). Two immutable versions of one model, stored under their logical IRIs, would collide in one repository.

**Decision.** Physical contexts stay platform-minted, one set per model version, and the manifest maps them
(DAT-02). The manifest also records each graph's logical role and, where it has one, its logical IRI. Export
restores the logical IRIs.

- **Roles** are a closed list, held in `contracts/schemas/dataset.schema.json`. A new role takes a contract version.

  | Role | Holds | In an exported la-gram file |
  |---|---|---|
  | `model` | the `arch:Model` resource | yes, as `{ns}graph/model` |
  | `semantic` | elements, relationships, views, membership | yes, as `{ns}graph/semantic` |
  | `views` | `arch-vis` geometry | yes, as `{ns}graph/views` |
  | `source` | a snapshot as imported, for a source-owned or overlaid model | no |
  | `derived` | the output of derivation rules | no |
  | `metamodel` | a pinned metamodel document | no |

- **A manifest entry** has `role`, `logicalIri` (when the graph has one), `context` (the physical context) and
  `sha256` of its canonical N-Quads.
- **A converter's output** maps its graphs onto these roles in its adapter descriptor. A graph that fits none is
  refused, never guessed.
- **A local file** has no physical contexts: its graphs are the roles, as la-gram writes them.

**Consequences.**

- The round trip is the acceptance test of F02: a la-gram model imported and exported gives identical canonical
  Turtle and TriG.
- Platform-only data (review state, derived values, provenance) does not travel inside model files, because la-gram
  would absorb it.

## PD-07 IRIs are minted by the kernel, in the DD-41 layout {#pd-07}

**Status:** Accepted, 2026-11-20. It follows DD-41 in `linked-archi-meta` (revised 2026-11-18: resources by kind,
shapes in their view, `{view}#node/{id}` and `{view}#link/{id}`).

**Decision.** The platform has no IRI scheme of its own. New IRIs are minted by the kernel ([PD-14](#pd-14)) in the layout
la-gram implements for DD-41. Imported IRIs are kept as they are.

**Open item, before F02.** The cross-repository IRI migration checklist and the converters' `iri-path-shape.md`
still describe the earlier layout, and must be brought in line before the platform relies on them.

## PD-08 Every mutation is a change set {#pd-08}

**2026-11-24 follow-up:** [PD-18](#pd-18) proposes explicit handling of model provenance; the original
three-role restriction below is not yet sufficient for lossless la-gram exchange. F03 must resolve it.
Resolved on 2026-12-15: a change set may change the `provenance` graph too ([PD-18](#pd-18)), and it carries its
removed and added quads as two TriG parts, each quad in its logical graph, in the editing API's `ChangeSet`
([PD-20](#pd-20)).

**Status:** Accepted, 2026-11-20. Its graph limit is extended by [PD-18](#pd-18), and its document and envelope are
superseded by [PD-20](#pd-20), 2026-12-15.

**Decision.** A form edit, a spreadsheet import, a la-gram save, a Git merge and an agent proposal are all one thing:
a **change set**. This is the shape of la-gram's merge fixtures and of its undo, which is an inverse diff. The server
validates, reviews and publishes change sets. It never accepts a whole model as an edit.

- **The document** is TriG 1.2 with two graphs named in the change set's own namespace: `{changeSet}#added` and
  `{changeSet}#removed`.
- **The envelope** is JSON, in `contracts/schemas/change-set.schema.json`:
  - identifier, model and base version;
  - author and origin: `workspace`, `la-gram`, `git`, `import` or `agent`;
  - intent (`save`, `propose`, `publish`) and a message;
  - the SHA-256 of the TriG.
- **Applying** removes, then adds. A removed triple that is not in the base is a conflict, not a no-op.
- **No blank nodes**, as in la-gram's model data. Triple terms are allowed, for `rdf:reifies`.
- **Only model graphs.** A change set touches only the `model`, `semantic` and `views` roles ([PD-06](#pd-06)).
  `source` and `derived` are written by the platform alone.
- **Conflicts** are found with the kernel's three-way merge against the newest version. They are reported by
  element, with la-gram's conflict kinds: a value, an end, a position or route, deleted-and-changed, placed twice.

**Consequences.**

- MOD-02 is met by one mechanism.
- Review shows the diff by element (the kernel's `model-diff`).
- The JSON Schema goes in `contracts/` (M0). The fixtures are shared with la-gram's merge fixtures and live in the
  kernel's conformance suite (K02).

## PD-09 Screens are generated from the metamodel assets {#pd-09}

**Status:** Accepted, 2026-11-20.

**Decision.**

- Sections and field order come from `sh:PropertyGroup`, `sh:group` and `sh:order`. Sections use
  language-tagged `rdfs:label` and fields use `sh:name` or the property's RDF label.
- Field editors come from `sh:datatype`, `sh:in`, `sh:class`, `sh:node` and `sh:maxCount`.
- Layers come from the taxonomy, and colours and glyphs from the notation.
- Concept and category labels use the existing language-tagged RDF labels in the ontology and taxonomy. This
  applies to every chosen metamodel. A general element heading uses the existing core class label.

Organisation authors set language-tagged names in their ontology and taxonomy through the Studio.
Quality feedback comes from the metamodel's SHACL findings. Any domain-specific measure needs its own
definition and use case.

**Consequences.**

- Originally S01 targeted `leanIX-shapes.ttl`. [PD-17](#pd-17) moves the first annotations to the bundled
  ArchiMate 4.0 shapes, with LeanIX retained as a compatibility case.
- la-gram's properties panel can follow the same groups.

## PD-10 Editing track before V1 breadth {#pd-10}

**Status:** Accepted, 2026-11-20.

**Context.** The plan started V2 only once V1 publication, lineage and access boundaries were stable. That put
months of tenant, connector and catalog work before any editing.

**Decision.** An editing track (E0–E4) runs beside the platform track (M0–M8). Its first two steps need no backend.
Server editing needs a thin foundation: one tenant with workspaces, OIDC sign-in, and a model registry with
versions (steps 1a and 2a of the platform track). V1 requirements and their acceptance are unchanged.
Only the order of delivery changes.

**Consequences.** 1a and 2a are the first slices of M1 and M2, built with their tests, not throwaway code. A
component both tracks need (the RDF4J loader, graph manifests, the validation runner) is built once, to the
stricter of the two exits.

## PD-11 Authorize edits per workspace and graph scope, with an editor role {#pd-11}

**Status:** Accepted, 2026-11-20.

**Context.** The LeanIX way of working has many people maintaining their own fact sheets and a few curators. With
curators alone able to edit, every owner would need curator rights.

**Decision.** Edits are authorized per workspace and per graph scope: a model, or a domain or confidentiality class
held in its own graph. Access is not decided per element.

- **Reading.** A user who may not read a scope receives exports without it.
- **Writing.** A change set that touches a scope the user may not write is refused as a whole.
- **An editor role** is added to TEN-03, between analyst and curator:

  | Workspace role | Reads | Queries, catalogs | Drafts and submits change sets | Reviews and publishes | Administers |
  |---|---|---|---|---|---|
  | viewer | ✓ | | | | |
  | analyst | ✓ | ✓ | | | |
  | editor (new) | ✓ | ✓ | ✓ | | |
  | curator | ✓ | ✓ | ✓ | ✓ | |
  | administrator | ✓ | ✓ | ✓ | ✓ | ✓ |

- **Review policy, per workspace:**
  - *four eyes*, the default: a curator other than the author publishes;
  - *self-publish*: a curator may publish their own change, for small teams.

**Alternatives.** *Per-element read scope*: rejected, because every query, count and export would have to be
rewritten, and a triple store cannot enforce it natively. *Curators only*: rejected, for the reason in the context.

## PD-12 la-gram interoperates through Git first, rooms later {#pd-12}

**Status:** Accepted, 2026-11-20. The binding, the delivery format and how la-gram's edits arrive are superseded
by [PD-20](#pd-20), 2026-12-15. Git first and rooms later, the platform as the publisher, review for every Git
change and no silent merge stand.

**Decision.** A model can be bound to a Git repository: one binding per model, to one branch.

- **The platform is the publisher.** Each published version is committed to the bound branch as la-gram Turtle, in
  la-gram's canonical form.
- **la-gram edits arrive by push:** to the bound branch, or by a merge request into it. The platform merges them
  with `la-gram-git` and creates a change set ([PD-08](#pd-08)) with origin `la-gram`. That change set goes through
  review like any other.
- **A push that conflicts** with an unpublished draft is held as its own change set, never merged silently.
- **Live collaboration** through authorized rooms follows in E4 (MOD-05), with la-gram as a client. The room server
  holds drafts, never published versions.

## PD-13 The EA workspace is a separate, embeddable app {#pd-13}

**Status:** Accepted, 2026-11-20. Supersedes where [PD-01](#pd-01) put the workspace.

**Context.** The workspace must also load inside in-house solutions, without the rest of the platform. As
`ui/apps/workspace` it would be built and released with the platform, and nothing would stop it from depending on
platform internals.

**Decision.** The workspace is its own repository, `linked-archi-workspace`. One source builds two things:

- an **embeddable package**: a Vue plugin and a custom element, `<la-workspace>`, which a page uses with no Vue and
  no build step of its own;
- a **standalone static site**, for local files, demonstrations and offline use.

It assumes no backend. It reads and writes models through a **model-source interface**: list and open models, read
a version, load metamodels, submit a change set ([PD-08](#pd-08)), and watch for changes. The workspace provides
three sources:

| Source | For |
|---|---|
| local file, through the kernel with Oxigraph in the browser | standalone use, demonstrations, offline work |
| the linked-archi-platform API | the platform: drafts, review, versions |
| a read-only SPARQL endpoint | browsing an existing triple store |

A host can implement the interface for its own backend.

The **host contract** is what an embedding page supplies and receives:

| Host supplies | Host receives |
|---|---|
| a function returning an access token (the workspace has no sign-in of its own) | navigation, selection, change submitted, error events |
| a base path, or hash routing | |
| theme values as CSS custom properties | |
| which metamodels to load (bundled or by IRI), the locale and the features to enable | |
| where its assets are served from (the Oxigraph WebAssembly file, bundled metamodels), so the host's Content Security Policy can allow them | |

The workspace has no global side effects: no global styles, no `window` globals and no service worker.

**Consequences.**

- The platform serves a pinned version of the published workspace build with the platform source and its session.
  It holds no copy of the workspace.
- The platform source is tested against this repository's published OpenAPI (`contracts/`).
- A plain HTML host page is part of the workspace's CI.
- `ui/apps/portal` keeps imports and exploration.
- The workspace is released and versioned independently of the platform.

**Alternatives.** *An independently buildable `ui/apps/workspace` in this repository*: rejected, because its
releases would follow the platform's and the repository boundary would not keep it free of platform internals.

## PD-14 The kernel is its own repository; la-gram migrates to it {#pd-14}

**Status:** Accepted, 2026-11-20. Supersedes [PD-05](#pd-05).

**Context.** PD-05 extracted the kernel inside la-gram. The kernel has two equal users, the platform with its
workspace and la-gram, and neither should own it. The context in PD-05 still holds: la-gram's `src/rdf-engine`,
`src/metamodel-manager` and `src/model-manager` depend on no canvas or UI code.

**Decision.**

- **Repository and package.** The kernel is its own repository, `linked-archi-kernel`. The owner selected
  `@linked.archi/kernel` on [public npm](npm-releases.md) for publication on 2026-11-29.
- **How it starts.** The three la-gram modules and their tests are copied out with their Git history. They are our
  own code, so no licence question arises.
- **Shared conformance suite.** The kernel repository also holds it: models with their expected IRIs, canonical
  Turtle and validation findings. The kernel, la-gram, the workspace and this repository's Kotlin validator all
  run it.
- **Public API.** Open a model, load metamodels, list types by layer, build the form for a type from its shapes,
  list permitted relationships, apply a change, diff, serialize.
- **Versioning.** Semantic versioning: a breaking change takes a major version.

**Migrating la-gram is a separate task.** It is la-gram's own task, following
la-gram's workflow. la-gram imports the package and deletes its copies, with no change in behaviour.

**Until the migration ends, the logic exists twice.** To keep the two from drifting:

- la-gram's CI runs the conformance suite from the start of the task;
- a fix to these modules is made in the kernel first, then copied to la-gram;
- new behaviour goes into the kernel only.

**Consequences.**

- The workspace and the platform start on the kernel without waiting for la-gram.
- la-gram's canvas is packaged for the workspace only once la-gram runs on the kernel, so the two share one kernel
  at runtime.
- K01 decides whether bundled metamodels ship in the kernel or in each app.

**Alternatives.** *Extract inside la-gram (PD-05)*: superseded. It would tie the platform to la-gram's releases.

## PD-15 Shared view renderers are published from this repository {#pd-15}

**Status:** Accepted, 2026-12-15, as R01 built it (below). Proposed with the gate R01, before W07.

**Context.** The workspace's reports and graph tab need `graph-core`, `graph-engine`, `graph-view`,
`capability-map`, `report-view` and `view-contracts`. This repository maintains their sources and boundary
checks in `ui/packages/`.

**Decision.** Keep them here, give them a licence ([PD-04](#pd-04)) and publish them as versioned packages. The
workspace depends on published versions, and `view-adapters` stays internal to the portal.

**Local qualification (2026-11-29).** The Portal builds and passes its browser workflow with all six
private Apache-2.0 candidates. The static explorer uses the packaged graph core and engine, and both
hosts share view contracts. The workspace pins the same capability-map, report-view and view-contracts
archives. R01 tracks release approval and installation from the registry.

**Published (2026-12-06).** The six are on public npm under `@linked.archi`, `report-view` at `0.1.1` and the
others at `0.1.0`, each registry copy the reviewed archive byte for byte ([release order](npm-releases.md)). The
workspace installs the ones it uses from npm by exact version. `view-adapters` stays unpublished, in the portal.

**Alternatives.**

- *Move them to the workspace repository*: the portal would then depend on the workspace's packages. Worth
  revisiting if the workspace becomes their main user.
- *A repository of their own*: more release work, for no consumer it would serve better today.

## PD-16 One metamodel authoring engine, from the Metamodel Studio {#pd-16}

**Status:** Accepted, 2026-11-24. Proposed 2026-11-22. With [PD-17](#pd-17), it is how an organisation tailors the
metamodel both tools use. W08 building screens of its own on the engine is superseded by [PD-21](#pd-21),
2026-12-15: Administration frames the studio's own page. The rest of this decision stands.

**Context.** Metamodels are read by one implementation, the kernel ([PD-14](#pd-14)). Two would write them:

- the Metamodel Studio (`tools/platform/metamodel-studio`), a browser tool and command line that design a whole
  Linked.Archi metamodel and generate its asset set: ontology, SHACL shapes, taxonomy with proposal orders,
  viewpoints, notation and the `arch:Metamodel` manifest;
- the workspace's Administration (its Req 14, ticket W08) with this repository's asset generator (F05), for
  workspace-specific types and fields.

[PD-05](#pd-05) rejected a second implementation of the model rules because the two would drift. Two generators of
the same assets would drift for the same reason. The studio already checks its output through the kernel: since
2026-11-21 the kernel, and la-gram with it, read every shape, line, line end and proposal order a generated set
gives.

**Decision.**

- **One engine.** The studio's project model, generator, importer and checks become one authoring engine, a
  TypeScript package. The studio, the workspace's Administration screens (W08) and F05 use it.
- **The kernel is its contract.** The engine's output is checked by loading it through the kernel. What the kernel
  reads from a generated set must be what its author designed.
- **The platform stores, it does not generate.** It versions generated asset sets and serves each at its IRIs, with
  content negotiation, as meta.linked.archi does, so la-gram and the workspace load them by IRI.
- **The Turtle is what is stored.** The engine imports a stored set to edit it again; generating, importing and
  generating again is lossless for its own output.
- **Two kinds of project.** A whole language, and an extension that pins a base metamodel by IRI and version and
  generates only its additions. Administration edits extensions.
- **K02 includes the engine's calls.** The kernel's frozen API covers the calls the engine makes: loading a set
  from given documents, the palette, notation, relationship table, proposal orders, metamodel asset completeness
  and type guide.

**Consequences.**

- F05 becomes storing, versioning and serving asset sets; W08 builds its screens on the engine.
- The studio's steps, tickets A1–A4:
  - A1 aligned it with core 0.6.0, core-vis and the kernel (done 2026-11-21);
  - A2 makes the engine the package;
  - A3 adds extension projects;
  - A4, after S01, adds the terms the workspace's forms need ([PD-09](#pd-09)).
- Where the engine lives, decided 2026-11-22: in the studio's repository, as `packages/engine`. The studio stays on
  GitHub, `linked-archi/metamodel-studio`; the move to GitLab was dropped on 2026-11-25, before it was made. Where
  the engine is published is decided with A2.

**Alternatives.**

- *A new module of the kernel*: not chosen. It widens the kernel beyond model logic while K02 freezes its API, and
  la-gram, the kernel's other main user, does not author metamodels.
- *Separate generators with shared fixtures*: rejected. Least coordination now, most drift later.

## PD-17 Any Linked.Archi metamodel, ArchiMate 4.0 the bundled default; fixed screens; two-tool gates {#pd-17}

**Status:** Accepted, 2026-11-24. Reworded the same day from *ArchiMate primary profile*, on the user's
clarification. It supersedes only PD-02's choice of the first metamodel. PD-02's screens and navigation, and the
clean-room rule (PD-03), stand. PD-09 is unchanged, with its first asset work moved from LeanIX to ArchiMate.

**Context.** The original requirement was ArchiMate as the metamodel, though it had not been stated, and a UI with
LeanIX's functionality and navigation. Those are two separate things: the metamodel decides what the screens
contain, and the screens stay the same whatever the metamodel. An organisation tailors its metamodel in the
Metamodel Studio ([PD-16](#pd-16)), and la-gram and the workspace both use the result.

**Decision.**

- **The metamodel is the chosen one, exactly as in la-gram.** The workspace works on any Linked.Archi metamodel la-gram
  loads:
  - one of the bundled languages;
  - a published one;
  - an organisation's own, or an extension of one of these, made in the Metamodel Studio (PD-16) and served by IRI.

  Types, layers, fields, sections, permitted relationships, viewpoints, model questions, deliverable templates,
  notation and language-tagged labels come from the loaded metamodel. Nothing in the workspace is specific to one
  language.
- **ArchiMate 4.0 is the bundled default,** as in la-gram: a new model and the demo use it, with ArchiMate 3.2 kept
  as it is when a model declares it. An opened model's declarations take precedence over the default.
- **Fixed screens, content from the metamodel.**

  | Fixed in the workspace | From the chosen metamodel |
  |---|---|
  | navigation, *Jump to…*, Home | element types, subtypes and layers |
  | Inventory: facet panel, grid, bulk actions, saved views | which facets and columns exist |
  | fact sheet: header, tabs, sections, relations panel, right-hand rail | fields, sections, their order, editors, authored labels |
  | *Add relation* | which relationship types are permitted between which types |
  | Reports, Review, Diagrams | viewpoints, model questions, deliverable templates, notation, colours, glyphs |

  - **When the metamodel has nothing for a region,** the region shows its empty state or hides that content. The
    layout does not change.
  - **Lifecycle, subscriptions, tags and status** are metamodel content like any other. When the chosen metamodel
    declares them, the facets, chips and reports that use them appear.
- **The workspace's UI mocks** are the reference for the look and feel. Their content is
  refilled from the default metamodel; their layout is kept.
- **Two-tool acceptance gates:**
  - **E1/A** requires both tools on the same kernel and assets, with bidirectional browser tests. L01 is therefore an
    E1 exit dependency. Preservation covers semantic data, identity, geometry, extension data and provenance. The
    tests cover the default metamodel, ArchiMate 3.2, and an extension generated by the Metamodel Studio: a model of
    that extension opens and edits the same way in both tools.
  - **E2/B** proves one versioned model through the API and Git, with conflict resolution; F04 is mandatory.
  - **E4/D** proves live collaboration separately. Local file interchange alone is not live or shared persistence.
  - **W06 local diagrams** use W04 and L02 on local files. La-gram stages edits with its own history and the
    workspace applies the result as one draft edit (workspace WD-51, 2026-11-28).

**Consequences.**

- S01 adds SHACL sections, field names and order to the default shapes. All chosen metamodels use the labels and
  language tags supplied by the ontology and taxonomy. The Studio authors these assets.
- LeanIX stays one of the metamodels the screens must handle; its tests remain as a compatibility case.
- Workspace requirements, design and plan, and this editing track, carry the same gates. K02a resolves browser and
  session integration; K02b freezes the API after W03, W04 and L01 exercise it. Remaining code and asset work is
  tracked as unimplemented, not implied by this decision.

**Alternatives.** *ArchiMate as a primary profile, LeanIX optional* (the first wording of this decision): replaced,
because it tied the workspace to one language where the target is the organisation's own metamodel.

## PD-18 Model provenance travels separately from platform audit {#pd-18}

**Status:** Accepted, 2026-12-15, as F02 and F03 built it (below). Proposed on 2026-11-24 with the gate F02/F03,
before shared-model acceptance. It extends the roles of [PD-06](#pd-06) and the graph limit of [PD-08](#pd-08) for
a model version.

**Context.** Current kernel/la-gram ModelIO writes four partitions: `model`, `semantic`, `views`, `provenance`.
PD-06 describes three and excludes provenance from exports; PD-08 permits only those three in changes. Following
those older contracts would lose model provenance or misclassify it, contrary to PD-17.
The executable `dataset.schema.json` still uses prototype roles (`asserted`, `views`, `metadata`, `derived`,
`validation`, `unclassified`), and `change-set.schema.json` is not implemented. F02/F03 must qualify the full
editing contract, not merely append one role to a finished implementation.

**Decision.**

- Version the manifest schema for a model `provenance` role, preserving its logical IRI on import/export.
  Keep platform review/publication audit records distinct and server-owned.
- Define how imported/tool-authored provenance is preserved and validated, which deltas clients may submit,
  and how actor claims are distinguished from authenticated platform attribution. The server's audit history
  cannot be rewritten by a client model change set.
- Require exact expected provenance changes in conformance tests, including workspace software identity and
  no-edit stability; do not exclude all provenance from comparisons.
- The editor's flatten/repartition loader does not preserve arbitrary original input graph contexts. Keep those
  in source artifacts or refuse unsupported editable input explicitly, without claiming lossless dataset editing.

**Consequences.** F02/F03 update schemas, API fixtures, validation and exports together before B. This proposal
replaces the relevant PD-06/PD-08 restrictions only when the detailed versioned contract is implemented/settled.

**As built.**

- The model version manifest, `contracts/schemas/model-version-manifest.schema.json`, has the roles `model`,
  `semantic`, `views` and `provenance`, each at most once, with each graph's logical IRI. `dataset.schema.json`
  keeps the upload prototype's roles and describes no model version.
- Model provenance travels in RDF, in the `provenance` graph. A change set changes it as it does the other model
  graphs, within the account's graph grants: an edit that touches a graph the account may not write fails in
  full, and a reader without the provenance graph gets a scoped manifest with `complete: false`.
- Review attribution and the publication audit come from authenticated platform activity and are kept in the
  server's append-only audit log, which no change set reaches.
- The model codec refuses input with a graph outside the four partitions, so no other graph is taken in as
  editable.
- The workspace stamps the provenance of its edits through the kernel, with its own software identity. The HTTP
  suite compares the exact reviewed TriG, provenance included.

## PD-19 la-gram's preview and editing packages are released with la-gram, under its version {#pd-19}

**Status:** Accepted, 2026-12-05. The kernel the workspace installs with them is superseded by [PD-22](#pd-22),
2026-12-17: it may be a later one, which an npm override gives them until la-gram releases them on it.

**Context.** The workspace draws saved diagrams with `@linked.archi/la-gram-canvas` and stages edits in
`@linked.archi/la-gram-session` (L02, W06); it is their only consumer. Both are la-gram's own builds: the canvas is
la-gram's renderer and the session its whole workbench, each built from la-gram's source, and la-gram's `packages/`
holds only their manifests and types. Until now they were packed by hand at `0.1.0`, outside every release, and the
workspace vendored the archives, rebuilt under the same version after each change, with a SHA-256 and no commit to
tell them apart.

**Decision.**

- **Released with la-gram.** la-gram's workflow builds and packs both on every run, and installs them beside the
  kernel they name. On each la-gram release tag it stages them on npm, by trusted publishing, with provenance, in
  the review that approves la-gram's GitHub Release; a maintainer then approves each version on npm with 2FA. The
  alpha publishes neither.
- **la-gram's version.** Each carries la-gram's version: `la-gram-session@0.6.0` is la-gram 0.6.0's workbench. Each
  names the kernel version that la-gram release pins, exactly, as its peer.
- **The workspace installs them from npm**, by exact version, with that kernel version, in place of their archives
  and the kernel's in `vendor/`.

**Consequences.**

- The workspace takes la-gram's packages from a la-gram release, never from a working tree, and npm's provenance
  names the commit each was built from.
- A new kernel version reaches the workspace's la-gram packages with la-gram's next release. A pre-release tag
  (`la-gram-v0.6.0-rc.1`) gives one sooner, under npm's `next`.
- [npm releases](npm-releases.md) lists both, owned by la-gram. Before the first, with la-gram 0.6.0, a maintainer
  creates each package on npm by hand, so that its trusted publisher can be set up.

**Alternatives.**

- *A repository of their own, as the kernel has (PD-14)*: it would hold la-gram's renderer and workbench, which
  la-gram would then install back as packages, so each canvas change would need a release and a pin in la-gram
  too, for one consumer.
- *Versions of their own, from tags of their own, as la-gram-git has*: the session is la-gram, and a second version
  line for one build would say less about which la-gram a host embeds.

## PD-20 Independent model branches and reviewed graph-aware merges {#pd-20}

**Status:** Accepted, 2026-12-15, as F02–F04 and W05 built it (below). Proposed on 2026-12-05. It supersedes the
binding, the delivery format and the ingress of [PD-12](#pd-12), and the change-set document and envelope of
[PD-08](#pd-08).

Editors already use independent Git branches to develop the same model. The hosted contract needs to
preserve that independence and the history needed to integrate several rounds of changes.

- Keep a stable model identity, independent branch heads, and immutable versions. Record target and
  source parents on merge versions so subsequent merges use the correct common ancestor.
- Bind each Git-connected hosted branch to its repository and ref. Associate Git commits with the
  corresponding hosted versions. Bring Git changes through the same review and publication policy as
  API edits, including graph permissions and authenticated attribution.
- Carry changes in two checksummed TriG parts, with each quad in its logical graph. This extends
  [PD-08](#pd-08) to identify graph membership in deltas and includes model provenance as proposed
  in [PD-18](#pd-18). The platform keeps its audit records separately.
- Pin the source version and expected target head for merge review. Publishing requires the reviewed
  candidate digest and an unchanged target head. A conflict or failed precondition leaves branch heads
  in place.

The Git-first integration of [PD-12](#pd-12) applies, with the binding built as below. Git and RDF4J are the two
stores built and qualified; Flexo and other backend candidates can be evaluated against the same
[branch interoperability contract and scenario](branch-interoperability.md).

**As built.**

- **The editing API**, `contracts/openapi-editing.json`. A branch has an opaque ID and a head version. A version
  is immutable and names its parents, and a version that came from Git names its commit. A change set names its
  base version and carries the removed and added quads as TriG parts, each with its SHA-256; its author is the
  signed-in account. A merge names the source branch, its exact version and the expected target head.
  Publication names the reviewed candidate's SHA-256 and the expected head, and advances the head atomically or
  not at all.
- **Git.** A model has one binding, to a working and a publication repository. A branch `<name>` has the working
  ref `work/<name>`, where editors commit, and the publication ref `published/<name>`, reserved to the
  platform's service identity. Delivery commits the version's exact TriG and `linked-archi-version.json`, with
  Git parents that follow the version's parents. A commit on the working ref is submitted for review against an
  expected head, then reviewed and published as an API edit is. With `start-working-refs`, delivery also starts
  the branch's working ref.
- **Evidence**, on Git and RDF4J: `make qualify-editing-backends`, `make qualify-hosted-git` and
  `make qualify-hosted-two-tool`, and `make qualify-forge-two-tool` against private repositories on GitLab.com
  on 2026-12-10.

## PD-21 Administration edits extensions in the Metamodel Studio's own page {#pd-21}

**Status:** Accepted, 2026-12-15. It supersedes [PD-16](#pd-16)'s "W08 builds its screens on the engine". One
engine, the kernel as its contract, a platform that stores rather than generates, and extensions only in
Administration stand. Which revisions the studio opens is superseded by [PD-25](#pd-25), 2026-12-23: the studio
leaves the descriptions it writes in its own words out of its comparison, and replaces them in the next revision.

**Context.** PD-16 made the Metamodel Studio's engine the one authoring engine, and had the workspace's
Administration (its Req 14, ticket W08) build screens of its own on it. Since then:

- **Administration → Metamodel sets** publishes the Turtle documents of a set an authoring tool generated, and
  documents for an address that holds a set become its
  [next revision](hosted-foundation.md#publish-a-revision-of-a-set). The platform reads them through the kernel and
  checks the revision rules before it stores anything. The editor is what is missing: the author generates the
  documents in the studio, downloads them and chooses them here.
- The studio's pages cover a whole set: types and relationships, notation, taxonomy, viewpoints, forms, checks and
  previews. Screens of the workspace's own would build all of it a second time, and two editors would drift, as
  [PD-05](#pd-05) and PD-16 found for model rules and generators.
- The workspace already frames la-gram's own page to edit diagrams, served from the
  [Workspace build](hosted-foundation.md#serve-a-pinned-workspace-build) on the platform's origin and connected by
  a message channel.

**Decision.**

- **The studio's page, framed.** **Administration → Metamodel sets** offers to start a new extension and, beside a
  set's latest revision, to edit its next one. Either opens the Metamodel Studio's own page in a frame, on the
  workspace's origin, connected by one message port, as la-gram's editing session is. Administration edits
  extensions only, as PD-16 has it; a whole language is made in the studio on its own.
- **The workspace gives documents; the studio gives back Turtle.** The workspace gives the studio the address of
  its sets, the documents of the metamodel the extension extends and, for a revision, the latest revision's
  documents. In this mode the studio keeps nothing in the browser and loads nothing over the network. What it
  gives back takes the section's existing steps unchanged: the documents as the kernel reads them, their
  addresses, the revision rules, then publication. Choosing files stays, for sets made elsewhere.
- **A revision is edited only when nothing would be lost.** The studio opens a revision only when importing it and
  generating it again states exactly what the stored documents do. Its import drops what its project cannot
  hold, and the revision rules protect terms, not every statement, so they would not catch the loss.
- **One package, pinned.** The workspace takes the page and its message contract from the npm package
  `@linked.archi/metamodel-studio`, by exact version. `0.3.0` was staged on npm by hand after the studio's own
  release; from `0.3.1` the studio's release workflow stages each version there
  ([npm releases](npm-releases.md#metamodel-studios-package)).

**Consequences.**

- W08 frames the studio instead of building screens on the engine. F05 stays as PD-16 left it: the platform
  stores, versions and serves sets, and checks each with its own kernel when it is published. The studio's page
  does not load the kernel.
- The studio has a host mode, its requirement SReq 14 and decision SD-23, with the contract in the package's
  `host.d.ts`. The studio says what the platform would refuse while the author edits; the platform still checks
  the documents when it takes them.
- The workspace adds the two actions, the frame and their texts. The platform serves the studio's page from the
  Workspace build with a content security policy of its own, as it serves la-gram's, checks that the build
  includes it, and qualifies a revision made in the studio and published.
- The studio's page is in English and looks like the studio, not the workspace. The form controls of the studio's
  A4, and the workspace's tag groups and subscription roles (its Req 14.3), are not in it yet.
- [npm releases](npm-releases.md) adds `@linked.archi/metamodel-studio` after the engine with its first release.
  The engine package, `@linked.archi/metamodel-engine`, stays for what runs without a page.

**Alternatives.**

- *Screens of the workspace's own on the engine, as PD-16 had it*: a second editor for every page the studio has,
  kept in step by hand.
- *A link out to the studio, with a download and an upload between*: nothing to build, but the author carries
  files between two tools, and a revision that the studio's import cut short would be published with no one told.

## PD-22 The workspace may take a newer kernel before la-gram's packages are released on it {#pd-22}

**Status:** Accepted, 2026-12-17. It supersedes [PD-19](#pd-19)'s "the workspace installs them with that kernel
version", and its consequence that a new kernel reaches the workspace with la-gram's next release. That la-gram
releases the canvas and the session under its version, each naming the kernel of its release as an exact peer,
stands.

**Context.** Under PD-19 a new kernel reaches the workspace only with la-gram's canvas and session released on it,
or a pre-release of them under npm's `next`. Since then:

- Kernel `0.1.12` was released on 2026-12-16, and la-gram's `main` is on it, but the canvas and the session on npm
  are `0.6.0`, on kernel `0.1.8`, with no pre-release on a later kernel.
- The model codec and the workspace take the same kernel: a version the codec pins to a later bundled set is one
  the workspace does not open. The kernel move waits with them, and so do staging and turning metamodel sets on
  there.
- npm refuses to install a kernel beside two packages that name another as their peer. An `overrides` entry gives
  them the workspace's kernel instead, and one kernel is installed. With it the workspace's checks, its two-tool
  run with la-gram's own web build on that kernel, and the platform's qualification runs pass.

**Decision.**

- **The workspace may take a later kernel than la-gram's packages name.** It takes the kernel by exact version,
  and an `overrides` entry in its `package.json` gives the canvas and the session that kernel
  (`"$@linked.archi/kernel"`) in place of the one they name. The entry names these two packages and the kernel
  only.
- **Until la-gram's release.** When la-gram releases the canvas and the session on the workspace's kernel, the
  workspace takes them by exact version and the entry goes. It never gives them a kernel earlier than theirs.
- **Checked against la-gram on that kernel.** The workspace's two-tool run, and the platform's runs with
  `la-gram-git`, use la-gram's own builds on the workspace's kernel: its release, or until then a build of its
  `main` from the repository. The workspace installs la-gram's packages from la-gram's releases only, as PD-19
  has it.
- **No npm release of the workspace meanwhile.** A project that installs the workspace's archive gets none of its
  overrides, so the canvas and the session would ask there for the kernel they name. The workspace's release
  script refuses to pack while `package.json` has `overrides`. The platform reads the Workspace archive it serves
  as a file and installs nothing from it, so a build with the entry serves there as any other.

**Consequences.**

- The workspace's package test passes when the canvas and the session name its kernel and nothing overrides it,
  or when they name an earlier one and the entry gives them the workspace's; one kernel is installed either way.
- la-gram's release is no longer on the path of a kernel move in the workspace and the platform. It stays on the
  path of the workspace's next npm release and of the two-tool runs with released builds.
- A kernel change that the canvas or the session cannot run on shows in the workspace's tests and its two-tool
  run, not in an npm install.
- [npm releases](npm-releases.md) names the kernel the workspace takes and the entry while it stands.

**Alternatives.**

- *Wait for la-gram's release, or a pre-release under `next`, as PD-19 had it*: the kernel move, staging and
  metamodel sets wait for la-gram's own schedule.
- *Pack the canvas and the session from la-gram's `main` for the workspace*: a build of la-gram that no la-gram
  release names, which PD-19 excludes.
- *npm's `legacy-peer-deps`*: it turns off peer resolution for every package, not for these two only.

## PD-23 Service principals belong to a workspace, get keys from its administrators, and only propose {#pd-23}

**Status:** Accepted, 2026-12-18.

**Context.** TEN-03 gives machine principals explicit grants, and TEN-04 has machine credentials issued, rotated and
revoked, with their last use and audit: a revoked credential is refused on the next authorized operation, and an
issued one is not returned by ordinary reads. Until then:

- Every tenant route took its account from the browser's OIDC session, and every write needed the session's CSRF
  token. A program could act only with a person's session.
- A member is an account of the identity provider with a role and grants in a workspace, and the checks of
  membership and grants need only its issuer and subject.
- The identity provider could issue client credentials to programs instead. Issuing and rotating them would then
  be done in each provider's console, by whoever administers it; their last use would be recorded in two places;
  and a program could be told from a person only by claims that differ from one provider to another.

**Decision.**

- **A service principal is a program's identity in one workspace.** A workspace administrator creates it, with a
  name, a role and grants. The workspace owns it: it stays when the member who created it leaves. Its issuer is
  `urn:linked-archi:service-principal`, which no OIDC issuer can be, and its subject is its id, a UUID. Its
  membership and grants are rows of the same tables as a member's, so every check of a member applies to it.
- **It reads, queries and proposes.**
  - Its role is viewer, analyst or editor.
  - It reads only the models it has a grant on, also a model that requires no grants, so a model bound to the
    workspace later is not open to it.
  - Its changes are proposals that a person reviews and publishes, also where the workspace's review is optional
    (MOD-06).
  - It never administers. Members, invitations, service principals, keys and the workspace's settings are refused
    to every key, so a key never makes another key or keeps itself in force.
  - Its editing actor id is `svc-` and a digest, where a person's is `oidc-` and a digest: reviews, versions and
    Git show that a program wrote the change.
- **Keys from the workspace's administrators.**
  - A key is `lask_` and 43 base64url characters, 32 random bytes. The prefix tells it from a JWT, and a secret
    scanner can be given a pattern for it.
  - It is shown once, in the answer that issues it, which no cache keeps. The platform keeps its SHA-256, and its
    last four characters as a hint.
  - Every key expires, after 30, 90 or 365 days, 90 by default.
  - A service principal has at most two keys in force: a program moves to a new key, then the old one is revoked.
  - A key's last use is recorded to the minute.
- **In the `Authorization` header, on the API's tenant routes.**
  - A request under `/api/` with an `Authorization: Bearer` header is authenticated by its key alone, with no
    session, no sign-in and no CSRF token. A browser cannot send that header to another origin without a CORS
    preflight, which the platform does not answer.
  - A key is read from that header only, never from an address or a form.
  - An unknown, revoked or expired key gets HTTP 401 `invalid_token`, also beside a valid session.
  - A key gets HTTP 403 on any other route under `/api/`. Outside `/api/` the header is not read.
  - Under another tenant's or workspace's paths a key gets the answer an unknown identifier gets (TEN-07).
- **Audited.** Creating, changing and removing a service principal, and issuing and revoking a key, are audit
  events of their own. A key's requests are audited as a member's are, with the service principal as the actor
  and the key's id in the event's details.

**Consequences.**

- The hosted service has six routes for a workspace's service principals and their keys, with a list revision
  and `If-Match` as the member routes have, and the model's `editing-access` reports `manageServicePrincipals`.
  The member list leaves service principals out. [Hosted foundation](hosted-foundation.md#give-a-program-a-key)
  describes them.
- The Editing API's description has a `serviceKey` security scheme on each operation that accepts a key.
- Migration V11 adds two tables, and a trigger that keeps a service principal's membership to its own workspace
  and to the three roles. It changes no existing table or row.
- A revocation applies from the next request: a request authenticated before it still completes, as a member's
  does after a role change. A change to service principals waits for a model write in progress.
- One person can pass four-eyes review with a key: an administrator can issue a key, propose a change with it,
  and publish that change as a curator. The audit shows the three steps. Refusing publication to the member who
  issued the key that wrote the change remains possible if that is not enough.
- Workspace's Administration gets a section for service principals, with the key shown once to copy.
- How long revoked and expired keys and removed service principals are kept is open, as is the retention of spent
  invitations. No secret is in them.
- Not in this decision: service principals of a whole tenant, which need tenant administrators (TEN-06); access
  tokens from the identity provider, for MCP's remote clients (MCP-06) and for a host that embeds the workspace
  with its own sign-in ([PD-13](#pd-13)); quotas, and scopes narrower than a role and its grants. The identity
  provider's tokens can be checked later on the same filter chain, ending in the same kind of principal.

**Alternatives.**

- *Personal keys, each acting as its member*: a key would carry every right its person has, publishing included,
  and would end when the person leaves; TEN-03 asks for machine principals with grants of their own.
- *Client credentials from the identity provider, with the program added as a member*: the platform keeps no
  secret, but issuing and rotating are done in each provider's console, the last use is recorded in two places,
  and the rules above would depend on claims that differ by provider. Kept for MCP's remote clients and embedding
  hosts.
- *Service principals of a whole tenant*: they need tenant administrators, which the platform does not have yet. A
  service principal's primary key does not name its workspace, so they can come later without changing it.

## PD-24 History is recorded when a change is validated, and read along a branch's first parents {#pd-24}

**Status:** Accepted, 2026-12-22.

**Context.** MOD-03 asks for semantic diffs. The Workspace's History shows what each published version changed in
a model, and in one element. Until now:

- A version kept its parents, its RDF, the account that published it and the time it was stored. The review it
  was published from kept its author, origin, message and the time it was proposed. Nothing kept which concepts a
  version changed.
- Working that out from the RDF of two versions takes a run of the model codec, about 0.8 seconds even for a small
  model. A page of 20 versions would take 15 seconds, and one element's History would read every version of the
  branch.
- The codec already reads the candidate and the version it changes when it validates a change, and the kernel's
  diff by element groups the changed lines by concept.

**Decision.**

- **The codec records the changes while it validates.** When a change set, a source refresh or a merge is
  validated against the version it changes, the codec also lists, with the kernel's diff by element, the concepts
  that the candidate adds, changes and removes. A merge is compared with its target, so its list is what it brought
  into the branch. The review keeps the list, and the version published from the review keeps a copy. A blocked
  candidate keeps none. Records of provenance, such as the activity that made an edit, are not concepts, and the
  kernel's diff leaves them out, as it does for Review.
- **A change names the concept and what changed**:
  - the concept's IRI, its kind (`model`, `element`, `relationship`, `view`, `folder` or `other`) and its status
    (`added`, `changed` or `removed`);
  - the roles of the graphs that hold its changed lines;
  - for a changed concept, the properties whose values changed;
  - for a relationship, its types and the elements at its ends.

  Old and new values are not kept, because the two versions have them.
- **A list holds at most 4 MiB of JSON**, enough for more than 10,000 concepts. A larger change, such as a source
  refresh that replaces most of a model, records no list.
- **History reads a branch along its first parents.**
  `GET /api/v1/tenants/{tenantId}/models/{modelId}/branches/{branchId}/versions` lists the branch's versions
  newest first, from the head to the model's first version. A merge is one entry, and a branch continues into the
  history of the branch it was made from. Each entry gives:
  - the version's id and parents, when it was published, and the account that published it, which is always a
    person, because programs only propose (PD-23);
  - from its review: the origin, the author, a program's name, the message and when it was proposed, and the
    review's id for an account that may open the review;
  - the number of concepts added, changed and removed, or `recorded: false`.
- **One element's History.** With `element`, only the versions that changed that element are listed, each with its
  changes: the element's own, and those of a relationship with an end at it. The list ends with the version that
  added the element, or with the model's first version.
- **Pages.** `limit` (20 by default, at most 100) and `before`, the `next` of the page before, page the list. One
  request reads at most 500 versions and answers `next` where it stopped, so a long search takes several short
  requests.
- **Each account sees the graphs it reads** ([PD-11](#pd-11)). Every account that reads the model reads its
  History. A change with a line in a graph that the account does not read is left out, and so is a version left
  with no change to show. A published version's author, origin, message and times are shown to every account that
  reads the model. Opening the review keeps Review's rule.
- **Versions published before this decision** have no list, and are shown with `recorded: false`. An answer that
  passed one says so in `unrecorded`. Their lists are not worked out afterwards.

**Consequences.**

- Validating a change takes a little longer, because the codec compares the candidate with the version it changes.
  On a synthetic model of 6,000 concepts, 940 KB of TriG, a change to 10 concepts took 1.92 seconds to validate
  instead of 1.83, and a change to 2,000 concepts 1.97 seconds instead of 1.85. On the starter's model the
  difference was too small to measure, at about 0.75 seconds.
- The Git store keeps the list in the version's record, `version.json`. It reads a branch's records with
  `git log --first-parent` and `git cat-file --batch`, without the versions' RDF. The RDF4J store keeps the list in
  the version's record in the model's context, and records when every version was stored, the first one included.
- The model's `editing-access` answer reports `history: true`, and the Workspace shows History. The Editing API's
  description has the route `listVersions` and the schemas `VersionHistory`, `VersionHistoryEntry` and
  `ConceptChange`.
- Left for later: a view that places an element, in that element's History, and a change's old and new values.

**Alternatives.**

- *Compare the versions when History is read*: nothing to keep, but a run of the codec for each version, 15 seconds
  for a page of 20, and every version of the branch for one element. A cache of the results would be a record
  kept somewhere else.
- *Keep the changed lines*: History could show old and new values, but a version's record would grow with its
  change, and the values can be read from the two versions when they are needed.
- *Work out the changes in Kotlin*: model logic belongs to the kernel ([PD-07](#pd-07), [PD-14](#pd-14)).
- *Work out the lists of earlier versions on upgrade*: a run of the codec for every version published before, for
  a gap that new versions close.

## PD-25 The studio may replace the descriptions it writes in its own words when it edits a revision {#pd-25}

**Status:** Accepted, 2026-12-23. It supersedes [PD-21](#pd-21)'s "a revision is edited only when nothing would be
lost" for the descriptions that the studio writes in its own words. For every other statement, that rule stands.

**Context.** Under PD-21, the studio opens a revision only when importing it and generating it again states exactly
what the stored documents do. Since then:

- The studio writes some descriptions in its own words: the `dct:description` of the viewpoint catalog, of the
  metamodel, and of the head of every document except the ontology. It makes them from the set's title and the
  documents in the set, and its project has no field for them. Only the metamodel's description also holds an
  author's text: it ends with the project's own description, which is also the ontology's description.
- Metamodel Studio 0.3.2 reworded the shapes document's description. In a page that framed it, 0.3.2 therefore
  refused every revision with a shapes document that an earlier release wrote, because generating the revision
  again would replace a statement that no author wrote.
- Each later release that words one of these descriptions differently would refuse, in the same way, every revision
  written before it that has that description.

**Decision.**

- **The studio leaves its own descriptions out of the comparison.** The studio opens a revision when importing it
  and generating it again states what the stored documents do, apart from these descriptions. It leaves them out
  whatever they say. Every other statement is compared as before, among them each document's title, the ontology's
  description and a description that an author gave a type. Metamodel Studio does this from release 0.3.3, under
  its decision SD-26.
- **The next revision takes the studio's current wording** of these descriptions, also where one of them was edited
  or added by hand. When these descriptions are the only difference, the studio says that it words its own
  descriptions differently from the stored revision. It then hands the documents over only with a version other
  than that revision's.
- **A revision that would lose or gain any other statement is still refused.** Administration then says how many
  other statements the studio would drop and add, and that the set's next revision is to be published from files.

**Consequences.**

- The Workspace pins Metamodel Studio 0.3.3 or a later release. A revision written by Metamodel Studio 0.3.1 or an
  earlier release, or by `@linked.archi/metamodel-engine` 0.1.0, still opens there. Opened unchanged, one with a
  shapes document needs a new version, because the studio words that document's description differently.
- A hand edit to one of these descriptions is replaced in the next revision made in the studio. The studio does not
  say so: while nothing else has changed, it says only that it words its own descriptions differently. The
  revision rules protect terms, not every statement, so they do not stop the replacement either. The help for
  **Edit next revision** names these descriptions and says that the studio replaces them. To keep such an edit, the
  set's next revision is published from files.
- The platform stores and checks a revision as PD-21 has it: the documents that the studio hands over go through
  the kernel and the revision rules before anything is stored.
- Other text that the studio writes in its own words is still compared, such as the message of each relationship
  shape. A release that words one of those differently would again refuse the revisions that hold the earlier
  wording.
- With `STUDIO_ENGINE`, the Workspace delivery qualification edits a revision that the engine package wrote, and
  expects the studio to find that nothing has changed. For that, the engine has to write the documents as the studio
  in the Workspace does, these descriptions included. From 0.3.4 on, the engine package is released with the studio
  under the same version, so the qualification takes the engine that has the version of the pinned Workspace's
  studio.

**Alternatives.**

- *Compare every statement, as PD-21 had it*: after each release that rewords one of these descriptions, every set
  written before it with that description would be refused until its next revision was published from files, as
  sets with a shapes document were on 0.3.2.
- *Leave out only the wordings that releases wrote*: a list of every release's wording, kept by hand, and a
  description edited by hand would still stop the studio.
- *Keep the stored descriptions in the next revision*: the studio's project would have to hold descriptions that it
  has no field for, and that the studio makes from the set itself.

## PD-26 A release is an image and a starter, under a version that says when an integrator has to act {#pd-26}

**Status:** Accepted, 2026-12-26.

**Context.** The [starter](../examples/starter/README.md) and the [integrator's guide](integrators-guide.md) invite
people to build on the platform: screens in the Workspace, a page of their own, programs with a key. Until now:

- The platform had no version that they could name. They built its image from a checkout, which takes about a quarter
  of an hour the first time.
- The guide listed what they build on. Nothing said what may change in it, or how they would learn of a change.
- The service keeps data. Its migrations go forward only, and a version of a model that was published on a newer
  kernel is not read by an older one. So a newer platform has to be a choice, made after a backup.
- The Workspace makes no npm release while it gives la-gram's packages a later kernel than they name
  ([PD-22](#pd-22)). The image therefore serves a Workspace build of a commit.

**Decision.**

- **A release is the hosted service**: its image, and the starter that runs it. The upload prototype stays in the
  repository and is not released. The npm packages keep their own versions ([PD-15](#pd-15)).
- **The image is public**, as `ghcr.io/linked-archi/platform`, for amd64 and arm64. Its tags are the version, and the
  version's first two numbers, which move to each fix. There is no tag `latest`.
- **The starter is an archive on the release's page on GitHub.** It names the image by its digest, so it runs without a
  checkout and always on the image of its release.
- **The version number speaks about a list**, [What you build on](releases.md#what-you-build-on). Until 1.0.0, the
  second number moves when an integrator has to act, and otherwise the third. Version 1.0.0 will declare `/api/v1/`
  stable.
- **What is published is what was tested.** A tag on `main` starts the release workflow. It builds the image for both
  architectures into one archive, once, and runs the release's starter on it on a computer of each architecture. Then
  it waits for the approval of a reviewer, and publishes that archive. A published version is never replaced.
- **A release may hold a Workspace build of a commit.** Its text names the commit, and the la-gram and Metamodel Studio
  versions that the release was tested with.
- **Fixes go into the latest release only**, among them the updates that Ubuntu publishes for the image.

**Consequences.**

- [Releases and compatibility](releases.md) is the page for those who take a release, and `RELEASING.md` for those who
  make one.
- A change that matters to those who run the platform, work in it or build on it adds its line to `CHANGELOG.md`. The
  text of a release comes from there, and the workflow refuses a version without a dated entry.
- GitHub makes an environment that a workflow names and that does not exist, without any rule. Then nobody would be
  asked before a publication. So the workflow stops when the environment `release` has no reviewer.
- The archive holds the digest that the image has in every registry. So the starter can name the digest, and be tested
  with it, before the image is published.
- The tables of the database are not on the list, but a new installation writes its first workspace into them. The
  starter of each release has the SQL that fits its tables.
- Each release after the first should also show that an installation of the release before can be upgraded to it. The
  workflow does not do that yet.

**Alternatives.**

- *A tag `latest`*: an installation could move to a new version, and its database with it, because a container was made
  again, with no backup before.
- *Build the image again when it is published*: the published image would not be the tested one, and the starter could
  not name its digest beforehand.
- *Publish the JARs too*: the service does not run from its JAR alone. It needs the model codec and a Workspace build,
  which the image has.
- *Wait until the Workspace is released on npm*: the first release would wait for la-gram's own schedule, which PD-22
  avoids for a new kernel.
- *Fix earlier releases as well*: every fix would need a branch and the qualification runs again for each of them.

## PD-27 Models are listed by the names they give themselves, which each version records {#pd-27}

**Status:** Accepted, 2026-12-28.

**Context.** Someone who worked in the Workspace could open another model only by changing the address of the page. They
had to know the model's identifier for that:

- The list of a workspace's models gave the identifier and the IRI of each model, and no name. The IRI does not tell
  models apart either, because the same file can be imported under two identifiers.
- A model's name is a statement in its model graph. Which of its texts is the name, for a reader of one language, is
  a rule of the kernel. To read the name from the stored RDF takes a run of the model codec, which is most of a second
  for each model.
- `/workspace/` opened the model that the settings name. An account that could not read that model got 404, even when
  it could read others.

**Decision.**

- **The codec gives the names while it validates a model**: at an import, and for each change that is proposed. For
  each language that the model's texts have, it asks the kernel which text is the name. So a list shows the same name
  as a tool that has the model open. A name of more than 200 characters is cut, and the names of one model take 8 KiB
  at most.
- **A version records the names**, as it records its changes ([PD-24](#pd-24)). The review keeps them, and the version
  that is published from the review keeps a copy. An import writes them into the model's first version. A blocked
  candidate keeps none.
- **The list of a workspace's models has the names in the head version of `main`**, for an account that reads the model
  graph. The stores read the version's record for it, and not its RDF.
- **The list does not depend on the names.** A model whose store cannot be read is listed without names. The list
  reads names for three seconds at most, and lists the models that are left without them.
- **`/workspace/` opens a model that the account can read**: the one in the settings, or else the first one by the
  identifiers of the workspace and the model. An address that names a model opens that model or answers 404, as before.
- **The Workspace opens the list from the model's name in its top bar.** Each entry is a link to the model's address,
  which the function `modelAddress` of the page gives. So another model opens as a new page, and the platform checks
  the access again.

**Consequences.**

- A version that was stored before this decision has no names, and neither has a version whose review was made before
  it. Until the next change to the model is published, the Workspace lists the model by its identifier, unless it is
  the open one.
- An earlier release reads the versions that have names, because it leaves out what it does not know in a record.
- Two models can have the same name, so the Workspace shows each model's identifier too.
- For each model, the Git store starts Git twice. On Linux that took 7 ms for a model, so a hundred models take less
  than a second.

**Alternatives.**

- *A name in the platform's database*: it would be a second name, which can differ from the model's own.
- *Read the names from the RDF when someone asks for the list*: a list of 20 models would take 15 seconds.
- *Record the preferred labels alone*: the kernel also takes a label or a title as the name. A model that has only one
  of those would have no name in the list, and would have one once it is open.
- *Change the model within the open page*: the source, the draft, the branch and the reviews on the screen belong to one
  model. Each would need a way to start again, and the address would have to change all the same.

## PD-28 The database keeps settings, access and what people say about a model; the model keeps the architecture {#pd-28}

**Status:** Accepted, 2026-12-29.

**Context.** An installation keeps data in PostgreSQL and in its model store. What belongs where was decided for each
feature on its own, and it was written down nowhere. Personal settings, comments, to-dos and notifications are planned,
and each of them could be made as a table or as statements in the model. The place decides who can write it, whether it
needs a review, and who else sees it: what is in the model is in every version, in every export, and in the Git
repository that other tools open.

**Decision.**

| Where | What it keeps |
| --- | --- |
| PostgreSQL | Accounts, members, roles, access to models, invitations, and service principals with the hashes of their keys. The settings of a workspace, the audit log, the published metamodel sets, the register of models and the shared report definitions. When they are built: personal settings, dashboards, saved searches, comments, to-dos and notifications |
| The model, as RDF | What describes the architecture: elements, relationships, views with their geometry, documentation, tags, statuses, lifecycle, subscriptions and provenance |
| The model store, beside the RDF | What belongs to a version: branches, versions, change sets, reviews with their messages, and the changes and names that a version records |
| The operator's settings | The identity provider, the database, the stores, the Git bindings, the limits, and every secret |
| The service's memory | The sign-in sessions, which end when the service restarts |
| The browser | A draft until it is submitted, and what somebody does with a local file |

- **The question for something new** is whether the architecture is described less completely without it, and whether
  another tool should see it. If so, it is part of the model and changes through a change set ([PD-08](#pd-08)).
  Otherwise it goes into the database.
- **Subscriptions stay in the model.** They say who is responsible for an element, in the terms of its metamodel.
- **Annotations on a diagram stay in the model.** They are drawn, and are part of the diagram. A comment on a fact sheet
  is a conversation about the element, and goes into the database.
- **A record in the database names its model by the identifier and an element by the IRI.** It holds no copy of the
  element. The platform checks the access to the model each time such a record is read ([PD-11](#pd-11)).

**Consequences.**

- A viewer, who cannot change a model, will be able to comment on it. A comment makes no version and needs no review.
- Other tools that open the model, and its Git repository, do not have the comments, to-dos and searches.
- A comment can name an element that the open version does not have. The Workspace has to show that.
- A backup needs the database and the model store together, as the guide says.
- A person's data can be deleted from the database. A version of a model is never changed.

**Alternatives.**

- *Comments and to-dos as RDF in the model*: each would need a draft and a review or an exception from both, viewers
  could not write any, and every export would carry them.
- *Settings and access in the model*: the platform would have to read a model to decide who may read it.
- *Everything in the database, the reviews too*: a review has to agree with the versions that it compares and makes. In
  one store that needs no transaction over two systems, as PD-29 shows for a new model.

## PD-29 An administrator adds a model with one checked request that can be repeated {#pd-29}

**Status:** Accepted, 2026-12-29.

**Context.** Only an operator could bring in a model: with a program on the server, then with SQL that binds the model
to a workspace, turns editing on and writes a grant for each member. The program refused a model that breaks a rule, and
did not say which rule. The model codec had no limit for its memory, and up to five runs could work at the same time, so
a few large models could take the memory of the whole computer.

**Decision.**

- **An administrator of a workspace adds a model with one request**, which holds the model as TriG and says who can open
  it. A service principal cannot ([PD-23](#pd-23)).
- **The model is checked as a change is.** A model that breaks a rule of its metamodel is refused with the findings, and
  warnings do not stop it. The platform trusts nothing that the client says about the model.
- **The request gives the access.** Either every member and every pending invitation gets what the role allows, or only
  the administrator who adds the model gets access. The model requires grants from the start, and can be edited.
- **The database decides who gets an identifier.** One transaction writes the model's row and its grants. It stores the
  model last, just before it ends, so nobody can open a model that is not stored.
- **The same request can be sent again.** The database and the model store cannot change together. If the platform stops
  between the two, the store has a model that no row names. The same request completes it. If the model is complete
  already, the request changes nothing and answers 200. A different model never replaces one.
- **The codec has a memory limit for each run, and at most two runs work at the same time.** All uses of the codec share
  these two places. A model that is too large for the time or the memory of a run is refused in words that say so, when
  it is added and when it is changed.

**Consequences.**

- A member who joins later has no access to a model until an administrator gives it.
- An interrupted addition that nobody repeats leaves a model in the store that nobody can open, and its identifier stays
  taken. An operator can remove it.
- A large model occupies one of the two places for up to 45 seconds. A change or an export that finds both places taken
  waits for 10 seconds, and is then refused with 503.
- The operator's import stays, for Turtle files and for an installation that is prepared before anyone signs in.

**Alternatives.**

- *The file as it is, in any RDF format*: a converted or older file needs repairs before it can be stored. The Workspace
  makes them when it opens the file, and the codec would have to make the same ones.
- *Store a model that breaks rules*: every publication is refused while a rule is broken, so the first change would have
  to correct all of them at once.
- *Access by role, without grants*: it would include members who join later, but it changes the query that decides every
  access to a model.
- *Store the model first, and the row after it*: an addition that the database then refuses, for example because another
  workspace has the identifier, would leave its model in the store.

## PD-30 An administrator turns editing on for a model and removes one, and a removed model keeps its data {#pd-30}

**Status:** Accepted, 2026-12-30.

**Context.** An administrator could add a model ([PD-29](#pd-29)), and still needed an operator with SQL for two things.
A model that an operator had imported could not be edited until the operator turned editing on and wrote a grant for each
member. And nobody could remove a model that was added by mistake. The database keeps the access to a model and its
shared report definitions with the model's row and deletes them together with it, while the versions are in the model
store.

**Decision.**

- **An administrator of a workspace turns editing on with one request.** A model that can be edited is open only to those
  who have a grant for it. So if the model was open to every member until then, each member and each pending invitation
  gets a grant, as the role allows. Whoever has a grant already keeps it. If the model required grants before, no grant
  changes.
- **An administrator removes a model with one request, and its data stays.** The row of the model records when it was
  removed and by whom. Every request treats a removed model as one that does not exist. Its versions, its grants and its
  report definitions stay, so an operator can bring the model back as it was.
- **The identifier of a removed model stays taken.** Otherwise a new model would meet the versions of the old one in the
  store.
- **Two models cannot be removed.** One is a model that the installation's settings connect to a Git repository, because
  people may still push to that repository. The other is the only model of the workspace that the administrator can open,
  because the Workspace opens Administration from a model.
- **A service principal can do neither** ([PD-23](#pd-23)). The audit log records both.
- **A model is renamed by a change to the model.** Its name is a statement in it ([PD-27](#pd-27)), so there is no request
  for that.

**Consequences.**

- Migration V12 adds three columns to the table of the models. An earlier release does not know them: it shows a removed
  model again to those who have access to it.
- A change to a member's access leaves that member's grants for removed models as they are. When a member leaves the
  workspace, those grants are deleted with the others.
- Someone who joins while a model is removed has no access to it when it comes back, until an administrator gives it.
- A removed model still takes up space in its store.
- An operator still turns editing off, connects a model to Git and names the branch for an imported source.

**Alternatives.**

- *Delete the model*: a mistake could only be undone from a backup, which also brings back everything else as it was then.
- *Let an administrator bring a model back*: it needs a list of the removed models on the screen. It can be added later,
  because nothing is lost meanwhile.
- *Turn editing on for every model at the start of a new release*: it would change who can open and change a model without
  anybody asking for it.

## PD-31 Members see each other's names and never the addresses, and each account keeps its own settings {#pd-31}

**Status:** Accepted, 2026-12-30.

**Context.** The platform told the members of a workspace who proposed a change by an identifier that nobody can read.
It knew no names, only the addresses that administrators see. It also kept nothing that a person sets for themselves:
the model that opens first was the same for everybody, and dates followed the browser. [PD-28](#pd-28) says that such
settings belong in the database.

**Decision.**

- **Sign-in asks the identity provider for the name**, with the scope `profile`. The platform keeps it for members only,
  as it keeps the address. An account can choose another name, which goes first.
- **Other members see the name and never the address.** Some providers give the address as the name. So a name with `@`
  is not taken from the provider, and nobody can choose one.
- **The name stays when a member is removed.** The reviews and versions that the account wrote still show who wrote
  them. The address, the time of the last sign-in and the settings are deleted. An operator can delete the name too.
- **Each account reads and changes its own settings only**, and nobody reads them for it, an administrator neither. The
  first ones are the model that opens first and the format of dates and numbers.
- **The platform knows each setting** and refuses another one, so a misspelt or outdated setting is noticed.
- **Settings belong to a tenant and not to a workspace**, because the model that opens first can be in any workspace.
- **A service principal has no settings.** Its administrators give it its name ([PD-23](#pd-23)).

**Consequences.**

- Migration V13 adds the names to the table of the accounts, and a table for the settings. An earlier release leaves
  both alone.
- An identity provider that limits the scopes of a client has to allow `profile`. Without a name, an account is known
  by its identifier, as before.
- The answers give a name as it is now. When somebody changes their name, their earlier reviews show the new one.
- Two members can have the same name. An administrator tells them apart by the address.
- The audit log says nothing about names and settings, because they change nobody's access.

**Alternatives.**

- *Show the address to every member*: it is personal data that most members do not need, and in an installation with
  external people they would see each other's.
- *Write the name into the review*: it would stay as it was, also where somebody wants it changed or deleted, and a
  model store keeps what it has.
- *Delete the name with the member*: earlier reviews would lose their author, although most teams want to know who
  proposed a change.
- *Keep the settings in the browser*: they would not follow a person to another computer.

## PD-32 An account keeps searches for a model and shares them, and a search is changed in place {#pd-32}

**Status:** Accepted, 2027-01-02.

**Context.** Somebody who filters the elements of a model wants the same filter the next day, and wants to send it to a
colleague. The Workspace kept such a search in the memory of the page, so a reload lost it, and nobody could share one.
[PD-28](#pd-28) says that searches belong in the database. Shared report definitions are there already. A report
definition is never changed: to change one, a member removes it and adds the settings again. Only an editor, a curator
or an administrator could share one, although questions to a model are what the analyst's role adds to the viewer's
([PD-11](#pd-11)).

**Decision.**

- **An account keeps searches of its own for a model**, whatever its role, if it reads the whole model. Nobody else
  reads them, an administrator neither. The platform answers a request for another account's own search as it answers
  one for a search that does not exist.
- **An analyst, an editor, a curator and an administrator share a search** with everybody who reads the model. Whoever
  shared a search changes it, stops sharing it or removes it, as long as the role still allows sharing. A curator and an
  administrator do this with any shared search.
- **An analyst shares report definitions too.** One rule says who shares, for both.
- **A search is changed in place.** Its identifier is part of an address that people keep and send each other, so it
  stays when the search changes. Each search has a revision of its own, and a change names the revision that it was made
  against. A change against an earlier revision is refused, and the answer has the search as it is now.
- **The platform keeps the definition of a search without reading into it**, as it does for a report definition. It
  checks the size, the depth and that the text is well-formed. The Workspace decides which conditions a search has.
- **A favourite, and the search that opens first for a model, are marks of one account.** Nobody else sees them, and
  they do not change the revision of the search. A mark is a row that refers to the search. So the database deletes it
  when the search is removed, and the platform deletes it when the search is no longer shared with the account.
- **A service principal reads the shared searches and does nothing else** ([PD-23](#pd-23)). Only its author sees a
  search that is not shared, and a service principal has no person who would see it.
- **The audit log records what changes for the other members**: a search that is shared, changed, no longer shared or
  removed. It records nothing of an account's own searches and marks.
- **When a member is removed from a workspace**, the platform deletes the member's own searches for the models of that
  workspace, and the member's marks. The searches that the member shared stay, with the name ([PD-31](#pd-31)).

**Consequences.**

- Migration V14 adds three tables: the searches, the favourites, and the search that opens first. An earlier release
  leaves them alone.
- A name is used once among the shared searches of a model, and once among an account's own. An account keeps at most
  200 searches of its own for a model, and a model at most 200 shared ones. A definition has at most 16 KiB.
- When the sharing of a search stops, the other accounts lose the search. An address with its identifier answers them as
  for a search that does not exist, and their marks on it are deleted.
- Adding a search waits while the platform stores a change to the model, which can take some seconds, because the new
  row refers to the row of the model. Changing, removing and marking a search do not wait for it.
- A removed model keeps its searches ([PD-30](#pd-30)).
- The platform does not know whether a search still fits its model. A search that names a type that the model no longer
  has is for the Workspace to report.
- A service principal with the analyst role shares report definitions, as one with the editor role did already.

**Alternatives.**

- *One table for searches and report definitions*: a report definition carries the digest of a metamodel set and is
  never changed in place. A search has no digest, and it is changed in place.
- *The conditions in the address, without an identifier*: such an address is long. After a change to the search, the
  addresses that people kept would still open the earlier conditions.
- *One revision for all searches of a model*, as the report definitions have: two people who change two different
  searches would be refused in turn.
- *The search that opens first as a personal setting* ([PD-31](#pd-31)): the setting would still name a search after it
  was removed or was no longer shared.
- *Searches in the browser's storage*: they would not follow a person to another computer, and nobody could share one.

## PD-33 An account keeps report definitions of its own, and sharing one moves it {#pd-33}

**Status:** Accepted, 2027-01-02.

**Context.** Somebody who sets up a report wants it again the next day, on whatever computer. The platform kept only the
report definitions that a member shared with everybody who reads the model, and sharing takes an analyst, an editor, a
curator or an administrator ([PD-32](#pd-32)). The Workspace kept a person's own reports in the storage of the browser.
So they did not follow the person to another computer, and a viewer had no other place for them. [PD-28](#pd-28) says
that such records belong in the database, and an account's own searches are there already ([PD-32](#pd-32)).

**Decision.**

- **An account keeps report definitions of its own for a model**, whatever its role, if it reads the whole model. Nobody
  else reads them, an administrator neither. The platform answers a request for another account's own definition as it
  answers one for a definition that does not exist.
- **Sharing moves a definition.** An analyst, an editor, a curator and an administrator share a definition of their own
  with everybody who reads the model. From then on it is one of the shared definitions and no longer one of the
  account's own. It keeps its identifier, its author and the time it was added. No copy stays behind that could differ
  from the shared one.
- **Stopping the sharing gives the definition back to its author.** The author stops it, as long as the role still
  allows sharing, and so does a curator or an administrator. The definition goes back only to an author who is still a
  member of the workspace, and who has room and a free name for it. Otherwise the request is refused, and the definition
  can be removed instead.
- **A definition is still never changed.** To change one, an account removes it and adds the settings again.
- **The list has one revision for each account**, over the shared definitions and the account's own. A change names the
  revision that it was made against. The revision of the other accounts stays the same when an account adds or removes a
  definition of its own.
- **A service principal shares with the role of its key and keeps no definitions of its own** ([PD-23](#pd-23)). Only
  its author sees a definition that is not shared, and a service principal has no person who would see it.
- **The audit log records what changes for the other members**: a definition that is added as a shared one, shared, no
  longer shared or removed. It records nothing of an account's own definitions.
- **When a member is removed from a workspace**, the platform deletes the member's own definitions for the models of
  that workspace. The definitions that the member shared stay, with the name ([PD-31](#pd-31)).

**Consequences.**

- Migration V15 adds one table, for the definitions that accounts keep as their own. The table of the shared definitions
  stays as it is. So an earlier release that runs on the migrated database lists the shared definitions as before, and
  shows nobody another account's own.
- A request that adds a definition shares it unless the request says otherwise, as before. A page that does not know of
  an account's own definitions works unchanged and lists the shared ones only.
- A name is used once among the shared definitions of a model, and once among an account's own. An account keeps at most
  200 definitions of its own for a model, and a model at most 200 shared ones.
- When the sharing of a definition stops, the other accounts lose the definition. A request with its identifier answers
  them as for a definition that does not exist.
- The sharing of a definition does not stop once its author has left the workspace, or when its author is a service
  principal. Such a definition stays shared until somebody removes it. The same holds for a search ([PD-32](#pd-32)).
- A removed model keeps its report definitions, the shared ones and every account's own ([PD-30](#pd-30)).
- Every change to a report definition, also to an account's own, waits while the platform stores a change to the model,
  which can take some seconds.
- The Workspace keeps a person's own reports in the storage of the browser until its pages use these requests.

**Alternatives.**

- *A mark on each row of the one table that says whether the definition is shared*: an earlier release lists every row
  of that table to everybody who reads the model. After a return to such a release, each account's own definitions would
  be shown to all of them.
- *A shared copy, while the original stays its author's own*: the two differ as soon as the author removes one and adds
  it again with other settings, and nobody knows which one a colleague means.
- *A revision for each definition*, as a search has: a definition is never changed. Only adding, sharing and removing
  can meet, and each of them changes the list.
- *Deleting a definition whose sharing stops after its author has left*: a request to stop sharing would delete a
  record. Removing a definition is a request of its own, which says so.
