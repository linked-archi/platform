# Platform requirements

Baseline: **14 October 2026**. V1 is a shared architecture knowledge platform: acquire existing models or RDF, publish controlled datasets, and use them through queries, visualizations, validation, derivation and MCP. V2 adds modification of the underlying model through modellers and other input mechanisms.

This is the implementation baseline for the expanded scope, not a statement that these features already exist. See the [capability inventory](capability-inventory.md) for current status, [architecture](architecture.md) for the proposed design, and [plan](plan.md) for delivery order. All V1 rows below are release requirements; intermediate milestones are usable slices, not substitutes for the complete V1. Since 20 November 2026 the phase-two rows are delivered by an editing track that runs beside V1 on a thin foundation ([plan](plan.md#editing-track), [PD-10](decisions.md#pd-10)); the requirements and their acceptance evidence are unchanged.

## Product boundaries

| Area | V1 | V2 |
| --- | --- | --- |
| Data acquisition | File/bundle upload, configured integrations, scheduled refresh, existing RDF load and live SPARQL registration | Additional input mechanisms can submit proposed model changes |
| Model state | Immutable acquired versions and explicitly composed dataset revisions | Editable drafts, semantic changes, review, conflict resolution and publication |
| Queries and visualizations | Author, edit, test, version, publish, run, import/export definitions; export results and rendered views | Modeller-backed changes to semantic/view-model content |
| Validation and derivation | Author, edit, test, version, publish, run, import/export definitions and reports/derived RDF | Validate proposed edits; review and promote generated changes into asserted model state |
| Diagram changes | Save layout, filters, colors and presentation settings in a visualization definition | Create/delete/rename elements, edit relationships/properties, change semantic view membership |
| AI | Read-only MCP using approved, bounded analyses | Proposed write tools with explicit change sets and authorization |

Derivations in V1 may generate new RDF, but outputs are separate immutable derived graphs with lineage. They do not overwrite imported/asserted graphs. Importing an updated external model is a new acquired version, not interactive model editing.

## Core concepts

| Concept | Meaning |
| --- | --- |
| Tenant | Organization/security and configuration boundary |
| Workspace | Membership-controlled project area within a tenant |
| Source / integration | Where data comes from, its configuration, selected content and credential reference |
| Model | Stable logical identity for one architecture model; a source may produce several models |
| Model version | Immutable acquired/converted content, source artifacts, semantic bundle and provenance |
| Dataset / dataset revision | Named query context binding exact model versions, graph roles, optional derived outputs and semantic assets; a live endpoint binding is explicitly identified as live |
| Catalog artifact / revision | Reusable query, visualization, validation or derivation definition and its immutable published revision |
| Run | Execution against an authorized dataset revision with pinned artifact/engine versions, status and retained outputs |
| Semantic bundle | Pinned metamodel, ontology, taxonomy, shapes, viewpoint and notation assets with hashes/license metadata |

## Access and administration

| ID | Requirement | Acceptance evidence |
| --- | --- | --- |
| TEN-01 | Support multiple tenants and multiple workspaces per tenant; every protected object belongs to an explicit scope | Two-tenant/two-workspace tests cover lists, guessed IDs, jobs, downloads, queries, catalog items and MCP |
| TEN-02 | Support OIDC user login, logout and expiring sessions; configure an issuer per tenant or a shared issuer with explicit memberships | Wrong issuer/audience, expired session, CSRF, revoked membership and tenant switching are tested |
| TEN-03 | Provide tenant administrator and workspace viewer, analyst, editor, curator and administrator permissions; editors draft and submit change sets, curators review and publish them under the workspace's review policy (four eyes by default, or self-publish) ([PD-11](decisions.md#pd-11)); machine principals receive explicit grants | Role matrix is enforced server-side; UI hiding alone never grants protection; an editor cannot publish, and under four eyes no curator publishes their own change |
| TEN-04 | Manage users/memberships and machine credentials, including issue, rotate, revoke and last-used/audit information | Revoked access is denied on the next authorized operation; issued credential material is not returned by ordinary reads |
| TEN-05 | Provide a simple internal deployment with one preconfigured tenant and local storage, plus authenticated shared deployment | One documented command starts internal mode; anonymous mode is loopback-only; network sharing uses authentication |
| TEN-06 | Provide tenant settings, quotas, source/backend configuration and a separate platform-operator administration surface | Tenant admins cannot change other tenants, global operators or infrastructure credentials |
| TEN-07 | Use stable tenant UI/API/MCP routes and authorize the tenant in the route against the principal | Tenant 1 credentials fail at Tenant 2 URLs; proxy headers and caller-supplied tenant claims cannot bypass checks |

## Sources, integrations and conversion

| ID | Requirement | Acceptance evidence |
| --- | --- | --- |
| ING-01 | Accept all six converter families: ArchiMate Exchange XML, BPMN XML, supported PlantUML, Structurizr JSON, Backstage YAML and LeanIX exports | Each row of the [input matrix](capability-inventory.md#input-support-baseline) passes an end-to-end fixture; UI advertises exact subsets |
| ING-02 | Accept TriG, Turtle, N-Quads, N-Triples, RDF/XML and JSON-LD without running a notation converter | Default/named graphs, datatypes, lexical forms, language/direction tags, blank nodes and supported triple terms survive the canonical round trip |
| ING-03 | Support multi-file source bundles with an entry manifest, mapping/index files and explicit model identity | Valid bundles work; path traversal, symlinks, archive bombs, duplicate paths and unresolved files fail before execution |
| ING-04 | Detect likely input type and let users select the correct adapter/settings; reject unsupported native formats clearly | `.archimate` and Structurizr `.dsl` explain the required upstream export; ambiguous XML/JSON does not silently select a converter |
| ING-05 | Configure model ID, base namespace, notation/mapping, semantic bundle and supported converter options through typed fields | Repeat import retains semantic identity; option changes and mapping losses appear in provenance; no arbitrary shell arguments |
| ING-06 | Run pinned converter builds asynchronously with bounded CPU, memory, disk, duration and output | Timeout/crash/nonzero exit produce an actionable stage/error; partial outputs never become the current published version |
| ING-07 | Retain original inputs, canonical RDF, diagnostics, conversion settings and source/converter/bundle hashes | A downloaded publication can be traced to its exact inputs and execution versions |
| ING-08 | Show progress, per-stage status, retry/cancel and import history; support deduplication/idempotency | Duplicate submissions and stale workers cannot publish twice or replace a newer requested version |
| CON-01 | Provide a connector registry and setup UI with test connection, selected content, credentials, status, enable/disable and manual sync | Invalid connectivity/permissions are distinguished from a valid empty source |
| CON-02 | Integrate LeanIX acquisition and Backstage GitLab descriptor pull before conversion | Source snapshots and resolved commits/schema selections are retained; source-specific partial failures remain visible |
| CON-03 | Support configured Git revision/path acquisition and HTTPS RDF document acquisition | Resolve commit/content hashes; enforce host/redirect/size policy; credentials never enter artifact packages or logs |
| CON-04 | Support manual and scheduled refresh with timezone, overlap policy, retries/backoff and last-success/next-run visibility | A missed schedule or outage is visible; duplicate triggers coalesce; partial acquisition cannot silently delete prior content |
| CON-05 | Keep acquisition separate from conversion and allow reprocessing a retained snapshot with a new adapter/bundle version | Converter failure does not require another external fetch; a new run retains the old source revision |
| CON-06 | Register an existing SPARQL endpoint in live mode or snapshot mode with exact permitted graphs and read-only credentials | Both modes answer known queries; forbidden graphs are inaccessible; remote source data is never updated |
| CON-07 | Treat remote connectivity as a configured tenant integration; protect network access and credential handling | Metadata/link-local destinations and unapproved redirects are denied; intentionally private endpoints require operator-configured network policy |

## Dataset registry and publication

| ID | Requirement | Acceptance evidence |
| --- | --- | --- |
| DAT-01 | Keep stable models and immutable versions; publish a current-version pointer only after storage verification | Failed imports leave the previous version usable; a run against a historical revision is repeatable |
| DAT-02 | Persist original-to-storage graph bindings and graph roles, including default and blank-node graph handling | Consumers resolve manifest bindings without guessing names; canonical export restores the logical dataset |
| DAT-03 | Compose datasets from explicitly selected versioned sources, semantic assets and optional derived outputs | Composition shows all constituents; overlaps/colliding identifiers require a declared policy; no automatic identity merging |
| DAT-04 | Register RDF without Linked.Archi conventions and describe available capabilities through a profile | Generic browsing/querying works; notation-specific analysis explains missing roles instead of presenting misleading empty findings |
| DAT-05 | Expose provenance, named graph inventory, counts, quality, freshness and storage mode | Live endpoints show observed time/consistency limitations; immutable snapshots show revision and checksum |
| DAT-06 | Retain managed datasets independently of source availability and support authorized deletion/retention | Deleted/private versions disappear from UI/API/MCP and caches; orphan graphs/artifacts are collected without deleting shared dependencies |
| DAT-07 | Use RDF4J for managed storage initially; support backend capability discovery and read-only generic SPARQL adapters | Backend tests cover dataset scope, RDF terms, timeout/error behavior; unsupported writes/formats are rejected explicitly |
| DAT-08 | Export original source, lossless canonical RDF and a portable dataset package containing manifests and provenance | Export/import into a fresh workspace preserves model identity and graph roles while allocating new storage bindings |
| DAT-09 | Treat semantic assets as dynamic source-managed content with manual/scheduled refresh and immutable per-run revisions | New runs capture the refreshed bundle; incomplete refresh preserves the last complete bundle; historical results retain exact inputs; affected definitions/results expose freshness and explicit revalidation/retest paths |

## Shared catalogs and portability

| ID | Requirement | Acceptance evidence |
| --- | --- | --- |
| CAT-01 | Provide catalogs for queries, visualizations, validation rule sets and derivation rule sets using one versioned artifact service | Each type supports discover, detail, create, clone, edit draft, test, publish, deprecate and delete when unreferenced |
| CAT-02 | Separate immutable published revisions from drafts; retain author, description, tags, license, change history and compatibility requirements | Editing a draft cannot change a prior run; conflicting concurrent saves are rejected with a recoverable conflict |
| CAT-03 | Provide platform-supplied read-only packs and tenant/workspace-owned artifacts | Users clone an upstream definition before changing it; upstream updates do not silently alter tenant revisions |
| CAT-04 | Import/export native definitions and portable bundles with dependencies, checksums and schema version | All four kinds round-trip; dry-run import reports missing dependencies and keep/fork/new-revision conflicts |
| CAT-05 | Keep secrets, live credentials, memberships and provider resource IDs out of portable bundles | Packages move between internal, DO and AWS deployments and require explicit local rebinding |
| CAT-06 | Bind exact artifact/profile/semantic-bundle revisions to execution and declare parameters/output schemas | Incompatible datasets are refused with a reason; dependency changes mark affected definitions for retest |
| CAT-07 | Distinguish saving/publishing a definition from enabling automatic execution or MCP exposure | Importing a package cannot schedule jobs, execute code, modify a source, or expose an analysis to agents |

## Query workbench

| ID | Requirement | Acceptance evidence |
| --- | --- | --- |
| QRY-01 | Provide a SPARQL editor for SELECT, ASK, CONSTRUCT and DESCRIBE with prefixes, syntax feedback and dataset/version selection | All four forms run within authorized graph scope; SPARQL Update is rejected in V1 |
| QRY-02 | Search/run catalog queries with typed parameters and capability checks; seed applicable APM templates | Quote/IRI injection fixtures cannot change query structure; missing roles/capabilities are explained |
| QRY-03 | Enforce parsed query policy, execution deadlines, row/triple/byte limits and per-tenant concurrency | FROM/FROM NAMED, GRAPH, SERVICE and backend extensions cannot escape selected scope; timeout/truncation are explicit |
| QRY-04 | Display typed RDF results and link IRIs to element/provenance detail; support bounded paging where deterministic | Datatype/language/direction/triple terms are preserved; blank-node labels are not treated as stable cross-run identifiers |
| QRY-05 | Export query text, tabular results and graph results in suitable formats | `.rq`, SPARQL result JSON and CSV are available; graph results use RDF; CSV and lossy RDF exports explain lost type/context information |
| QRY-06 | Record run identity, dataset/definition hashes, parameters subject to data policy, time, row counts and limits | A saved result is distinguishable from a fresh run; private content is absent from ordinary operational logs |

## Visualization workbench

| ID | Requirement | Acceptance evidence |
| --- | --- | --- |
| VIS-01 | Provide resource/element catalog and detail, relationship graph, capability hierarchy/map, tabular/matrix views and rendering of supported imported diagrams | Seed fixtures cover disconnected entities, cycles, multiple parents, directed parallel edges, missing geometry and empty datasets |
| VIS-02 | Drive views from versioned queries plus typed bindings and renderer settings | A visualization declares required result columns and fails clearly when a query/schema is incompatible |
| VIS-03 | Edit presentation definitions: query binding, columns, filters, overlays, labels, layout and styles; save/reopen/import/export them | Reopening restores presentation; actions never mutate source model elements, relationships or semantic view membership |
| VIS-04 | Export definitions separately from rendered output; provide SVG/PNG for diagrams, CSV for tables and a bounded HTML/report export | Exports retain dataset/revision/query attribution; rendered HTML/SVG cannot execute untrusted source scripts |
| VIS-05 | Preserve semantic identity across all views and show evidence behind overlays/metrics | Selecting an element resolves the same IRI/version; absent metrics display unavailable rather than invented scores |
| VIS-06 | Support pinned deliverable templates and generator-backed document/visual outputs as catalog artifacts and jobs | At least one deliverable template and one capability overlay round-trip and render through the platform executor |

## Validation

| ID | Requirement | Acceptance evidence |
| --- | --- | --- |
| VAL-01 | Edit/import/export SHACL rule sets with explicit supported features, prefixes, semantic dependencies and test fixtures | Invalid or unsupported constraints fail capability preflight; they are never silently skipped |
| VAL-02 | Run validation at import and on demand against selected asserted/derived scopes and exact revisions | Scope and inference setting appear in the report; validating one tenant cannot inspect another |
| VAL-03 | Keep conforms, nonconforms, execution error, unsupported and no-target-coverage distinct | A mismatched namespace cannot produce an unqualified green result; timeout is not a model violation |
| VAL-04 | Browse severity, focus node, path, value, source shape and message; link to model detail and export standard reports | RDF report plus structured JSON/CSV summary and provenance can be downloaded within permission/size limits |
| VAL-05 | Configure advisory versus blocking publication policy per workspace/source using a pinned rule revision | Advisory findings can publish visibly; a blocking failure retains a quarantined version and preserves the last published version; execution errors never count as a pass |

## Derivation

| ID | Requirement | Acceptance evidence |
| --- | --- | --- |
| DER-01 | Edit/import/export rule sets; execute qualified SPARQL CONSTRUCT and the supported SHACL SPARQL-rule subset used by selected Linked.Archi packs | Named features/targets/order/conditions are tested; unsupported constructs fail before execution |
| DER-02 | Execute explicit ordered pipelines with bounded iteration, timeout and maximum generated statements | Cyclic/nonconverging and blank-node-generating rules terminate with an incomplete/error outcome, not a successful complete result |
| DER-03 | Write only to new derived graphs with source revision, rule/engine revision and run lineage | Source graphs remain byte/term equivalent; potential relationships remain distinct from asserted or certain findings |
| DER-04 | Preview outputs, validate them, publish a derived revision and choose whether a dataset includes it | Derived content is opt-in and separately removable; a changed input marks old output stale without rewriting it |
| DER-05 | Export/import derived RDF with provenance; preserve reproducibility and invalidation dependencies | Rerun on the same immutable inputs yields equivalent semantics under the declared rule policy; imported output is labeled as imported evidence |

## MCP and machine access

| ID | Requirement | Acceptance evidence |
| --- | --- | --- |
| MCP-01 | Expose shared Streamable HTTP MCP per tenant and discover only authorized datasets | Tenant route plus principal/membership checks protect tools, resources and metadata; internal configuration has an explicit default tenant |
| MCP-02 | Reuse existing read-only tools and expose explicitly approved query/analysis revisions | Catalog edits do not automatically change an exposed tool; arbitrary SPARQL and model writes are unavailable to agents in V1 |
| MCP-03 | Use the platform dataset registry, current authorization and graph manifests with profile verification | Membership/publication changes take effect without hand-editing MCP graph IRIs; stale or failed profile verification cannot masquerade as an empty answer |
| MCP-04 | Return typed evidence with dataset revision, graph scope, query/profile/artifact versions and truncation/freshness information | Triple-term fixtures produce a supported typed response or explicit capability refusal, without dropping facts |
| MCP-05 | Qualify at least one IDE client, Microsoft Copilot Studio and Amazon Quick against the chosen identity/deployment | Record actual login/query/expiry/revocation/cross-tenant results; a generic protocol test alone does not claim client compatibility |
| MCP-06 | Offer service access with explicit scopes, quotas and audit attribution; implement OAuth discovery for remote clients | API keys are used only where a client supports them; JWT audience/issuer/scope and service-principal revocation are verified |

## Operations and release quality

| ID | Requirement | Acceptance evidence |
| --- | --- | --- |
| OPS-01 | Ship reproducible internal Compose, DigitalOcean and AWS deployment profiles | The same pinned application release passes a documented smoke journey on each target; provider templates alone are insufficient |
| OPS-02 | Persist jobs with leases, fencing, cancellation, bounded retry and recovery across API/worker restarts | Worker death, duplicate messages and lost database/store acknowledgements cannot expose partial publications |
| OPS-03 | Store artifacts durably, isolate workers, protect secrets and constrain parser/renderer network access | XXE, remote include/context, unsafe template, filesystem escape and credential-leak fixtures are rejected |
| OPS-04 | Monitor readiness, queue age, connector freshness, execution errors, query latency, storage, quotas and backups | Operators can diagnose a failed run by correlation ID without reading private model content in logs |
| OPS-05 | Audit access changes, source/catalog revisions, execution, publication, deletion and operator actions | Audit records identify actor, scope, action, version and outcome and have an explicit retention/access policy |
| OPS-06 | Back up and restore PostgreSQL, artifacts, semantic/catalog bundles and RDF4J as a coordinated recovery point | Restore to an isolated environment, verify manifests and access rules, reapply deletion tombstones and demonstrate rollback |
| OPS-07 | Measure representative small/medium/large datasets and concurrent tenants before setting release limits/SLOs | Publish tested source/RDF sizes, graph counts, query/import/validation timings, peak memory and recovery time; prototype limits are not capacity claims |
| OPS-08 | Provide versioned API/schema contracts, migrations and compatibility tests for adapters and packages | Upgrade/rollback rehearsals preserve data; breaking changes receive an explicit migration path |
| OPS-09 | Provide usable keyboard navigation, labeled controls, empty/error states and accessible alternatives to graph-only information | Browser tests exercise import, workbenches, catalog authoring and administration, including narrow screens and hostile labels |

## Phase two model modification

These requirements are explicitly outside V1 delivery, but V1 identities, revisions and authorization must leave room for them.

| ID | Requirement | Acceptance evidence |
| --- | --- | --- |
| MOD-01 | Integrate la-gram or other modellers through a platform editing API with draft and publish semantics | Create/update/delete model entities and view content in a draft, validate, then publish an immutable model version |
| MOD-02 | Accept structured forms, batch files and agent-proposed change sets through the same mutation contract | Every mechanism receives the same authorization, identity, validation and audit behavior |
| MOD-03 | Provide optimistic concurrency, semantic diffs, review/approval, undo/revert and explicit merge conflicts | Concurrent changes cannot silently overwrite each other; reverting creates an auditable new revision |
| MOD-04 | Define source ownership and reconciliation for externally synchronized models | A scheduled refresh cannot erase approved platform edits; choose source-owned, platform-owned or explicit overlay/merge policy per model |
| MOD-05 | Add collaborative editing with tenant-authorized rooms, presence and recovery | A Yjs room cannot bypass platform access; room state and published RDF have a documented synchronization boundary |
| MOD-06 | Offer write-capable agent operations as proposals with scoped approval and change previews | An agent cannot mutate a published model using read-only MCP credentials; approved changes preserve provenance |
| MOD-07 | Qualify export back to source/modeller formats separately and disclose nonrepresentable content | Round-trip tests distinguish lossless formats from lossy projections; unsupported outbound synchronization is never implied |

## Explicit exclusions and open choices

V1 does not include automatic cross-source identity reconciliation, arbitrary executable plugins uploaded by users, native Archi/Structurizr DSL conversion, billing, unrestricted public sharing, bidirectional source synchronization or collaborative model editing. Adding another connector/backend is possible through an adapter but needs its own qualification; the word “integration” does not promise every vendor API.

Identity provider, actual deployment accounts/regions/domains, pilot repositories/graph IRIs, representative workload, retention and recovery objectives are deployment inputs. They do not block building the requirements-backed foundation with synthetic tenants and fixtures. The [decision register and first backlog](plan.md#decisions-and-inputs) show when each input is needed.
