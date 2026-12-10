# Platform implementation plan

Baseline: **14 October 2026**. Deliver the complete [V1 requirements](requirements.md): all currently supported converter formats, integrations and existing RDF; editable/importable/exportable query, visualization, validation and derivation catalogs; read-only MCP; internal, DigitalOcean and AWS deployment. V2 adds model modification through modellers and other inputs.

The platform is not ready for that release. A local ArchiMate/BPMN/PlantUML import/explore prototype, a new modular [Vue workspace](../ui/README.md) and a standalone shared MCP implementation exist, alongside reusable components listed in the [inventory](capability-inventory.md). The Vue workspace is an initial frontend slice, not completion of tenant/catalog integration. The previous narrower plan is preserved as a [historical record](plan-upload-prototype.md), with its completed local proofs. Its deferred query editor/connectors/additional formats are now V1 requirements.

**Revised 20 November 2026.** Model editing no longer waits for the complete V1. Phase two is a LeanIX-familiar EA workspace over the same Linked.Archi models la-gram edits ([PD-02](decisions.md#pd-02)). It is delivered by an [editing track](#editing-track) (E0–E4) that runs beside the platform track (M0–M8) on a thin foundation: one tenant with workspaces, sign-in, and a model registry with versions ([PD-10](decisions.md#pd-10)). V1 requirements and acceptance are unchanged; only the order of delivery changes. The kernel the workspace and la-gram share, and the workspace itself, are separate repositories, so the workspace can be embedded without the platform ([PD-13](decisions.md#pd-13), [PD-14](decisions.md#pd-14)). Decisions and their reasons are in the [decision register](decisions.md).

**Editing track revised 24 November 2026.**

- **The workspace works on the chosen Linked.Archi metamodel,** exactly as la-gram does. ArchiMate 4.0 is the bundled
  default and ArchiMate 3.2 is kept as declared.
- **An organisation tailors its own metamodel** in the Metamodel Studio, and both tools use it
  ([PD-16](decisions.md#pd-16), [PD-17](decisions.md#pd-17)).
- **The screens keep the layout in the workspace mocks.** The chosen metamodel supplies the content.

The workspace and la-gram now exchange complete local RDF files and edit them in both directions. The ArchiMate
4.0 and 3.2 cases passed in Chromium. In a further run with the same draft kernel in both browsers, the tools
loaded a Studio-generated extension alongside its ArchiMate 4.0 base and exchanged edits.
The [detailed workspace plan](https://github.com/linked-archi/workspace/blob/main/.agents/specs/workspace/plan.md)
defines the rest of local acceptance (A), shared versioned persistence (B), full workspace tools (C) and live drafts (D).

## Shared release baseline, 6 December 2026 {#release-baseline}

| Repository | Recorded release or source | What it supplies |
|---|---|---|
| linked-archi-meta | Dec 4 core-vis 0.11 styles and updated shapes | The published asset set incorporated in kernel 0.1.7 and kept in 0.1.8. Treat later metamodel changes as a new verified asset pin. |
| Kernel | [0.1.8](https://github.com/linked-archi/kernel/releases/tag/v0.1.8), `10ad79f` | Shared editing and rendering baseline. Includes deterministic placement order, uploaded document lookup and shared palette preparation. |
| la-gram | [0.6.0](https://github.com/linked-archi/la-gram/releases/tag/la-gram-v0.6.0), `750cbd3` | The released web build and npm canvas/session `0.6.0` take kernel `0.1.8`. Use the separate [la-gram-git 0.1.2 build](https://github.com/linked-archi/la-gram/actions/runs/47628038192) for Git qualification. The local `0.7.0-alpha` line is outside the release baseline. |
| rdf2docs | [0.2.0](https://github.com/linked-archi/rdf2docs/releases/tag/v0.2.0), `54059e8` | The renderer uses la-gram canvas `0.6.0` and kernel `0.1.8`. The workspace consumes the separately published diagram viewport `0.1.0`. Shared graph interaction work stays in the rdf2docs and la-gram backlogs. |
| Metamodel Studio | [0.2.0](https://github.com/linked-archi/metamodel-studio/releases/tag/v0.2.0), `43dada4` | The standalone editor uses kernel `0.1.8`. The npm engine `0.1.0` passed the clean consumer check. Standalone `0.2.1` is the next development version. F05/W08 owns hosted authoring and serving. |
| Workspace | GitLab `main` at `c162fd8` | Uses public npm pins, including the shared kernel, both la-gram packages, the viewport and three platform view packages. The release handoff recorded 109 unit, 29 host and 56 interoperability checks plus W05 on Git and RDF4J. The app package is still at `0.0.0`. |
| Platform | GitLab `main` at `fd2db68` | Six public view packages. Git-only and RDF4J editing backends pass the loopback scenario. Integration with the released workspace pins has browser evidence on both stores. |

The [npm release guide](npm-releases.md) records the current versions and package owners. The
[workspace release evidence](https://github.com/linked-archi/workspace/blob/main/.agents/tasks/phase-c-release/tasks.md#published-2026-12-06)
records the tested archives. **The Phase C package gate is closed.** Hosted diagrams, shared reports,
reviewed import publication and hosted metamodel bundles remain W05/F05 work. The registry kernel
and la-gram-git each contain the same 272 bundled asset files and match the W05 bundle digest
`5bfcc619375bf871a1c9c29c2a6e0181b34d359b76dc91cc669af3bc1d4a2062`.

## GitHub migration

The workspace and platform source repositories moved to private repositories in the `linked-archi`
GitHub organisation. The approved preparation trees include the migration changes on top of the recorded
source checkout commits.

| Repository | GitLab main | Source checkout | Imported GitHub main | Approved tree | GitHub Actions |
| --- | --- | --- | --- | --- | --- |
| [Platform](https://github.com/linked-archi/platform) | `fd2db68` | `10877bd` | `19b5006` | `7adb1a0bf75b43cd2f82494b1a5780338d843927` | [Passed](https://github.com/linked-archi/platform/actions/runs/47681413024) |
| [Workspace](https://github.com/linked-archi/workspace) | `c162fd8` | `c162fd8` | `9e1cc78` | `e8c5011ed2a0b28aca0838280d931be71be758e1` | [Passed](https://github.com/linked-archi/workspace/actions/runs/47681419141) |

- [x] Apply PD-04 to the platform root `LICENSE` and `NOTICE`. Remove the tracked `.DS_Store` and Python
  bytecode and ignore their regeneration. Prepare workspace install, build, unit and host checks and
  platform JVM, contract and docs checks as read-only GitHub Actions workflows.
- [x] Qualify the current source baseline from isolated local exports. Platform passes 93 JVM tests, the
  application JAR build, 20 contract tests, strict MkDocs and `make qualify-editing-backends` on Git and RDF4J.
  The workspace browser passes review, publication, version reload and stale draft retention on both backends
  with npm la-gram-git `0.1.2` and the bundle `5bfcc619…`. Both workflow files pass `actionlint`.
- [x] Import each approved tree as one root commit on a private GitHub `main`. Verify author, committer and
  development checkout email `k@apptik.io`. GitHub attributes both import commits to `linked-k`.
- [x] Pass both GitHub workflows and fresh-clone checks. The workspace passed 109 unit tests, 29 host checks,
  56 interoperability scenarios with released la-gram and Studio, and W05 on Git and RDF4J. Switch the daily
  paths after the checks and retain the original `.gitlab` checkouts, local edits and workspace rebase backup.
- [ ] Enforce `main` protection and gate future release workflows. The repositories are private and the
  organisation is on GitHub Free. Enforcing `main` protection requires an eligible paid organisation plan.
  [GitHub branch protection availability](https://docs.github.com/en/repositories/configuring-branches-and-merges-in-your-repository/managing-protected-branches/about-protected-branches)
- [ ] Update package source metadata and trusted publishers when preparing the next release where applicable.
  Retain the published packages and their existing provenance records.

This migration applies to source repositories. F04 below delivers RDF model history through Git.

## Delivery strategy

Build one end-to-end authenticated slice first, then broaden input/execution adapters on the same contracts. Keep the existing prototype runnable during migration. Do not rewrite converter semantics, APM query knowledge or modeller behavior inside the platform.

```mermaid
flowchart LR
    subgraph ET [Editing track]
        E0[E0 Kernel and ArchiMate assets] --> E1[E1 Workspace on local models]
        E0 --> LG[la-gram on the kernel]
        E1 --> E2[E2 Server editing contract]
        E2 --> E3[E3 Diagrams, reports and bulk edit]
        LG --> E1
        E1 --> E3
        LG --> E3
        E3 --> E4[E4 Collaboration and proposals]
    end
    subgraph PT [Platform track]
        M0[0 Contracts and compatibility] --> M1A[1a Thin foundation]
        M1A --> M2A[2a Model registry and versions]
        M2A --> M1[1 Tenant foundation complete]
        M1 --> M2[2 Durable publication complete]
        M2 --> M3[3 All inputs and integrations]
        M2 --> M4[4 Catalog and query workbench]
        M4 --> M5[5 Visualizations and exports]
        M4 --> M6[6 Validation and derivation]
        M4 --> M7[7 Platform MCP]
        M3 --> M8[8 Deployment and V1 acceptance]
        M5 --> M8
        M6 --> M8
        M7 --> M8
    end
    M2A --> E2
    M7 --> E4
    M8 --> V2[V2 release]
    E4 --> V2
```

Two tracks run in parallel. The **platform track** (M0–M8) keeps its scope and exits. The **editing track** (E0–E4) starts now: E0 and E1 need no backend, and E2 needs only the thin foundation, 1a and 2a. Those are the first slices of M1 and M2, built with their tests, not replacements for them; the rest of M1 and M2 completes on the same code after E2. A component both tracks need, such as the RDF4J loader, the graph manifests or the validation runner, is built once, to the stricter of the two exits.

These are dependency milestones, not fixed-duration sprints. M3 and M4 can overlap once publication contracts are stable; M5–M7 share catalog/query infrastructure. Operational work begins in M1 and is qualified in M8. Staffing, representative model sizes and compatibility-spike results are needed before committing to calendar dates.

## 0 Contracts and compatibility

**Current state, 18 October 2026:** the [executable contract increment](contracts.md) adds current-local OpenAPI, draft dataset/graph/run/package schemas, 12 adapter descriptors, six RDF parser fixtures and serialized API checks. All six selected converters have exact binary hashes across runtime and qualification locks. [Structurizr, Backstage and LeanIX](converter-qualification.md) now have synthetic conversion, identity, mapping-loss and offline SHACL proofs. [RDF dataset compatibility](rdf-compatibility.md) now covers six syntax paths, explicit default/IRI/blank-node bindings, nested triple terms and isolated RDF4J/export/recovery checks. P01–P04 remain partial: reproducible adapter distribution, broader source coverage, the public RDF 1.2 result contract, full rule-pack behavior and tenant API contracts are still required. [Validation and derivation qualification](rule-qualification.md) establishes RDF4J SHACL plus a bounded CONSTRUCT subset with real ArchiMate probes and explicit TIME gates; the hosted runner remains unimplemented. The three newly qualified converters still require platform integration gates before upload support.

- [x] Inventory platform, converters/pullers, semantic assets, APM/MCP, Navigator, la-gram and generators.
- [x] Define V1/V2 boundaries, tenant URLs, dataset modes, catalog lifecycle and module ownership.
- [x] Move the local application, HTTP proof and rule qualification to Kotlin with one checksum-pinned Gradle wrapper; retain the existing JVM regression tests. See the [build/module diagram](repository.md#jvm-build).
- [x] Pin the six selected converter build digests and qualification inputs; record source revisions/local modification observations separately from build provenance.
- [x] Refresh runtime semantic assets from their configured source directory without image rebuild/restart; retain exact profile files and provenance per import. Semantic content changes do not require a converter relock.
- [ ] Extend semantic refresh to configured Git/HTTPS sources, schedules, freshness indicators and explicit revalidation/retest of dependent definitions/results (DAT-09).
- [ ] Add fixture coverage for six converter families and six RDF syntaxes, with expected graph roles/identities and mapping warnings.
- [ ] Prove RDF 1.2 end to end: canonical artifact, managed store, typed query envelope, MCP and selected renderers. Identify deliberate projections.
- [ ] Qualify SHACL features and a derivation engine/subset against ArchiMate 3.2, ArchiMate 4 and TIME rules, including provenance and termination.
- [ ] Specify machine-readable OpenAPI, dataset/graph manifests, adapter descriptors, run envelopes and package JSON Schemas.
- [ ] Specify the change-set contract ([PD-08](decisions.md#pd-08)): a TriG document with `added` and `removed` graphs, base model version, author, intent and origin; JSON Schema and fixtures shared with la-gram's merge fixtures.
- [ ] Specify logical graph roles for editable models in the graph manifest ([PD-06](decisions.md#pd-06)): `model`, `semantic`, `views` and model `provenance`, plus `source`, `derived` and `metamodel`; version the schema and define provenance trust/export separately from server audit ([PD-18](decisions.md#pd-18)).
- [ ] Agree the conformance suite with the kernel repository, which holds it ([PD-14](decisions.md#pd-14)): models with their expected IRIs, canonical Turtle and validation findings, run by the kernel, la-gram, the workspace and this repository's Kotlin validator.

**Exit:** a committed compatibility matrix and executable fixtures support the chosen contracts. Any unsupported native source feature, rule construct, serializer or backend behavior has an explicit capability error and a planned resolution. The V1 input list cannot silently shrink because one adapter is difficult.

## Editing track

The editing track delivers V2 ([MOD-01–MOD-07](requirements.md#phase-two-model-modification)) as an EA workspace a LeanIX user can find their way around: Home, Inventory, Reports, Diagrams and Administration, a search that jumps to a fact sheet, and a fact-sheet page with sections, relations, subscriptions, comments, to-dos and resources ([PD-02](decisions.md#pd-02)). The loaded metamodel assets supply the content of the fixed screens ([PD-09](decisions.md#pd-09)). Each edit is a change set ([PD-08](decisions.md#pd-08)). Navigation follows public LeanIX documentation; nothing is taken from Turbo EA or SAP ([PD-03](decisions.md#pd-03)).

The work spans six repositories. E0 and E1 have executable local editing evidence. The remaining work is listed below.

- **The screens are fixed** (PD-17); their content comes from the chosen metamodel: fields, sections, relationship
  rules, viewpoints, questions, notation and terminology.
- **Lifecycle, subscriptions, tags, status and portfolio fields** appear when the chosen metamodel or an
  organisation's extension declares them.
- **LeanIX-like navigation** does not require a LeanIX data model.

| Repository | Holds |
| --- | --- |
| `linked-archi-kernel` (new, [PD-14](decisions.md#pd-14)) | model logic shared by la-gram, the workspace and other tools: metamodels, permitted relationships, IRIs, changes, diff and merge, validation; the conformance suite |
| `linked-archi-workspace` (new, [PD-13](decisions.md#pd-13)) | the EA workspace: embeddable package and custom element, standalone site, model sources, host contract |
| `linked-archi-platform` (this one) | hosted API, model registry, editing contract, imports, hosting of the workspace build, shared view renderers ([PD-15](decisions.md#pd-15)) |
| `la-gram` | the modeller; moves onto the kernel in its own task and packages its canvas for the workspace |
| `linked-archi-meta` | the metamodel assets, made fact-sheet ready |
| `metamodel-studio` ([PD-16](decisions.md#pd-16)) | the metamodel authoring engine, and the standalone studio that designs a metamodel and generates its asset set |

### 1a Thin foundation

**Implement:** the hosted API on Spring Boot beside the prototype; PostgreSQL migrations and typed configuration; OIDC sign-in with the synthetic test issuer; one preconfigured tenant with workspaces and the TEN-03 roles; an audit record for every mutation. Keep `app/` runnable.

**Exit:** a signed-in user sees only the workspaces they belong to. An anonymous request and a write by a viewer are refused by the server. Metadata survives a restart.

**Requirements:** first slices of TEN-01–TEN-03, TEN-05 and OPS-05. Two-tenant isolation, credential management, tenant administration and tenant routes (TEN-01, TEN-04, TEN-06, TEN-07) complete in M1.

**F01 qualification, 2026-12-07.** The Spring Boot service passes the local 1a workspace metadata exit
against PostgreSQL `18.7` and a synthetic OIDC issuer. The authorization-code flow verifies issuer and
audience and establishes a server-side session. The qualification covers filtered workspace lists, guessed
IDs across workspaces and tenants, viewer/editor write denial, CSRF, logout and membership revocation on
the next request. An administrator rename and its audit event both survive service restart. GitHub CI is
configured to run the same target. [Run the hosted foundation](hosted-foundation.md#run-the-qualification)

Adding the Gradle module changed two build fingerprints in the rule qualification lock. Replaying all
37 checks against the same 14 pinned semantic assets refreshed the evidence without changing the rule
or metamodel pins. [Rule qualification](rule-qualification.md#run-and-maintain-the-proof)

### 2a Model registry and versions

**Implement:** stable models with immutable versions and a current-version pointer moved only after storage verification; optimistic concurrency on that pointer; the canonical loader for la-gram files; manifests carrying each graph's physical context and its logical role and IRI ([PD-06](decisions.md#pd-06)); the semantic bundle pinned per version; export as la-gram Turtle and TriG.

**Exit:** the shared canonical ArchiMate 4.0 fixture, its 3.2 compatibility fixture and an extension fixture
import/export without semantic, geometry or model-provenance loss. Canonical output is stable; raw seed
normalization is tested separately. A model of a Metamodel Studio extension opens and edits the same way in both
tools. LeanIX remains a compatibility case. Two versions coexist without context
collisions; manifests locate graphs. F02 versions the schema for the fourth saved role, `provenance`; F03 defines
how client provenance is validated while server audit records remain server-owned ([PD-18](decisions.md#pd-18)).

**Requirements:** first slices of DAT-01, DAT-02, DAT-08, ING-02 and ING-07; MOD-01 storage. Leased jobs, publication generations and recovery (OPS-02, DAT-03–DAT-09) complete in M2.

**F02 hosted reads, 2026-12-07.** PostgreSQL binds each model to a workspace and an operator-selected
backend. The hosted API resolves current membership before reading branches and immutable versions from
Git or RDF4J. Both stores retain the exact TriG and version pin. The separate v1 storage manifest adds the
four graph roles and digests, and the recorded physical contexts for RDF4J. Git and RDF4J preserve their
existing branch publication and concurrency rules.

The hosted qualification uses real PostgreSQL and both stores on the pinned ArchiMate 4.0 Shop. It verifies
exact RDF and asset pins, graph context read-back, cross-workspace and cross-tenant access, revocation and
service restart. The F04 HTTP replay also verifies nine published versions, including repeated merges,
on each backend.
[Run the hosted model qualification](hosted-foundation.md#bind-published-models-to-workspaces)

**F02 canonical import and export qualified locally, 2026-12-07.** The operator importer uses the released
kernel 0.1.8 to validate and provision Turtle or TriG using the model's declared metamodel and offline pinned
assets. The hosted version serves its exact TriG archive and can serialize canonical la-gram Turtle using
that version's asset pin. On Git and RDF4J, all six model/backend combinations reimported their Turtle to the
exact archived TriG. The fixtures cover ArchiMate 4.0 Shop, a declared 3.2 raw seed and a Studio 0.1.0
extension. RDF4J reads verify geometry, provenance and semantic data in their respective physical contexts.
The qualification also tests workspace access and rejects unsupported graph scope, invalid authored fields
and missing or altered assets. The released browser interoperability suite passed 57 checks. In a separate
local file-open check, both editors read the codec's 3.2 and Studio exports in both formats. The Studio model
re-exported all 262 quads from each editor. The 3.2 model retained all 38 original triples and both editors
produced the same 44 quads after file-open normalization.
[Import and qualify canonical models](hosted-foundation.md#import-a-canonical-model)

Keep the full 2a exit open for the hosted two-tool edit/reload journey and the LeanIX compatibility case.
F03/W05 cover hosted writes and the client connection, and F05 covers managed metamodel publication.

### E0 Kernel integration and ArchiMate assets

**Implement:**

- **K01:** verified 2026-11-26. The kernel retains 98 la-gram commits. The clean build and package tests
  passed on `7f17a3a`, and fresh consumers loaded the packed source and W04 preview separately.
  [GitHub Actions check](https://github.com/linked-archi/kernel/actions/runs/45754850667/job/139690964871)
- **K02a:** caller-supplied asset base, validation worker, software/build identity and isolated checkpoint storage;
  full-model snapshot/session/export contracts. Implement the proposed shape-to-form descriptor with W04.
- **S01 local qualification complete.** Both apps pass the ArchiMate 4.0 canonical and negative-edit cases,
  declared 3.2, and a Studio-generated extension of 4.0 with authored SHACL fields and groups. The workspace
  demo and mocks use the bundled case's RDF and preserve the layout.
- **K02b local package qualified.** Version `0.1.5` freezes the export map and carries the conformance runner
  and fixtures used by W03/W04/L01. Registry publication and consumer verification remain open. Broader
  Studio API and Kotlin validation qualification follow separately.

**Exit:** packed kernel runs in clean consumers and the Vite browser under CSP; both tools load pinned fixtures
and agree on normalization/findings. API release follows the real editing slice, not the shell.
K02a/K02b are stages of the existing K02 ticket; other repositories can continue to refer to K02 as a whole.

### la-gram on the kernel (L01)

**L01 complete, 2026-11-27.** The apps' lockfiles install the same kernel `0.1.5` archive. Shared model
modules and assets come from the kernel. A clean la-gram install passes web, desktop and CLI builds,
2,141 unit and timing tests, 102 browser tests including Electron, and the packaged CLI model checks.
The production builds pass 42 bidirectional browser checks across the two bundled cases and the extension.
See la-gram's `.agents/tasks/kernel-migration/tasks.md` for the exact versions, checks and file rationale.

**Earlier evidence, 2026-11-25.** la-gram and the workspace installed the identical draft kernel 0.1.4 archive. The local
migration checks cover web, desktop, CLI, documentation, browser and canonical fixture equivalence. The
kernel owns the shared tests and assets. Bidirectional browser editing has passed on ArchiMate 4.0 and 3.2.
S01 defines the presentation metadata. The original mock layouts show the default RDF projection. For all
metamodels the tools use language-tagged ontology and taxonomy labels.
The ArchiMate 4.0 browser handoff covers creation, relationship editing, type changes with matching findings,
change-set replay and deletion cascades. On 2026-11-26 both browsers also loaded the Studio-generated extension
on draft kernel `0.1.5-w04.0`, agreed on the extension's required-field finding and preserved extensions in
the bidirectional handoff.

L01 is a prerequisite for E1/A and L02. K02b tracks publication and checks of the registry artifact.

### E1 Workspace on local models (milestone A)

The detailed plan and acceptance matrix are in
[`linked-archi-workspace/.agents/specs/workspace/plan.md`](https://github.com/linked-archi/workspace/blob/main/.agents/specs/workspace/plan.md).

**Order:** verify W01 → K01/K02a browser/session support and S01 fixture → W02 real local RDF → small W03/W04
editing slice → full local acceptance matrix with L01/K02b. No platform backend is needed. The stub is for shell
checks only; all mutation logic comes from the kernel.

**Implement:** complete-model source/session rather than reconstructed inventory rows; ArchiMate Element pages,
shape-driven fields, permitted relationships, search/inventory, draft/review/undo/recovery and canonical save.
Prototype the first path: open → edit label/definition → add relationship → review/save → edit in la-gram → return.
Then expand inventory/bulk work and optional profile fields. Preserve dirty drafts across lifecycle changes.

**Exit:**

- Both applications consume the same kernel and pinned ArchiMate assets and pass bidirectional **browser** tests.
- Creation, change-type, deletion and relationship edits preserve identities, direct/qualified triples,
  `rdf:reifies`, memberships, views, geometry, folders, styles, extensions and model provenance.
- Canonical no-edit saves are stable; noncanonical input has a documented normalization diff. Only intended edits
  and specifically expected metadata changes occur; validation findings match pinned expectations.
- Turtle/TriG pass first; other formats are qualified for supported RDF terms. Unsupported terms never disappear
  silently. Arbitrary graph contexts are not promised by the existing flatten/repartition loader.
- Undo/redo, draft recovery, safe source/config switching, keyboard use and 10 000-element targets pass.
- Plain HTML hosting keeps isolation/CSP guarantees. Local file handoff does not imply live synchronization.

**Current status, 2026-12-06.** The K02b registry check has current evidence on kernel `0.1.8`.
The W03 keyboard pass, W04 local editing and S01 matrix pass. E1/A remains open for the W03 scroll
target. The two recorded 10,000-element runs on the prior pin measure 59 rAF/s with one estimated
missed refresh at the first input. The owner schedules the new scroll check after server work.
VoiceOver is in the accessibility backlog.

### E2 Server editing contract

**Contract and qualification, 2026-12-05.** The [branch-aware draft and Shop scenario](branch-interoperability.md)
define independent branches, immutable RDF versions, and graph-aware review and publication under proposed
[PD-20](decisions.md#pd-20). The local run passed with la-gram-git 0.1.1, preserving all 259 quads across
four named graphs through both merges and keeping both heads unchanged on conflict.
F02–F04 and W05 still require a hosted candidate and the two-client checks below.

**Backend qualification, 2026-12-05.** The platform loopback API passes the same Shop scenario
against private Git storage and RDF4J 6.1.0 NativeStore. It verifies all four RDF graphs, exact
candidate exports, two-parent and repeated merges, SHACL blocking, scoped reads and writes,
concurrent publication, retry and editing-service restart. The RDF4J run also verifies that a
Git-backed model can coexist on the same listener. The test uses la-gram-git 0.1.1 and the pinned
bundled assets. [Run both backends](branch-interoperability.md#run-the-two-editing-backends).
F01 hosted identity and hosted Git delivery remain open.

**W05 browser integration, 2026-12-05 and 2026-12-06.** The workspace opened and verified the pinned model on both stores
under its host CSP. An editor proposed a change, a separate curator verified and published the candidate,
and readers reloaded the exact version. A stale submission preserved the creator's draft. The repeat
used the registry kernel `0.1.8`, la-gram canvas/session `0.6.0` and la-gram-git `0.1.2`, with server
bundle digest `5bfcc619…`. [Workspace W05 evidence](https://github.com/linked-archi/workspace/blob/main/.agents/specs/workspace/tasks.md#w05-platform-source)

**F04 loopback delivery.** Both backends export protected Git refs with the exact reviewed TriG and version
manifest. The HTTP run covers nine version blobs per backend, ordered merge parents, safe retry after restart,
ref divergence, return edits based on the exported commit and overlapping and delete-versus-edit conflicts.
The browser run uses la-gram `0.6.0`, npm la-gram-git `0.1.2` and the released workspace component pins. On
each backend, the workspace edit and la-gram diagram edit merge via review, and both editors reload the
result. The import activity, all four graph identities, geometry and asset pin survive. The browser's Git
provider uses real disposable repositories. Hosted identity, forge binding and provider-side protection remain
E2/B work. [Run F04 qualification](branch-interoperability.md#run-the-browser-round-trip)

**Implement:**

- **In this repository, the change-set API:** a draft against a base version, server-side SHACL validation with the pinned bundle, review, and publication of a new version. Conflicts are reported, never overwritten.
- **Authorization:** edits are authorized per workspace and graph scope ([PD-11](decisions.md#pd-11)).
- **Source ownership:** set per model. Edited models are platform-owned; imported sources are read-only or overlaid.
- **In the workspace, the platform model source:** tested against this repository's published OpenAPI. The platform serves a pinned version of the published workspace build with that source and its session, and holds no copy of the workspace.
- **la-gram through Git:** qualify outbound graph-preserving TriG and Git commit-to-version lineage for the
  four-graph editing contract. la-gram edits come back through Git ingress as change sets. The protected
  publication ref and independent working refs follow the proposed [PD-20](decisions.md#pd-20) extension to
  [PD-12](decisions.md#pd-12).

**F03 hosted editing API, 2026-12-07.** The hosted service accepts change sets and merge proposals through
the existing branch contract. OIDC sessions supply actor identity, workspace roles and explicit graph
grants. A platform-owned binding can opt into writes. The version's kernel asset pin governs validation and
merge. Publication checks the reviewed digest and branch head and applies the current workspace review
policy. The audit trail records attempts and outcomes in PostgreSQL. RDF model provenance remains part of
the versioned model.

`make qualify-hosted-editing` passed with a signed OIDC test issuer, PostgreSQL, Git and RDF4J. On each
backend it exercises scoped reads, CSRF, revocation on live sessions, stale and conflicting reviews,
four-eyes and self-publish, and exact publication and restart reads. A Studio-authored extension both
blocked a removal of its required field and merged a valid field edit with an independent branch edit.
The F02 hosted read and canonical round-trip suites passed in the same run. The full hosted Workspace
and la-gram Git journey remains an E2 check.
[Enable and qualify hosted editing](hosted-foundation.md#enable-hosted-editing)

**W05 hosted Workspace sign-in, 2026-12-07.** The Workspace browser uses the platform's same-origin OIDC
session, obtains CSRF values for writes and reads model-scoped action flags. The browser qualification on
Git and RDF4J proves editor submission, separate curator publication, viewer refresh to identical TriG,
stale draft retention, and audit attribution after restart. The asset files come from the installed
kernel pin. [Qualify Workspace sign-in](hosted-foundation.md#qualify-workspace-sign-in)

**W05 graph-scoped opening, 2026-12-08.** A signed-in Workspace user with access to the model graph
can inspect the authorized projection with the selected metamodel. Git and RDF4J browser runs verify
the exact scoped RDF and checksum, visible facts, unavailable geometry when the views graph is outside
the grant, read-only controls and the same scope after publication and refresh. A grant without the
model graph still serves scoped TriG and the Workspace reports the metadata requirement. [Run the
scope qualification](hosted-foundation.md#qualify-workspace-sign-in)

**W05 hosted conflict resolution, 2026-12-08.** An editor with full model access can choose the target
or source for each supported conflict group. The server preserves clean changes on both branches,
validates with the target's pinned metamodel and stages a separate review linked to the original conflict.
Resolution and first publication both check the target and source heads. Four-eyes policy applies to
the new review. The signed-in Chromium qualification passed on Git and RDF4J for both alternatives
in same-field and catalog delete-versus-edit conflicts. It checks exact RDF, ordered parents, the
asset pin, stale heads and audit attribution after restart. The 95 app tests, 22 contract tests and
the hosted read, canonical import and editing qualification also pass. The loopback regression
checks nine Git deliveries against their manifests and RDF bytes on each store.
[Resolve a hosted merge conflict](hosted-foundation.md#resolve-a-hosted-merge-conflict)

**F04 hosted Git binding, 2026-12-08.** An operator binds each model to authenticated SSH repositories.
Editors submit the exact working tip as a reviewed change against the current protected delivery.
Curators deliver the current published version with its complete TriG, graph and asset pins, and Git
parent history. Delivery verifies ancestry and takes an explicit lease on the observed publication
ref. The signed OIDC qualification passed on Git and RDF4J with separate working and publishing
keys on a disposable OpenSSH provider. It checked provider write permissions, graph grants, CSRF,
review and publication, immutable RDF bytes, independent branch heads, stale and divergent refs,
audit attribution and an identical delivery after restart. The two-tool loopback browser journey
also passed on both stores. The 95 app tests, seven hosted tests, 22 contract tests, both JAR builds
and strict docs build pass. Live forge permissions remain open.
[Connect and qualify hosted Git](hosted-foundation.md#connect-a-hosted-git-repository)

**W05 pinned Workspace delivery, 2026-12-08.** The hosted service verifies the external Workspace
npm archive and the separately pinned kernel assets at startup. Its authenticated landing page loads
the release files by SHA-256 on the same origin. Chromium loaded the served module and WebAssembly,
opened and cancelled the staged la-gram editor, and published and refreshed exact reviewed TriG on
Git and RDF4J. The server restart preserved both published versions and audit receipts. The
qualification used `@linked.archi/workspace@0.0.0` packed from Workspace commit `6fd4d5c`, archive
SHA-256 `3302a504550871c8d3653cf0b07c86fd12ac115eef0a49b28b2e8ceabbfe070c`, and the bundled kernel
pin `5bfcc619375bf871a1c9c29c2a6e0181b34d359b76dc91cc669af3bc1d4a2062`. The existing OIDC browser
qualification, six hosted tests, 22 contract tests, hosted JAR and strict docs build also pass.
[Serve and qualify the pinned Workspace](hosted-foundation.md#serve-a-pinned-workspace-build)

**F04 hosted two-tool candidate, 2026-12-08.** Chromium passed on Git and RDF4J with the pinned
Workspace candidate from `6fd4d5c`, la-gram web `0.6.0` and la-gram-git `0.1.2`. The two independent
branches carried a Workspace fact-sheet edit and a la-gram diagram edit. The service used signed
OIDC actors for submission, review and publication. la-gram's GitHub-format browser calls used the
test adapter to fetch and push real commits over SSH. Workspace's refresh received the exact
reviewed TriG delivered to the protected Git ref, and la-gram's Pull loaded equivalent quads and the
same diagram geometry. Both stores preserved graph identities, the asset pin, historical provenance,
both ordered Git parents and the source head. Restart and delivery replay preserved the RDF and audit
records. The pinned Workspace delivery, hosted Git HTTP and local two-tool regression runs passed.
[Run the hosted browser round trip](branch-interoperability.md#run-the-hosted-browser-round-trip)

**MOD-04 reviewed source refresh, 2026-12-08.** An operator can register a dedicated source branch for
an editable model. The hosted service stages the difference from the current source head for review,
checks the pinned metamodel and records the submitted revision and digest on the immutable source
version. A separate merge review brings compatible source changes into the edited branch. The
signed-in qualification passed on Git and RDF4J. A first refresh preserves an approved name and diagram
position. A later refresh uses the prior source version as common ancestor, reports a same-property
conflict and retains its separate source change when a curator publishes the resolution. Stale and
unauthorized submissions leave the heads unchanged. Historical RDF, source metadata and the audit
sequence survive restart. The hosted two-tool regression, 95 app tests, seven hosted tests and 22
contract tests pass. [Refresh an imported source through review](hosted-foundation.md#refresh-an-imported-source-through-review)

**F03 interrupted publication recovery, 2026-12-08.** The signed-in qualification passed on Git and
RDF4J. It forced PostgreSQL audit writes to fail after each backend committed a reviewed version, then
restarted Platform against the same stores. Recovery recorded the original curator and the exact branch
and version once. A later branch advance and another curator's idempotent retry preserved the original
version and RDF. A started attempt for the same review with no matching operation ID stayed pending.
The source-refresh and hosted two-tool regressions passed on both stores. The 96 app tests, seven
hosted baseline tests, 22 contract tests, hosted JAR and strict docs build also passed.
[Run the interruption qualification](hosted-foundation.md#recover-interrupted-review-publications)

**Workspace and forge release preparation, 2026-12-08.** A proposed `@linked.archi/workspace@0.1.0`
archive was built from integration commit `6fd4d5c` with a version-only manifest and lockfile patch.
Its SHA-256 is `88c3efd77e96ed2c076f02a2ec11f35ed757353b28257651ba7b26d8616c31d2`. The build,
131 unit tests, 29 Chromium host checks, 56 interoperability checks and clean consumer install passed.
Pinned Workspace delivery and the default hosted two-tool run passed on Git and RDF4J. The
configured-forge HTTP and browser runs passed against disposable OpenSSH. Both unauthorized fast-forward
probes were denied and preflight refused to reuse occupied fixture refs. Seven hosted baseline tests,
28 contract-runner tests and the strict docs build passed.
[Run against forge test repositories](branch-interoperability.md#run-the-two-tool-scenario-against-forge-test-repositories)

**W05/F04 published Workspace qualification, 2026-12-09.** npm's `@linked.archi/workspace@0.1.0`
archive matches the `v0.1.0` Actions artifact byte for byte. Its SHA-256 is
`88db77791df3de7523fb1695b85c1f1a4eaf635f1645889e8abecd67ccf66ada`. A clean registry install
passed npm signature and attestation verification. Platform's pinned delivery and Workspace–la-gram
browser round trip passed on Git and RDF4J with this archive. The browser run used the signed test
issuer and disposable OpenSSH. The intended forge's staging run remains the live qualification.
[Release run](https://github.com/linked-archi/workspace/actions/runs/48227770180)

**Branch review and publication settings.** Editors and curators select submitted reviews on the
target branch. Workspace administrators choose whether ordinary Workspace edits require a separate
curator. Optional review retains candidate validation, current graph grants, audit attribution and
the branch head check. Git proposals and merges keep their review workflow.

The 2026-12-10 staging preview pairs the hosted JAR (SHA-256
`ee75704c5881e7914c819fcc70da5212dc486e62a40dc529624b8a446f717d35`, working tree based on
`7732990`) with Workspace `0.1.1-staging.20261210.1` (archive SHA-256
`e30e367a032db416871794f6f558986ffb149143d38c661c54a46062c556ce86`, based on `ec42965`).
On both stores, the exact package and JAR passed OIDC browser checks for selecting reviews, comparing
the original and candidate diagram after publication, switching the workspace policy and direct saving.
The public staging module matched the tested bytes. Migration V6 succeeded, the existing Shop review
retained its publication receipt and the workspace retained its independent-curator policy.

Later on 2026-12-10, staging switched its default from `shop-git` to `shop-diagram-test` under the
same tenant. The owner selected optional review for `diagram-qualification`. The curator is a member
of that workspace and has all four graph grants. Workspace preview `0.1.1-staging.20261210.2`
(archive SHA-256 `e8080ca22cf02e781d5e67e917b602c21e6f4920fed2272639c55f680a8691c9`) labels
direct publication **Submit to branch**. The packaged OIDC browser test passed on Git and RDF4J.

**Packaged Platform preview, 2026-12-09.** The local staging bundle contains the Java 25 server and
operator import JARs built from `7732990`, the locked model codec, and the published Workspace
`0.1.0` tarball. Its SHA-256 is `1eb1d36a4093e7340404f4a01158f90480fe673993c5b52a65c9ebd71aeb5e45`.
The unpacked operator tool imported the same Shop RDF and four graph identities on Git and RDF4J.
The executable hosted JAR passed pinned Workspace sign-in, review, publication and restart against
both disposable stores. The regular in-process run also passed. The bundle is ready for an approved
HTTPS staging origin with the intended issuer and forge fixture repositories.
[Qualify the packaged server](hosted-foundation.md#qualify-the-packaged-hosted-server)

**Exit:**

- a workspace API edit and a la-gram Git edit of the same ArchiMate model/base merge into one version; **F04 is required for this B exit**;
- independent branches advance separately, a second merge uses the last integrated source version as its base,
  and a stale review cannot advance the target;
- a conflicting edit appears in review and cannot overwrite the published model;
- a refresh of an imported source does not erase approved edits;
- every change carries its actual tool/actor and lineage; pre-existing model provenance survives;
- both tools reload matching published RDF and pinned assets; same-property and delete-versus-edit conflicts are tested;
- the build the platform serves is the package a host embeds.

**Requirements:** MOD-01–MOD-04; MOD-07 for la-gram Turtle and TriG.

### E3 Diagrams, reports and bulk edit

**Implement:**

- W06 creates diagrams, catalogs and matrices from inventory selections and model-question results after W04.
  L02 supplies the la-gram preview and staged editor. La-gram keeps its own history during the session.
  The workspace applies the result to its draft as one undoable edit. W05 adds hosted saves.
  The workspace records the local browser qualification under W06 in its tasks.
- the first reports: ArchiMate landscape/capability map, matrix, interface flow, questions and data quality; lifecycle roadmap/portfolio appear when the active profile supplies the fields. They are built on the shared view renderers this repository publishes ([PD-15](decisions.md#pd-15)) and defined as visualization artifacts, held to the catalog contract once M4 provides it;
- the local W07 capability map uses the chosen metamodel's authored capability question and R01's private
  capability-map and view-contracts archives. Its links open workspace fact sheets from the current draft.
  The Portal installs the same archives and passes its production build, 54 unit tests and browser workflow;
- the local W07 application dependency matrix places the authored providers on rows and consumers on
  columns. Each cell includes the dependency and any intermediary service. It shares the linked table
  and CSV answer from the current draft.
- the local W07 data quality report uses the draft's SHACL results from the loaded metamodels.
  The shared report-view candidate displays severity-filtered findings linked to fact sheets.
  Its table and CSV apply the same contact privacy setting. The Portal builds and exercises report-view
  from the same archive.
- the local W07 interface flow report uses the loaded question's qualified relationship and directed
  endpoints. It reuses report-view for linked flows and keeps the raw bindings and CSV from the same run.
  Both ArchiMate editions use the questions bundled in the shared kernel `2001d3a8…` archive.
- the local W07 lifecycle roadmap projects the same Studio-authored phase dates as the fact sheet.
  It shows linked phases on a common calendar scale. Its table and CSV retain the RDF dates and identities.
- the local W07 portfolio compares two numeric SHACL fields applicable to a common element type.
  The plot, linked table and CSV reflect the selected fields and values in the open draft.
- W07 saves private report definitions by source and model. It restores question parameters,
  display settings, severity filters or axes when the loaded asset pin matches. The current
  RDF draft supplies each result. Shared definitions and versioned runs follow the catalog and W05.
- W07 downloads local report images through the shared report-view package. The current
  cards, table or plot supply SVG and PNG with model and version context. The Portal uses
  the same SVG exporter for its capability treemap.
- Excel and CSV export. Local imports match existing element IRIs, validate against the pinned shapes and
  apply the reviewed change set to the workspace draft. This W07 slice follows W04. W05 adds server publication;
- metamodel administration: its screens in the workspace, on the metamodel authoring engine ([PD-16](decisions.md#pd-16)), and in this repository the storage, versioning and serving of the asset sets it generates for workspace-specific types and fields.

**Local Phase C qualification, 2026-11-29.** W06 staged views and W07 reports and reviewed import use the
local draft. W08 shows the version and load status for each model declaration. Studio produces a typed
engine archive and its browser authors a pinned extension. Both apps load the same export in the local
interoperability suite and edit and validate its authored SHACL field. The owner deferred W05/F05 hosted
saves, shared reports, reviewed import publication and asset serving. The Portal and static explorer
passed their browser checks on the six rebuilt R01 archives. Public npm with the `@linked.archi` scope
was selected for the shared packages, and the renderer and Studio engine publication dry runs passed.

**Package alignment, 2026-12-01.** The private Portal, static explorer and view adapters use
`@linked.archi`. The Portal build and browser workflow and the static explorer checks passed with
clean local installs of the six candidate renderer archives. [Package sources and release order](npm-releases.md)

**Publication, 2026-12-06.** The six view packages, the Studio engine `0.1.0` and rdf2docs' diagram
viewport `0.1.0` are on npm, each registry copy the reviewed archive byte for byte. The six are the
2026-12-01 candidates, so that day's Portal and static explorer checks ran on the published bytes.
The workspace installs its four from npm and passes its checks; Studio's kernel checks pass on the
engine installed from npm. The Phase C release gate closed on 2026-12-06.

The owner's implementation order is Phase C package qualification, server work through
W05/F05, then the W03 scroll check. The hosted E3 checks run during the server work.

**Exit:**

- a diagram edited in the workspace opens unchanged in la-gram;
- each report runs against a pinned model version;
- a spreadsheet import is reviewed as a change set before publication;
- a field added as a pinned ArchiMate extension appears in both tools after reload, with the base vocabulary intact.

**Requirements:** MOD-01 view content; VIS-01–VIS-05 for edited models.

### E4 Collaboration and proposals

**Implement:** authorized collaboration rooms per draft, with la-gram and the workspace as clients; comments, to-dos and notifications on subscriptions; write-capable MCP tools that only create change sets for review, after M7.

**Exit:** two people, one in la-gram and one in the workspace, edit one draft live; reconnect/replay converges without lost edits, revocation works and one reviewed version is published. An agent proposal retains its actor/origin. Read-only MCP credentials cannot propose. This is milestone D, separate from E2/B shared persistence.

**Requirements:** MOD-05, MOD-06.

## 1 Tenant foundation

**Implement:** create the independent platform repository/build boundary; add API and worker entry points, PostgreSQL migrations, typed configuration, object-store adapter, audit/events and internal Compose. Preserve the current `app/` as the prototype until the replacement journey passes.

Add OIDC/session/CSRF, principal mapping, tenants/workspaces, the role matrix, service grants, credential rotation and proposed routes. Add tenant administration and the portal shell. Provision private tenant RDF4J repositories and verify query/write/operator service boundaries. Add tests for anonymous internal mode and authenticated network mode.

**Exit:** two users in two tenants, with restricted workspaces inside one tenant, cannot read or mutate each other's objects through API, IDs, downloads or backend paths. Authentication persists/expires as designed. Storage and configuration survive service replacement. A registered service principal has only its intended capabilities.

**Requirements:** TEN-01–TEN-07; foundation for OPS-01–OPS-05 and OPS-08–OPS-09.

## 2 Durable publication and existing RDF

**Implement:** source/model/version/dataset registry, graph-role manifests, immutable artifact persistence, leases/fencing, publication generations, cancellation/retry, recovery and deletion. Port the ArchiMate adapter and add direct RDF parsing. Support original/default/blank-node context mappings and explicit semantic profiles/bundles. Add source/RDF/package download and history UI.

Begin with an ArchiMate fixture and a TriG fixture, then qualify every RDF syntax in this milestone. Prove managed and external-live dataset registry contracts. Source-to-storage mapping comes from manifests; neither MCP nor viewers guess graph IRIs. Prove external snapshot acquisition without claiming atomicity that its provider does not offer.

**Exit:** a user imports XML or already-converted RDF, sees progress/quality, inspects an immutable dataset revision and downloads its source/canonical package. A crash after RDF commit but before SQL publication recovers without duplicate publication. An older import cannot replace a newer publication. Native/default graphs, literal types and triple terms retain their intended meaning.

**Requirements:** ING-02, ING-05–ING-08; CON-06–CON-07; DAT-01–DAT-09; OPS-02–OPS-03.

## 3 All source formats and integrations

**Local progress, 15 October 2026:** Vue upload/history, backend format discovery and ArchiMate/BPMN/PlantUML converter profiles now work through RDF4J, with offline validation, original/RDF/report downloads and isolated browser/API checks. BPMN/PlantUML disclose converter-subset coverage. This does not complete durable hosted publication, connector support or the other input families below.

**Implement:** finish adapters for BPMN, PlantUML, Structurizr, Backstage and LeanIX; add bundle upload and type/option/mapping UX. Wrap existing LeanIX and Backstage pull tools. Add configured Git and HTTPS sources, connection tests, schema/path selection, secret references, schedules, coalescing, partial-failure policy, source snapshots and refresh history.

Keep acquisition and conversion independently retryable. Store resolved Git commits, remote object hashes and selected LeanIX schema/mapping. An unavailable or partial source never silently becomes an empty replacement model. Current Backstage acquisition uses GitLab; other vendor/API connectors require their own adapters.

**Exit:** every input/integration row in the inventory has a platform journey, negative fixtures and a retained provenance record. Run manual and scheduled refresh, disable/re-enable, rotate a credential and retry conversion from a retained snapshot. Unsupported native Archi/DSL files show useful export instructions.

**Requirements:** ING-01–ING-08; CON-01–CON-07; DAT-03–DAT-05; OPS-03–OPS-04.

## 4 Catalog service and query workbench

**Implement:** common artifact/revision/dependency/test model, four catalog kinds, optimistic draft saves, publication/deprecation, platform packs and scoped user definitions. Implement [package import/export](catalog-contract.md), preview/conflict choices and native payload adapters. Add query gateway, typed result envelope, parsed read-only policy, parameters, capability gating, run history, limits and exports.

Seed the applicable APM query library with its profile requirements; do not automatically expose every template to MCP. Implement SELECT/ASK/CONSTRUCT and scoped DESCRIBE. Generic RDF remains queryable without claiming Linked.Archi-specific capabilities. Complete query editor and catalog browsing/authoring UI.

**Exit:** author a query, test it, publish it, export/import it in a second authorized workspace and rerun against a selected revision. Changing a draft does not affect prior results. Cross-scope GRAPH/FROM/SERVICE/DESCRIBE attempts, parameter injection and unsafe packages are rejected. Timeouts and truncation remain visible.

**Requirements:** CAT-01–CAT-07; QRY-01–QRY-06; DAT-04/DAT-07; OPS-08–OPS-09.

## 5 Visualizations and generated outputs

**Implement:** resource catalog/detail, relationship graph, capability hierarchy/overlays, table/matrix and supported imported diagram rendering in independent Vue modules. Use generic generator result/configuration adapters and qualified la-gram read-only geometry where useful; the Navigator is not the implementation baseline. Persist editable layout/filter/style/query-binding definitions through the shared catalog.

**Initial frontend progress:** dataset-first Vue workspace; three capability-map layouts with D3 treemaps; interactive Cytoscape relationship graph with dragging, pan/zoom, four layouts, filters, directed neighbourhoods and shortest paths; section reports; local capability-definition editing/import/export/save; SVG/PNG/HTML exports; prototype and generator-result adapters are implemented in `ui/`. The portal uses Linked.Archi brand tokens. Graph layout/filter state is currently ephemeral and traversal uses the loaded projection. The [UI-01–UI-11 sequence](ui-modules.md#implementation-sequence) separates this runnable slice from remaining authenticated APIs, shared catalogs, persisted graph definitions, additional layouts, generator jobs and model editing. No private reference data or implementation code was copied into the modules.

Add registered adapters for capability-map and deliverable generation plus useful rdf2docs output. Replace unsafe parameter substitution and direct credential-bearing backend access. Provide SVG/PNG, CSV and sandboxed HTML/document exports with provenance. Keep original diagram layout distinct from generated layout.

**Exit:** edit, save, reopen, export/import and run a visualization definition with pinned query dependencies. At least one imported diagram, capability overlay, matrix and deliverable fixture render correctly. No view action changes semantic source graphs. Hostile labels/HTML/SVG and oversized outputs are controlled; keyboard users can access equivalent element information.

**Requirements:** VIS-01–VIS-06; CAT-01–CAT-07; QRY-04–QRY-06; OPS-03/OPS-09.

## 6 Validation and derivation workbenches

**Implement:** SHACL source editor, tests, supported-feature preflight, on-import/on-demand runs, scope/inference choice, target-coverage reporting, findings browser and RDF/JSON/CSV report exports. Add advisory/blocking policy pinned to a rule revision.

Implement the qualified CONSTRUCT/SHACL-rule executor from M0 with explicit targets, ordering, bounded iteration, blank-node/duplicate policy and lineage. Add rule editor/test/preview, validation of derived outputs, publication into separate graphs, dataset inclusion toggle and dependency invalidation. Adapt ArchiMate and TIME packs; preserve draft/valid/potential semantics from source assets.

**Exit:** each rule kind can be edited, tested, imported/exported and executed with known positive/negative fixtures. Namespace mismatch reports no target coverage; unsupported features and execution errors do not report conformance. Derivation does not alter source graphs, terminates predictably and becomes stale when its source revision changes. A saved report is distinguishable from fresh validation.

**Requirements:** VAL-01–VAL-05; DER-01–DER-05; CAT-01–CAT-07; OPS-02–OPS-03.

## 7 Platform MCP integration

**Implement:** add platform registry/query-gateway mode to the existing MCP service, preserving standalone mode. Resolve authorized datasets, profiles and graph manifests from the platform. Implement authenticated delegation, per-request grant checks, revision-bound verification and approved catalog exposure. Finish typed triple-term result handling or explicit feature gating for tools that cannot consume it.

Retain the existing seven read-only tools and add catalog-backed analyses through reviewed parameter/result contracts. Add per-tenant endpoint/setup screens and credential lifecycle visibility. Qualify the chosen issuer and actual IDE, Copilot Studio and Amazon Quick client configurations.

**Exit:** import a model once and access the same dataset revision from UI query, visualization and MCP without editing MCP configuration. Revoke access and publish a new revision; observe correct authorization/evidence/cache behavior. Capture successful useful queries and cross-tenant denial from each requested client family. No platform/MCP write tool exists in V1.

**Requirements:** MCP-01–MCP-06; TEN-04/TEN-07; CAT-06–CAT-07; QRY-03/QRY-06.

## 8 Deployment qualification and V1 pilot

**Implement:** reproducible internal, DigitalOcean and AWS profiles, pinned images and migrations, secret injection, private network paths, storage mounts, TLS and identity callbacks. Extend the existing narrow DO plan and reuse MCP deployment assets only where applicable; they do not provision the whole platform. Complete monitoring, quotas, retention, audit, backup/restore and operator documentation.

Run representative load/capacity tests and record measured limits instead of inheriting prototype caps as release promises. Test outages, cancelled jobs, stale worker publication, ambiguous RDF commits, failed object uploads and partial connector refresh. Restore coordinated SQL/RDF/artifact/catalog state into an isolated environment and verify access and deletion tombstones. Rehearse application rollback and RDF4J upgrade recovery.

**Exit:** complete the V1 acceptance journey below on an authenticated staging installation; execute deployment smoke/restore checks on each supported hosting profile before advertising support. Publish known limitations, actual configuration/image digests, operational ownership and measured recovery/capacity. An image build or infrastructure syntax check is not a deployment result.

**Requirements:** OPS-01–OPS-09 and regression coverage for every V1 requirement.

## V1 acceptance journey

1. Tenant administrators create two isolated tenants/workspaces and grant viewer, analyst, editor and curator roles.
2. Import a fixture from every supported converter family and each RDF syntax; configure LeanIX, Backstage, Git, HTTPS and SPARQL source modes. Qualify real external connectors using approved accounts before pilot sign-off.
3. Refresh one source on a schedule, interrupt a worker and recover. Verify history, exact graph bindings, source commit/hash and preservation of the last good publication.
4. Create/edit/test/publish one query, visualization, validation and derivation; export the complete dependency package and import it into another authorized workspace with explicit binding/conflict choices.
5. Run each artifact against a pinned dataset. Inspect a graph, capability map, table/matrix and supported original diagram; export editable definitions and rendered/results artifacts separately.
6. Find a validation violation, demonstrate no-target coverage, derive new facts with lineage and prove source graphs are unchanged. Publish an updated source and show stale derived output.
7. Ask the same known architecture question through the workbench and each MCP client family; compare data revision/evidence. Verify tenant/workspace denial and credential revocation.
8. Restore from backup, verify definitions/datasets/history/access, and demonstrate rollback and bounded behavior under load.

**V1 is complete only when all required rows have evidence.** Intermediate demo milestones do not waive additional formats, catalogs, derivation or hosting requirements.

## First implementation backlog

These are concrete local work packages. Owner is a responsibility, not an assigned person; no external issues or repositories have been created by this plan.

| Ticket | Work and deliverable | Depends on | Owner | Done when |
| --- | --- | --- | --- | --- |
| P01 | Establish independent platform Git/build boundary and adapter revision lock; root `LICENSE` and `NOTICE` (Apache-2.0, [PD-04](decisions.md#pd-04)) | This baseline | Platform | Fresh checkout builds without relying on mutable sibling `build/` output; prototype remains runnable |
| P02 | Commit input/RDF/profile/rule compatibility fixtures and report | P01 | Semantic/backend | Known counts/identities, unsupported features and lossless paths are executable assertions |
| P03 | Qualify derivation engine and typed RDF 1.2 result contract | P02 | Semantic/backend | Selected packs and MCP/render projections have passing/explicitly gated fixtures |
| P04 | Commit OpenAPI and manifest/package/run JSON Schemas | P02–P03 | Platform | Example packages and API fixtures validate; native adapters have a documented mapping |
| P05 | Add API/worker structure, PostgreSQL migrations, object storage and Compose | P01/P04 | Backend/operations | Services restart with retained metadata/artifacts and health/readiness separation |
| P06 | Add tenant/workspace identity, sessions, roles and admin shell | P05 | Backend/frontend | Two-tenant and intra-tenant workspace boundary tests pass |
| P07 | Implement leased jobs, fencing and idempotent publication | P05–P06 | Backend | Crash/duplicate/lost-ack tests preserve the last verified pointer |
| P08 | Implement manifests, RDF4J service isolation and canonical RDF loader | P02/P06–P07 | Backend | XML + all RDF syntax fixtures round-trip with exact scope |
| P09 | Port XML import/history/download UI onto hosted APIs | P08 | Frontend/backend | Authenticated first slice works without developer tools |
| P10 | Add remaining converter adapters and bounded bundles | P02/P09 | Integration | All six converter families pass platform acceptance |
| P11 | Add connector management, secrets, Git/HTTPS/LeanIX/Backstage acquisition and schedules | P07/P10 | Integration/frontend | Manual/scheduled refresh and partial-failure/rotation journeys pass |
| P12 | Add external live/snapshot SPARQL datasets | P08 | Backend | Read scope and acquisition consistency limits are tested/displayed |
| P13 | Build artifact/revision service and package preview/import/export | P04/P06/P08 | Backend/frontend | Four kinds round-trip with dependencies and conflicts |
| P14 | Build scoped query gateway/workbench and seed APM catalog | P03/P08/P13 | Semantic/frontend | Typed results and adversarial scope tests pass |
| P15 | Build visualization editors, reusable views and generator exports | P13–P14 | Frontend/integration | Six visualization requirements pass, with no source mutation |
| P16 | Build SHACL/derivation editors, runners, reports and derived publication | P03/P07/P13–P14 | Semantic/frontend | Coverage, provenance, source immutability and termination tests pass |
| P17 | Add platform MCP registry/delegation and exposure administration | P06/P08/P13–P14 | MCP/backend | Same publication and grants govern UI/API/MCP |
| P18 | Qualify real clients and identity provider | P17 | Integration | IDE, Copilot Studio and Amazon Quick evidence is recorded |
| P19 | Complete internal/DO/AWS packaging, coordinated recovery and observability | P05 onward | Operations | Actual target smoke/restore/rollback journeys pass |
| P20 | Execute full V1 pilot matrix, capacity measurements and user guides | P10–P19 | Whole team | Every V1 requirement links to evidence and unresolved defects are dispositioned |

### Editing track backlog

The workspace's tickets (W) are detailed, with their requirements and checklists, in the workspace repository's `.agents/specs/workspace/plan.md` and `tasks.md`. A change to one plan is made to the other.

Prefixes name where the work happens:

| Prefix | Where |
| --- | --- |
| K | kernel repository |
| L | la-gram |
| S | `linked-archi-meta` |
| W | workspace repository |
| F | this repository's API |
| R | this repository's renderers |
| A | `metamodel-studio`, the authoring engine ([PD-16](decisions.md#pd-16)); detailed in its `.agents/specs/studio/plan.md` |

| Ticket | Work and deliverable | Depends on | Owner | Done when |
| --- | --- | --- | --- | --- |
| E01 | Settle the Proposed decisions PD-04, PD-06, PD-08, PD-09, PD-11, PD-12 and PD-15 | This revision | Platform | **Mostly done, 2026-11-20:** all but PD-15 accepted; PD-15 to settle by R01 |
| K01 | Verify kernel ancestry, tests, dependency pins and fresh packed installs | PD-04, PD-14 | Kernel | Verified 2026-11-26 on `7f17a3a` |
| K02a | Host-neutral assets, workers, software/build identity, checkpoint storage; full-model session/export and shape-to-form contracts with W02/W04 | K01 | Kernel/frontend | Vite browser/CSP integration passes; actual tool identity, isolated storage and API tests |
| K02b | Freeze/release API exercised by W03/W04/L01; shared conformance runner/fixtures | W03, W04, L01 | Kernel/semantic | Same package/assets pass kernel and both app suites; clean consumer installs. Studio additions/Kotlin qualification follow |
| L01 | Complete la-gram kernel migration; remove duplicate modules/assets after equivalence checks | K01, compatible K02a | la-gram | Done 2026-11-27. Web, desktop, CLI and browser checks pass on the shared kernel `0.1.5`. Required for E1/A and L02. |
| S01 | Standard SHACL sections, field names and order in the default shapes, as terms the Studio can author; shared fixtures; refill the mocks' content, keeping their layout | PD-09, PD-16, PD-17 | Semantic/frontend | ArchiMate 4.0 forms and positive/negative fixtures, 3.2 compatibility and extension coverage; pins/normalization/findings documented |
| A1 | Align the studio with core 0.6.0, core-vis and the kernel; check what the kernel reads from its output | — | Studio | **Done, 2026-11-21:** the kernel and la-gram read every shape, line, line end and proposal order a generated set gives, and la-gram draws them |
| A2 | The studio's engine as a TypeScript package, its importer and checks on the kernel; the kernel calls it makes, listed for K02 | A1, PD-16 | Studio | The studio's tests and its kernel checks pass on the package |
| A3 | Extension projects: pinned base metamodel, only additions generated. This is how an organisation tailors its metamodel | A2 | Studio | An extension adding a type/field to ArchiMate 4.0 loads in both tools; base assets unchanged; it is the extension case in E1/A's acceptance |
| A4 | What the workspace's forms need from a metamodel: property groups, field order and names, ontology and taxonomy labels, link and nested fields | A3, S01 | Studio/semantic | The workspace's fact sheet shows the sections and fields as authored |
| W01 | Verify existing embeddable shell/host contract and lockfile; fix boundary-test setup | PD-04, PD-13 | Frontend | Build, 41 unit tests, 11 host checks and the dev mount passed 2026-11-25. CI remains to be checked |
| W02 | Kernel-backed local source, full RDF snapshot/save, real ArchiMate demo, search/summary and benchmark | W01, K01, K02a browser/session subset, S01 fixtures | Frontend | Canonical no-edit two-tool round trip; unshown data preserved; formats qualified and benchmark recorded |
| W03 | Inventory, facets/grid/columns, inline/bulk edit, saved views and export | W02; K02a forms for editors | Frontend | Reference-SPARQL equivalence, performance/accessibility; optional profile fields only |
| W04 | Element page, shape-driven fields, relationships, draft/review/undo/recovery and validation | W02, S01 forms, K02a form API | Frontend | Two-tool editing matrix; no loss on source/config/reload; E1/A also requires L01/K02b |
| F01 | Thin foundation: Spring Boot API, PostgreSQL, OIDC test issuer, workspaces, roles, audit | P01, P04 | Backend | 1a exit |
| F02 | Model registry, versions, four output graph roles including provenance, loader/export and versioned manifest schema | F01, PD-06, PD-07, PD-18 | Backend | 2a exit including canonical ArchiMate/geometry/provenance round trip |
| F03 | Change-set API: validation/review/publication/conflicts; explicit model-provenance trust policy separate from audit | F02, PD-08, PD-11, PD-18 | Backend | API contract passes; full E2/B waits for F04 |
| W05 | Platform source, base revisions, review/conflicts/history, refresh and pinned workspace hosting | W04, Phase C package qualification and F02–F03; E1/A and F04 for B exit | Frontend/backend | Workspace and la-gram edit/reload one versioned ArchiMate model; conflicts block overwrite |
| F04 | Git binding through la-gram-git to the same model/version identity | F03, L01, PD-12 | Backend/la-gram | API/Git edits merge; conflicting edits require resolution; mandatory for E2/B |
| R01 | Publish the shared view renderers as versioned packages | PD-04, PD-15 | Frontend | The six are on npm since 2026-12-06, the registry's copies the qualified archives byte for byte. The Portal uses all six, the static explorer uses the graph core, engine and contracts, and the workspace installs the report renderer, capability map and contracts from npm. The release gate, registry installs and a Portal build on the released packages, closed on 2026-12-06. |
| L02 | la-gram's preview and staged browser editor | L01 | la-gram | The read-only preview renders a saved diagram in the workspace's plain HTML host on the shared kernel. The staged workbench opens the selected view with its own history and returns the edited RDF. |
| W06 | View creation from Inventory and Reports, saved diagram previews and staged editing in la-gram | W04 for creation, L02 for the canvas, W05 for hosted saves | Local views open in la-gram with their geometry and membership. The workspace draws saved diagrams from the same RDF and shares the viewport controls with rdf2docs. Apply & close adds one undoable edit to the workspace draft. |
| W07 | Metamodel-driven reports/questions, result links and export, and reviewed spreadsheet import | W04 for local import, R01 for visual reports, W05 for server publication | Frontend/semantic | Pinned model/assets, linked local result tables with CSV export, metamodel-specific query results and identity-preserving imports |
| F05 | Metamodel administration: storing, versioning and serving the asset sets the authoring engine generates ([PD-16](decisions.md#pd-16)); screens in the workspace (its W08) | S01, F03, W05, A3 | Semantic/backend/frontend | A new field appears in both tools after reload |
| F06 | Authorized rooms, collaboration features, MCP proposals; the workspace's part is its W09 | F04, W05, P17 | Backend/MCP | E4 exit |

### Next editing-track work

1. **GitHub source migration complete.** The [GitHub migration checklist](#github-migration) records the
   import commits and CI. The tests use the published package baseline and carry forward the W05 evidence.
2. **Local F04 qualified on Git and RDF4J.** The HTTP and browser runs exercise outbound Git publication,
   independent branch review, merge, reload and repeat delivery on the released pins.
3. **Qualify hosted E2/B.** Local evidence covers F02 canonical import/export, the F03 OIDC editing API
   and publication recovery, and the signed-in Workspace flow with scoped opening and conflict resolution.
   The published Workspace archive passed pinned delivery and the local two-tool round trip on both stores.
   Qualify the SSH binding on the intended forge with authenticated working refs and service-only publication
   refs, then repeat the two-tool scenario on that forge with deployed sign-in and la-gram's native connection.
   Use the existing [E2 exit](#e2-server-editing-contract).
4. **Complete hosted Phase C.** W05/F05 supply hosted diagram saves, shared reports, reviewed import
   publication and versioned Studio asset serving. Exercise an authored extension in both tools and
   preserve the workspace-first delivery order for follow-up Studio work.
5. **Run the W03 scroll check after server work.** Qualify the 10,000-element 60 fps target on the
   released workspace stack before closing the remaining local A check. Native spoken feedback
   stays in the accessibility backlog. F06/W09 live collaboration follows the hosted editing gate.

P05–P09 continue on the code F01 and F02 establish.
The server checks can run before W03. The E2/B milestone retains its prerequisite of E1/A.

## Requirement coverage map

| Requirement family | Primary milestone | Supporting evidence |
| --- | --- | --- |
| TEN-01–TEN-07 | M1 | M7 client access/revocation; M8 deployment |
| ING-01–ING-08 | M2–M3 | M0 fixtures; M8 capacity/recovery |
| CON-01–CON-07 | M2–M3 | M8 real-source qualification |
| DAT-01–DAT-09 | M2 | M4 composition/query tests; M8 restore |
| CAT-01–CAT-07 | M4 | M5–M7 native editors/exposure |
| QRY-01–QRY-06 | M4 | M7 shared execution boundary |
| VIS-01–VIS-06 | M5 | M8 browser/export acceptance |
| VAL-01–VAL-05 | M6 | M0 engine proof; M2 import hook |
| DER-01–DER-05 | M6 | M0 rules/termination proof |
| MCP-01–MCP-06 | M7 | M8 cloud/client regression |
| OPS-01–OPS-09 | M1 onward; M8 exit | Recovery, scope, packages, browsers, load and provider-specific evidence |
| MOD-01–MOD-07 | E2–E4 | MOD-01–MOD-04 and MOD-07 in E2–E3; MOD-05–MOD-06 in E4; 1a/2a foundation; workspace and kernel repositories |

## V2 Model modification

The [editing track](#editing-track) delivers V2 and no longer waits for V1 acceptance ([PD-10](decisions.md#pd-10)). It keeps the order first planned here: the editing contract and source ownership before any save (E2); la-gram as the first modeller (E2–E3); forms, spreadsheet imports and agent proposals on the same contract (E1–E4); collaboration last (E4). Local editor history is not the platform audit trail.

**Exit:** two editors and an incoming source refresh produce an understandable review/merge outcome; approved changes create a new immutable version with source/rule/actor lineage. Rejected or conflicting changes cannot overwrite the published model. Covers MOD-01–MOD-07.

## Decisions and inputs

The defaults below allow implementation to proceed; real environment values are needed only at the listed gate. The reasons behind the architecture and scope decisions are in the [decision register](decisions.md).

| Decision/input | Working baseline | Needed by |
| --- | --- | --- |
| Project boundary and UI | Independent platform project built on the existing repository ([PD-01](decisions.md#pd-01)); JVM API/worker on Spring Boot; `ui/apps/portal` for imports and exploration, with renderers published as packages ([PD-15](decisions.md#pd-15)). The EA workspace is a separate, embeddable app in its own repository ([PD-13](decisions.md#pd-13)) | P01 and W01; initial UI slice implemented |
| Phase-two scope and licence | EA workspace with LeanIX-style screens on the chosen Linked.Archi metamodel, ArchiMate 4.0 by default, tailored in the Metamodel Studio, interoperable with la-gram ([PD-02](decisions.md#pd-02), [PD-16](decisions.md#pd-16), [PD-17](decisions.md#pd-17)); clean room ([PD-03](decisions.md#pd-03)); Apache-2.0 for every repository ([PD-04](decisions.md#pd-04)) | Scope revised 2026-11-24; licence accepted 2026-11-20 |
| Shared model logic | `@linked.archi/kernel` in its own repository, la-gram migrating in its own task ([PD-14](decisions.md#pd-14)); IRIs in the DD-41 layout ([PD-07](decisions.md#pd-07)) | K01; IRI checklist before F02 |
| Metamodel authoring | One engine, from the Metamodel Studio, for the studio, the workspace's Administration (W08) and F05; the platform stores and serves the asset sets it generates ([PD-16](decisions.md#pd-16)) | Proposed; before F05 and W08 |
| Editing contract | Change sets ([PD-08](decisions.md#pd-08)); logical graph roles in manifests ([PD-06](decisions.md#pd-06)); per-workspace and graph-scope authorization ([PD-11](decisions.md#pd-11)); Git first for la-gram ([PD-12](decisions.md#pd-12)); editor role and review policy in TEN-03 | Accepted 2026-11-20; schemas in M0, implemented in F03–F04 |
| Managed backend | RDF4J, repository per tenant; dedicated instance option; qualified generic read adapter | P04/P08 |
| Rule runtime | Qualified CONSTRUCT plus required SHACL SPARQL-rule subset; choose engine from the M0 proof | P03, before implementing P16 |
| Source/model namespace | Stable source/model identity; configurable approved semantic base; physical graphs from manifests | P04/P08 |
| Identity provider | OIDC with explicit `(issuer, subject)` memberships; synthetic test issuer for development | P06 for tests; real issuer by P18 |
| Pilot model sources | Approved fixtures first; real repository IDs/paths or endpoint+exact graph IRIs through connector configuration | P11/P12 real-source acceptance |
| Tenant connectivity | Explicit destination/network policy and secret references | P11/P12 |
| Cloud accounts, regions, domains, budget | Internal Compose first; DO and AWS profiles in the same release | P19 staging provisioning |
| Workload and recovery objectives | Measure representative models, concurrency and restore duration; agree retention, RPO/RTO and operational owner | P19/P20 |
| V2 source ownership | Edited models platform-owned; imported sources read-only or overlay, decided per source | F03, before the first server save |

Repository/endpoint credentials belong in configured secret storage. Exact graph IRIs are discovered and verified through an authorized connection and saved as dataset bindings, rather than guessed from the base namespace or embedded into UI code.
