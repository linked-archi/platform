# Platform architecture

Proposed implementation baseline, **14 October 2026**. Build a modular platform API and durable worker around existing converters, semantic assets, viewers and MCP. Keep RDF as the model authority, PostgreSQL as the application/authorization registry and object storage as the source of retained artifacts. This design implements the expanded [requirements](requirements.md); the [inventory](capability-inventory.md) distinguishes it from the local prototype.

## Runtime and ownership

Use one JVM backend codebase with API and worker entry points, plus the existing independently packaged TypeScript MCP service. Use Java 25, Kotlin and Gradle Kotlin DSL. The current local application, HTTP proof and rule qualification implementation are now Kotlin; Spring Boot remains the planned hosted framework. Existing Java/JUnit regression tests remain in the Gradle build. Use PostgreSQL with migrations/JDBC for metadata and a leased job queue, RDF4J Server/NativeStore for managed RDF, and filesystem/S3-compatible storage adapters for artifacts. Serve a new Vue 3/TypeScript portal and its API under one origin. The old React Navigator is no longer the portal baseline. The initial [Vue workspace](../ui/README.md) is implemented with independent capability-map, graph, report, contract and adapter packages. Use Cytoscape.js for graph exploration and D3 for custom visualizations; the portal uses the Linked.Archi brand palette. [UI module architecture](ui-modules.md) defines the package boundaries and remaining integration.

Keep converter CLIs as versioned subprocess contracts. Do not turn every converter into a network service. Add worker pools when measurements justify them; a broker, Kubernetes and separate microservices for every catalog type are unnecessary for the first release.

```mermaid
flowchart TB
    Browser[Portal and read-only viewers] --> Edge[HTTPS ingress]
    Agents[IDE / Copilot Studio / Amazon Quick] --> MCP[MCP service]
    IdP[OIDC identity provider] --> Edge
    IdP --> MCP
    Edge --> API[Platform API]
    MCP --> API
    API --> Auth[Identity and scope policy]
    API --> Registry[Sources / datasets / catalogs]
    API --> Query[Authorized query gateway]
    Registry --> SQL[(PostgreSQL and job queue)]
    Query --> RDF[(Private tenant RDF4J repositories)]
    Query --> Remote[Approved external SPARQL]
    SQL <--> Worker[Acquisition / conversion / execution workers]
    Worker --> RDF
    Worker <--> Objects[(Source / RDF / definition / result artifacts)]
    Registry <--> Objects
    Worker --> Sources[Configured Git / HTTPS / LeanIX / Backstage]
    Bundles[Versioned converters] --> Worker
    Semantic[Dynamic semantic source] --> Revision[Retained semantic revision per run]
    Revision --> Worker
```

| Module | Owns | Boundary |
| --- | --- | --- |
| Vue portal and view modules | Dataset workspace, navigation, catalog/editor UX; reusable capability, graph and report renderers | Renderers receive projections and emit semantic IRIs; HTTP/session/storage remain outside them. Synthetic examples contain no private model content |
| Identity and tenancy | Principal mapping, memberships, scoped roles, credential lifecycle, sessions | Source vendor identities are separate |
| Source registry | Connector configuration, secret references, schedules, acquisition checkpoints | Conversion remains in the existing converter projects |
| Dataset registry | Models/versions, graph manifests, compositions, publication and retention | No SQL copy of every RDF element/relationship |
| Catalog | Artifact drafts/revisions, dependencies, packaging, tests and exposure flags | No arbitrary user-uploaded executable plugins |
| Execution | Durable jobs, limits, lineage, reports, derived output and exports | No in-place mutation of asserted graphs in V1 |
| Query gateway | Authorization, parsed query policy, dataset binding, limits and typed results | No public proxy to arbitrary endpoints |
| MCP | Protocol/authentication integration and APM-backed tool semantics | Platform mode uses the platform registry and grants |
| Semantic repository | Ontologies, shapes, rules, notation, viewpoints and vocabularies | Remains the upstream semantic authority |

## Identity, tenancy and URLs

Use immutable tenant/workspace IDs. Human-friendly slugs may be aliases, but access rules and foreign keys use stable IDs. A user identity is `(issuer, subject)`, not an email address. Tenants configure an allowed issuer or use a shared one; explicit membership grants determine access. Switching tenant changes authorization context; a route or token claim alone does not establish membership.

These are **proposed application routes**, using illustrative domains and tenant IDs:

| Surface | Tenant 1 | Tenant 2 |
| --- | --- | --- |
| Tenant portal | `https://app.linked.archi/t/tenant-1` | `https://app.linked.archi/t/tenant-2` |
| Dataset library | `https://app.linked.archi/t/tenant-1/datasets` | `https://app.linked.archi/t/tenant-2/datasets` |
| Integrations | `https://app.linked.archi/t/tenant-1/integrations` | `https://app.linked.archi/t/tenant-2/integrations` |
| Query catalog | `https://app.linked.archi/t/tenant-1/catalogs/queries` | `https://app.linked.archi/t/tenant-2/catalogs/queries` |
| Tenant administration | `https://app.linked.archi/t/tenant-1/settings` | `https://app.linked.archi/t/tenant-2/settings` |
| Management API base | `https://app.linked.archi/api/v1/tenants/tenant-1` | `https://app.linked.archi/api/v1/tenants/tenant-2` |
| MCP | `https://mcp.linked.archi/t/tenant-1/mcp` | `https://mcp.linked.archi/t/tenant-2/mcp` |

Other portal sections are `/imports`, `/models`, `/queries`, `/visualizations`, `/validations`, `/derivations` and `/runs`. Catalog URLs also accept `/visualizations`, `/validations` and `/derivations`. A workspace switcher filters these sections; every resource still has a checked workspace owner. Platform operators use `https://app.linked.archi/admin`; tenant administration is separate. Internal ingress may serve MCP on the same host. Current prototype URLs remain `/api/imports` and `/`; migration is future work.

Browser login uses an OIDC authorization flow and server-side session with HttpOnly/Secure cookies and CSRF checks. MCP is an OAuth resource server for remote clients, with explicit service-key mode for compatible internal clients. Implement discovery using the [MCP authorization specification](https://github.com/modelcontextprotocol/modelcontextprotocol/blob/main/docs/specification/2025-11-25/basic/authorization.mdx); the identity provider issues tokens. Browser sessions and source credentials are not backend user-authorization mechanisms.

| Role | Granted operations |
| --- | --- |
| Viewer | Read permitted datasets, approved views and their permitted exports |
| Analyst | Viewer plus bounded workbench queries, manual executions and artifact drafts/tests |
| Curator | Analyst plus source/import management, definition publication, derived-output publication and schedules |
| Workspace administrator | Curator plus workspace membership, service principals and their keys, policy, retention and deletion |
| Tenant administrator | Tenant membership, workspaces, permitted integrations, quotas and machine grants |
| Platform operator | Provision/deploy/recover infrastructure; content access requires an explicit audited support grant |

Machine principals are service principals with keys ([PD-23](decisions.md#pd-23)). A workspace's administrators create them first, for their own workspace, with a viewer, analyst or editor role; service principals of a whole tenant come with tenant administrators. Machine principals receive capabilities and workspace/dataset grants. Membership and dependency authorization are checked on every execution/download. Cache keys include tenant, effective grants, dataset revision, artifact revision and parameters; revocation invalidates or bypasses stale authorization caches.

## Storage model and graph identity

Propose **one RDF4J repository per tenant** for the shared baseline, with a dedicated RDF4J instance option for stronger isolation or capacity. This changes the earlier single-repository proposal. Repository separation reduces cross-tenant exposure but does not implement user/workspace authorization; enforce repository-scoped service access and workspace graph scope at the gateway. Do not assume per-repository ACLs without configuring and testing them.

| PostgreSQL entity group | Principal data |
| --- | --- |
| `tenants`, `workspaces`, `principals`, `memberships`, `service_principals`, `service_keys`, `sessions` | Immutable IDs, ownership, roles, identity configuration, revocation and session state |
| `sources`, `source_revisions`, `connectors`, `schedules`, `secret_refs` | Typed settings, selected content, mapping revision, resolved source revision and last outcome |
| `models`, `model_versions` | Stable source/model identity, immutable input/output references, bundle revision, publication generation |
| `datasets`, `dataset_revisions`, `dataset_bindings`, `graph_manifests`, `graph_bindings` | Managed/live/snapshot mode, exact version dependencies and graph roles |
| `catalog_artifacts`, `artifact_revisions`, `artifact_dependencies`, `artifact_tests`, `exposures` | Kind, draft concurrency token, immutable payload hashes, test evidence and approved MCP bindings |
| `jobs`, `job_attempts`, `runs`, `run_inputs`, `run_outputs`, `verification_reports` | Lease/fence, stage, status, engine revision, lineage and limits |
| `objects`, `audit_events`, `deletion_tombstones` | Owner, content hash, media type, retention, references and audit outcomes |

Use tenant-scoped composite keys/foreign keys to prevent cross-tenant references; application checks and tested PostgreSQL row policies provide defense in depth. The operator path uses a separate explicit privilege. Never authorize using an RDF subject IRI or object-store key supplied by a caller.

Canonical artifacts preserve the logical RDF dataset. Managed storage maps each original context to a fresh physical graph, for example:

```text
Semantic element IRI: https://models.example.org/payments/element/payment-api
Original graph IRI:  https://models.example.org/payments/graph/semantic
Storage graph IRI:   https://data.linked.archi/tenants/{tenantId}/versions/{versionId}/attempts/{attemptId}/graphs/{graphId}
```

The manifest records original context kind/value, storage IRI, role, source model/version, counts and artifact hash. Graph-only inputs receive an explicit original-default binding; blank-node context identifiers are scoped to the imported dataset. Preserve blank-node identity within a dataset and isolate labels across independently imported sources. Do not remint RDF subjects/objects merely because a graph is stored for another tenant. This extends the prototype, which accepts only named IRI contexts.

Catalog templates bind graph roles from the dataset revision; the workbench displays actual queryable graph IRIs. Do not rewrite arbitrary IRIs inside user queries by string replacement. Export reconstructs original contexts from the canonical artifact/manifest. RDF references to a source graph remain source provenance, distinct from physical storage location. Consumers must handle both namespaces explicitly.

Semantic assets are dynamic source-managed content. Acquisition refreshes their current bundle from a configured source; each import, dataset revision and execution binds a retained content revision with a role manifest. A source update creates a new bundle instead of overwriting historical inputs. The hosted implementation must expose freshness, mark dependent definitions/results for retest or revalidation, and execute refresh/revalidation explicitly or by configured schedule. Existing results keep their original evidence. The local prototype implements source-directory refresh and per-import capture; source connectors, scheduling and dependency invalidation remain planned. Prefer tenant-local copies of required immutable ontology graphs initially to avoid a cross-tenant query path. Dataset composition pins every constituent and never merges identities automatically. If sources assert the same subject IRI, show the overlap and require an explicit union/separate interpretation. Missing profiles permit generic RDF queries, while model-specific tools declare unavailable capabilities.

## Acquisition and publication

All acquisition creates retained source snapshots. The worker pipeline is:

```text
acquire -> preflight -> convert or parse RDF -> validate -> load fresh graphs
        -> verify committed data -> publish registry pointer -> downstream jobs
```

Manual uploads and connector refreshes converge at preflight. An adapter descriptor declares media types, typed options, build digest, semantic bundles, limits and outputs. Archive imports require a bounded manifest. Process sources in isolated directories with no symlinks/path escapes. Run converters with fixed structured arguments, a minimal environment and no network; acquisition receives only its own required source credentials. Remote includes, XML entities and unpinned JSON-LD contexts are not implicit fetch paths.

Persist artifact bytes/checksum before committing a queue entry. Reserve quota, then transactionally create source/version/job records; reconcile unreferenced uploads after a grace period. Claim PostgreSQL queue rows using short transactions with `FOR UPDATE SKIP LOCKED`, expiring leases, heartbeats and fencing tokens. Do long work outside SQL transactions. Schedules coalesce overlapping runs and use bounded backoff. Full snapshots are the initial sync model; optional webhook triggers do not imply incremental reconciliation.

Each attempt has separate artifact keys and graph IRIs. Load all attempt graphs in one RDF4J transaction, then verify through a fresh connection. Atomically publish the manifest and dataset/model pointer in PostgreSQL only if the attempt still owns the lease and expected publication generation. The stores do not share a transaction: publication is a registry operation after verified persistence. Lost commit acknowledgements require reconciliation of the known attempt. Stale workers cannot move a pointer backward; cleanup only removes unreferenced attempts after recovery checks.

Run status is `queued/running/succeeded/failed/cancelled`; stage carries progress. Validation verdict and publication status are independent. Advisory findings may publish visibly; blocking findings retain a quarantined version. Parser/converter/load failure never publishes. Validation execution errors are not conformance: policy may retain an inspectable unvalidated version, but cannot label it verified or enable analyses that require a passing gate.

Deletion writes a tombstone first, invalidates access/caches, then performs reference-aware cleanup. Shared semantic assets remain while another revision uses them.

## Existing RDF and external endpoints

| Mode | Persistence and execution | Guarantees |
| --- | --- | --- |
| Managed upload/conversion | Immutable canonical artifacts plus tenant RDF4J graphs | Reproducible revision, local execution/export, source-independent availability |
| Remote snapshot | Fetch exact permitted graphs into a managed revision | Reproducible after acquisition; atomic extraction only when the provider supplies a snapshot/revision mechanism |
| Remote live | Endpoint/secret reference and exact named/default graph policy; remote queries | Current observations and remote availability/consistency limits; no implied local backup or immutable result set |

Snapshots use a configured export/cursor contract or bounded graph export. Unordered OFFSET paging over a changing endpoint is not a consistent snapshot. Record extraction interval and provider revision when available. Preserve blank-node identity across the entire extracted dataset; independent per-graph requests need an explicit stable identity contract or cannot claim a lossless snapshot. Reject oversized exports rather than publish incomplete datasets. Live validation/derivation needs a bounded snapshot first; live query results may be retained with observation-time provenance.

Backend interfaces separate `queryCapabilities/query` from managed `loadAttempt/verify/deleteAttempt/export`. RDF4J is the first managed adapter. Generic SPARQL supports qualified reads and explicitly supported snapshot extraction. Other managed backends require transaction/publication and term-fidelity tests. Unsupported inference, triple terms or graph operations are capabilities, not silent fallbacks.

## Shared query and execution boundary

The query gateway resolves an authorized dataset revision, binds exact named/default graphs, parses the query and enforces allowed forms/functions. V1 permits SELECT, ASK, CONSTRUCT and scoped DESCRIBE. Reject updates, unapproved SERVICE/federation, dataset clauses outside bindings and extensions with filesystem/network effects. Qualify DESCRIBE behavior because backend descriptions differ. Deadlines, cancellation, row/triple/byte limits and tenant concurrency apply to all callers, including renderers, validation SPARQL and MCP.

Protocol dataset parameters complement query policy and service credentials. Qualify GRAPH variables/constants, subqueries, FROM clauses, default-graph unions, DESCRIBE and inference leakage for every backend. Repository-per-tenant storage still needs these tests between workspaces and historical versions.

Results retain typed IRIs, blank nodes, literals with datatype/language/direction and supported recursive triple terms. Display strings and CSV are projections. Long exports/rendering run as jobs. Pagination requires stable ordering or a materialized-result cursor; live endpoints cannot promise stable pages while changing. Results record scope, input revisions, query/artifact hashes, engine version, limits and observation time.

## Catalogs, validation and derivation

One artifact service manages four kinds, with separate editors/executors. The [catalog contract](catalog-contract.md) defines native payloads, packages, revisions, dependencies and import behavior. Adapt APM query manifests, capability-map YAML, RDF deliverable templates/Handlebars and SHACL files without replacing their semantic vocabularies.

Published definitions are immutable. A run resolves current references once into exact revisions and stores its input manifest. Draft saves use optimistic concurrency. Imported definitions stay inert until tested/published and separately enabled for schedules or MCP. User-defined JavaScript, Java, Python and shell plugins are outside V1; renderer/engine binaries are platform-managed.

Validation runs independently of repository commit, allowing advisory findings. Start with the existing RDF4J validator integration and qualify each required feature against the pinned engine. RDF4J documents a supported subset and exposes supported predicates; this calls for feature checks, not an assumption of general rule-engine support. [RDF4J SHACL documentation](https://rdf4j.org/documentation/programming/shacl/#supported-shacl-features)

Derivation uses a separate adapter. Implement bounded SPARQL CONSTRUCT pipelines, then qualify the `sh:SPARQLRule` target/prefix/order/condition behavior required by selected ArchiMate and TIME packs, including `targetClass` and `targetSubjectsOf` where used. The early engine spike must prove RDF 1.2 fidelity, `$this` binding, provenance, deduplication and termination. The [qualification module](rule-qualification.md) now tests a bounded RDF4J 6.1.0 CONSTRUCT subset and representative ArchiMate rules, while TIME remains gated for syntax and ordering. Promote that boundary only after the remaining coverage and hosted-worker checks; do not claim general SHACL-AF support. Unsupported features stop preflight. Arbitrary reasoning is not an implicit store setting.

Write rule output to new derived graphs with input revision, rule revision, iteration policy, engine and generated count. Reruns create new immutable output bindings; they never accumulate stale facts into asserted graphs. Dependency changes mark outputs stale. Potential/heuristic derivations stay labeled. Validate derived output before publication when policy requires it.

Renderer adapters consume typed scoped results or intentional RDF projections, never raw backend administrator access. Sandbox HTML previews and sanitize/reject untrusted SVG/HTML/scripts. Exports distinguish editable definitions, rendered presentations, tabular results and canonical datasets, retaining attribution and license metadata.

## MCP integration

Retain the existing MCP server and standalone mode. Add a platform registry/query-gateway adapter instead of duplicating graph/tenant configuration. MCP authenticates its client and calls internal platform endpoints with its own workload identity plus authenticated delegated principal context. Only the registered MCP service may assert that context; the API rechecks current grants and resolves the dataset. Do not forward source tokens or repurpose an MCP-audience token as a backend credential.

The platform supplies authorized manifests, approved artifact revisions and scoped execution. APM resolves semantic profiles/templates and capability requirements. Cache verification by dataset revision, graph scope and profile hash; live endpoints also require expiration. Existing static configuration remains useful standalone but is not the platform tenant registry.

Qualify triple-term results before exposing analyses returning those bindings. MCP exposure is a published allowlist, separate from saving a workbench query. Release testing includes actual IDE, Copilot Studio and Amazon Quick identity/configuration journeys; existing SDK/demo tests do not establish them.

## API contract outline

Paths are relative to `/api/v1/tenants/{tenantId}`. Check workspace scope on every object. Lists require a workspace selector or enumerate only authorized workspaces. Jobs return `202` and a job ID; draft writes require an ETag/revision precondition.

| Resource | Operations |
| --- | --- |
| `/workspaces`, `/workspaces/{id}/members`, `/workspaces/{id}/service-principals` | Administration; issuing, rotating and revoking keys |
| `/integrations`, `/integrations/{id}/test`, `/integrations/{id}/sync` | Configure/test sources, acquire, schedule |
| `/imports`, `/jobs/{id}`, `/jobs/{id}/cancel` | Finalize import intent, progress, cancel |
| `/models/{id}/versions`, `/datasets`, `/datasets/{id}/revisions` | History, compositions, live registrations, publication |
| `/datasets/{id}/query` | Scoped read-only query with explicit revision and typed parameters |
| `/catalog/{kind}`, `/catalog/{kind}/{id}/revisions` | Discover/create/edit/test/publish four artifact kinds |
| `/packages/import-preview`, `/packages/import`, `/packages/export` | Dependency/conflict checks and portability |
| `/runs`, `/runs/{id}`, `/runs/{id}/outputs` | Query/render/validate/derive/export execution |
| `/artifacts/{id}/download`, `/audit` | Authorized artifacts and audit views |

Errors distinguish `forbidden`, `unsupported_format`, `unsupported_capability`, `profile_mismatch`, `validation_failed`, `no_target_coverage`, `resource_limit`, `source_unavailable`, `conflict` and `publication_unverified`. Unauthorized IDs must not disclose another workspace's content/existence. OpenAPI and package JSON Schemas are implementation deliverables, not generated by this document.

## Phase two extension

Add a change-set service with base revision, typed model/RDF operations, author, validation and review state. Modellers, forms, batch patches and agents use that same boundary. Publication creates an immutable model version using the manifest pipeline. Collaboration rooms edit drafts; they are not a separate published-model authority.

The editing surface is an EA workspace whose screens are generated from the loaded metamodel assets ([PD-02](decisions.md#pd-02), [PD-09](decisions.md#pd-09)). It is a separate, embeddable app in its own repository, `linked-archi-workspace`: the platform serves a pinned version of its build with a platform model source, and in-house hosts can embed it without the platform ([PD-13](decisions.md#pd-13)). It and la-gram share one model kernel, `@linked.archi/kernel`, in its own repository ([PD-14](decisions.md#pd-14)), so both mint the same IRIs and write the same triples. Every input becomes a TriG change set with `added` and `removed` graphs ([PD-08](decisions.md#pd-08)). Manifests record each graph's logical role (`model`, `semantic`, `views`, `source`, `derived`, `metamodel`) beside its physical context, so an exported model matches the la-gram file it came from ([PD-06](decisions.md#pd-06)).

Before editable integration, decide external source ownership: source-owned read-only, platform-owned, or explicit overlay/merge. Preserve incoming snapshots and surface conflicts with curated changes. la-gram local/Yjs history assists editing but does not replace server authorization, semantic diff, durable draft history or approval.

## Deployment and recovery

Use the same images/adapters for internal Compose, DigitalOcean and AWS; see [deployment](deployment.md). Store services remain private. RDF4J alone owns its NativeStore directory; API/worker use HTTP. SQL, graph data and artifacts use durable storage outside container layers.

Backups capture a common publication checkpoint: pause mutations, drain work, close RDF4J cleanly and retain matching SQL/artifact/catalog state. Restore in isolation, verify published bindings and apply deletion tombstones before reopening access. Graph reconstruction from canonical artifacts is an alternative with measured recovery time. Local fixtures establish neither high availability nor capacity.
