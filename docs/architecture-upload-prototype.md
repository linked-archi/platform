# Proposed architecture

> Historical upload-prototype scope, superseded on 2026-10-14 by [requirements](requirements.md) and [architecture](architecture.md). Completed checkboxes describe the earlier scope only.

## Boundaries and runtime

The platform owns identity, authorization, private model versions, jobs and read APIs. Meta, written in its module repositories and assembled by `meta-index`, remains the semantic authority, and `linked-archi-converters` remains responsible for source-to-RDF conversion. Navigator and la-gram are candidate clients, not storage or authorization boundaries.

The selected model backend is RDF4J Server with a persistent NativeStore repository; version 6.1.0 is the server and platform-client baseline. A DigitalOcean Droplet remains the proposed first deployment. The [RDF4J backend decision](rdf4j.md) records the rationale, evidence and remaining integration checks. The [local Compose runtime](local-development.md) now includes an upload page and a Java 25 API with one background converter/validator worker and filesystem-backed import metadata. This local prototype provides the upload-to-RDF path and interactive graph/capability views of existing ready imports. Its read API retrieves only the import's semantic contexts and builds bounded projections in memory; the scoped SPARQL pagination, authenticated application and production process/storage boundaries described below are not yet implemented.

Use one backend codebase with two independently deployable processes: web/API and worker. Start with Kotlin/JVM on Java 25, Spring Boot, Spring Security OIDC and JDBC migrations. Both processes use RDF4J `HTTPRepository` to access the private RDF4J Server, as supported by the [Repository API](https://rdf4j.org/documentation/programming/repository/#access-over-http). Use an artifact-storage interface with persistent-filesystem and Spaces adapters. Keep conversion behind a command adapter so the converter's CLI remains the integration contract. A web request never performs conversion synchronously.

On the initial Droplet, run the reverse proxy, API, worker, RDF4J Server and PostgreSQL as separate services. RDF4J Server alone owns the NativeStore data directory; API and worker must never open that directory as embedded stores in separate processes. RDF4J holds the queryable model RDF; PostgreSQL holds accounts, memberships, sessions, jobs and graph manifests. Persist both databases and artifacts outside container writable layers. Only the HTTPS reverse proxy is exposed to browser traffic.

Serve the first web UI and API under one origin. Browser requests use an HttpOnly session cookie. This avoids distributing object-store credentials or OIDC refresh tokens to frontend code and simplifies CSRF/CORS policy.

```mermaid
sequenceDiagram
    actor User
    participant Web as Portal / API
    participant IdP as OIDC provider
    participant DB as PostgreSQL
    participant Files as Artifact storage
    participant Worker
    participant RDF as Private RDF4J Server
    User->>Web: Sign in
    Web->>IdP: Authorization code + PKCE
    IdP-->>Web: Callback
    Web->>DB: Create/rotate session
    User->>Web: Upload model into an authorized workspace
    Web->>Files: Stream immutable source
    Web->>DB: Commit model version and queued job
    Web-->>User: 202 + version/job IDs
    Worker->>DB: Claim job with lease
    Worker->>Files: Fetch source
    Worker->>Worker: Preflight, convert, validate
    Worker->>Files: Store RDF and any emitted report under attempt prefix
    Worker->>RDF: Transactionally load fresh attempt/version graphs
    RDF-->>Worker: Commit acknowledged
    Worker->>RDF: Verify graph contents and query readiness
    Worker->>DB: Atomically publish verified graph manifest
    User->>Web: Poll status, then request graph/map
    Web->>DB: Authorize and resolve published graph set
    Web->>RDF: Execute bounded, scoped SPARQL
    RDF-->>Web: RDF terms / query results
    Web-->>User: Bounded JSON view + validation status
```

## Identity and authorization

- Identify a user by the pair `(OIDC issuer, subject)`, not an email address. Email is mutable display/contact data.
- Use authorization-code flow with PKCE, state and nonce validation through Spring Security. Production requires HTTPS and an explicitly configured issuer/client/callback.
- Store expiring sessions in PostgreSQL. Rotate the session at login; use Secure, HttpOnly, SameSite cookies and CSRF tokens for mutations. Local development uses a real local OIDC provider rather than an enabled-in-production bypass.
- A workspace membership authorizes every model, version, job, projection, validation report and download operation. Never accept a tenant ID from a token or request as sufficient proof of membership.
- `owner` manages membership and deletion, `editor` imports/updates models, and `viewer` reads/downloads. The initial registration/invitation rule depends on the chosen audience.
- Enforce authorization in services and scoped database access. PostgreSQL row-level security adds defence in depth with a non-owner application role, transaction-local identity and explicit worker policies; it does not replace membership checks.
- Return non-enumerating not-found responses for another workspace's opaque resource IDs. An IRI or UUID is an identifier, not an access credential.

The OIDC provider handles passwords, MFA and recovery. The platform remains responsible for workspace authorization even if the provider supplies organisation claims.

## Persistent data

| Entity | Main fields / invariant |
| --- | --- |
| `users` | Internal ID, issuer, subject, display metadata; unique issuer/subject |
| `workspaces` | ID, name, quotas and lifecycle state |
| `memberships` | Workspace, user, role; unique workspace/user |
| `models` | Workspace, stable model ID, name, current published version |
| `model_versions` | Workspace/model, sequence, source hash/artifact key, processing state, validation state, converter, asset and graph-manifest pins |
| `jobs` | Version, state, attempts, available time, lease token/expiry, heartbeat, stable error code |
| `artifacts` | Version, kind, attempt-scoped key, SHA-256, bytes, media type |
| `graph_manifests` | Version/attempt, server/repository identifier, graph bindings, asset bundle, load verification and lifecycle state |
| `graph_bindings` | Manifest, graph role, canonical graph IRI, stored graph IRI and verified statement count |
| `audit_events` | Workspace, actor, action, resource ID, time and safe operational metadata |

Each version is immutable once published. Elements, relationships, properties, geometry and provenance remain RDF in RDF4J. SPARQL results are shaped into bounded JSON for the UI; there are no primary SQL element/relationship tables. Optional response caches are keyed by the authorized immutable graph manifest and query version and can be discarded.

Original files, canonical TriG datasets and reports are retained as immutable artifacts for download, fidelity and recovery. Artifact keys are generated by the server, for example `workspaces/{workspace}/models/{model}/versions/{version}/attempts/{attempt}/model.trig`. The same key contract supports a protected persistent directory or private Spaces. Never use an upload filename as a filesystem path, object key or shell argument. Record a cleaned original name separately for display and downloads.

A source artifact is durably written before its job transaction commits; the filesystem adapter uses a temporary file, flush and atomic rename, and the Spaces adapter waits for upload completion. Failed transactions can leave orphans; a reconciliation task removes unreferenced artifacts after a grace period. Database rows must never refer to an artifact that is still being uploaded. Streaming through the API initially makes size limits and quota reservations enforceable without depending on browser-supplied sizes. Evaluate direct signed uploads only when throughput warrants the added finalization protocol.

Downloads initially pass through an authorized API. If short-lived signed URLs are added, document that an issued URL can remain usable until expiry after membership changes. Objects are private and contain no static public ACLs.

## Job lifecycle and publication

Version processing states are `queued`, `running`, `ready`, `failed`, and `deleting`. `stage` reports `preflight`, `conversion`, `validation`, `loading` or `verification`; validation state is separately `not_run`, `conforms`, `nonconforms`, or `error`.

Workers claim available rows with `FOR UPDATE SKIP LOCKED` and write a unique lease token and expiry in a short transaction. Long work happens outside that transaction. Heartbeats extend a lease only for its current token. A recovered job gets a new token, and every completion write checks that token so a stale worker cannot publish after another attempt has taken ownership.

Retries are bounded and use backoff. Malformed inputs, unsupported formats, quota/size violations and deterministic conversion failures do not retry automatically. Temporary database/object-store failures can retry. OOMs/timeouts are surfaced with stable resource-limit errors and do not loop indefinitely.

Each attempt writes distinct artifact keys and fresh named graphs in RDF4J. Load all graph roles through one explicit `HTTPRepository` transaction using `begin`, `commit` and `rollback`; then verify the committed contents through a fresh connection before the winning attempt atomically registers their manifest and marks the version ready in PostgreSQL. RDF4J provides [repository transactions](https://rdf4j.org/documentation/programming/repository/#transactions), but they do not encompass PostgreSQL or artifact storage. Publication remains atomic at the API's PostgreSQL pointer, and unpublished graph sets remain inaccessible through read APIs. If a connection fails during commit, reconcile the attempt's graphs before deciding whether to retry; a missing acknowledgement does not prove rollback. A recovery task cleans up abandoned graphs and reconciles successful loads whose publication did not finish. Do not overwrite published graphs on retry.

Re-import does not remove the old published version. An older job finishing later cannot move the current-version pointer backwards: publication compares model version sequence or uses an explicitly selected version. Retried requests use a workspace-scoped idempotency key with a matching request hash; a conflicting body returns a conflict rather than silently reusing a job.

Deletion first marks the model unavailable and prevents new claims or publication, then cancels running work and removes version graphs and artifacts asynchronously. Shared ontology graphs are retained while referenced by another version. A finalizer rechecks the deletion state before publication. Retention and backup expiry determine when deleted data disappears from backups and must be documented.

## Conversion contract

The initial supported input is ArchiMate Model Exchange XML. Preflight verifies the supported root/namespace, encoding, size, counts and duplicate identifiers. It rejects DTDs/external entities, archives and native Archi XML with an actionable export instruction. A `.xml` extension alone is insufficient.

The API creates a stable model identifier and workspace namespace. The worker supplies them; input names and arbitrary user flags do not control executable paths, output paths, namespaces, ontology URLs or process options. For example, the adapter invokes these fixed argument forms as an argument array, without a shell:

```text
java -Xmx<measured-limit> -jar /opt/converters/archimate2linkedarchi.jar convert
  --input /work/source.xml
  --output /work/model.trig
  --format TRIG
  --base https://model.example.org/workspaces/{workspace}/
  --path-model archimate
  --model-id {stable-model-id}
  --require-id
  --emit-direct-rel-triples
```

`--base` is the ArchiMate command's actual option; other converter commands use `--base-iri`. The integration adapter must not assume they are interchangeable. `--path-model archimate` deliberately overrides ArchiMate's `model` default to align the platform's notation-specific model namespaces.

Element IRIs remain stable across versions of the same model. The loader assigns each canonical named graph a distinct stored graph IRI per workspace/version/attempt and records that binding in its manifest. For example, a stored semantic graph is `https://model.example.org/workspaces/{workspace}/versions/{version}/attempts/{attempt}/graph/semantic`. Preserve canonical graph IRIs and provenance references in the unchanged downloadable TriG; record the storage mapping explicitly rather than rewriting resource identities. Do not merge historical datasets merely because their canonical graph IRIs match. Two workspaces importing the same source still have distinct namespaces and authorization scopes. Preserve the source model ID in metadata, but do not use it as the sole tenant-global identity.

Run conversion in a non-root worker with a per-job temporary directory, explicit JVM heap and wall-clock limits, bounded process output, output-size limits and cleanup in all exit paths. The child receives a minimal environment without database, OIDC or Spaces credentials. The API image need not contain a converter. Container-level memory/CPU limits remain necessary because JVM heap is not total process memory. Do not mount a Docker socket into the worker.

The current parser already disables external entity support, but input preflight and process limits are still needed for a hosted service. The converter can skip unresolved relationship endpoints with a warning; the platform must report omitted entities/relationships rather than silently calling that complete success. Capture input/output counts and structured warnings; add a converter report interface if parsing logs proves unreliable.

## RDF and semantic assets

Preserve the converter's named graphs:

| Graph suffix | Meaning |
| --- | --- |
| `graph/semantic` | Source elements, qualified relationships and view resources |
| `graph/model` | Model identity, metamodel conformance and folder organisation |
| `graph/views` | Geometry and presentation |
| `graph/provenance` | Conversion activity, sources and graph attribution |

The core vocabulary is [Linked.Archi core](https://meta.linked.archi/core#). ArchiMate 3.2 uses [the ArchiMate ontology](https://meta.linked.archi/archimate3/onto#), including `Capability`, `Composition` and `Aggregation`. Rendering metadata comes from the corresponding published notation assets. Do not substitute ArchiMate 4.0 rules for a 3.2 import.

Use RDF4J 6.1.0 for the server and platform `HTTPRepository` client. The [6.0 release](https://rdf4j.org/news/2026/07/02/rdf4j-6.0.0-released/) introduced RDF 1.2 triple terms, directional literals and SPARQL 1.2 grammar/evaluation on Java 25; [6.1.0](https://rdf4j.org/release-notes/6.1.0/) fixes a concurrent class-initialization deadlock and includes a breaking API change. The existing converter and MemoryStore proof use RDF4J 6.0.0 and retain that separate pin until an explicit upgrade is verified. The converter emits RDF 1.2 triple terms through `rdf:reifies` when direct triples are enabled. The separate local 6.1.0 HTTP/NativeStore proof verifies those terms, named graphs and literal fidelity through TriG uploads, N-Quads statement responses and binary tuple results; see [discovery evidence](discovery.md) for the format correction and remaining limits. Recheck the deployed client/server path for each release. Keep canonical artifacts byte-preserved and do not silently discard unsupported terms.

Build a semantic bundle from pinned revisions of the Meta modules, including the core/ArchiMate ontologies, required SHACL shapes, metamodel and notation assets and the required dependency closure. Its manifest records source revision, each canonical asset IRI, relative packaged path and SHA-256. Include applicable attribution. Resolve bundle imports locally; do not dereference arbitrary URLs from uploaded models.

Pass explicit local shape and ontology files to the existing `validate` command with `--offline`. Load the pinned ontology bundle into its own immutable named graphs in RDF4J for semantic queries. Use explicit property paths or a versioned materialization step where subclass reasoning is needed; do not assume the repository performs SHACL or OWL reasoning. Keep worker SHACL validation separate from the storage repository; do not wrap the production NativeStore in a commit-rejecting SHACL layer, because nonconforming models must remain inspectable. Record converter image digest, converter revision, bundle digest, source hash, RDF4J server/client versions, repository configuration digest and loader/query-template version for every import. Upgrading shapes does not silently rewrite past results; revalidation is an explicit new recorded operation.

SHACL exit code `0` means conforming, `1` means findings, and `2` means an execution error. A nonconforming model may be published for inspection with its report. A validation execution error must never appear as conforming. For the first release it fails the import and preserves the prior published version.

Record a structured validation outcome for every import. Report emission differs between converter builds: the earlier proof omitted a passing report, while the snapshot packaged for the upload app emits one. A successful validation must not create an artifact record pointing to a nonexistent file. Retain any emitted report, verify its conformance flag against the exit status, and return the recorded outcome when no report was produced.

## Read APIs and SPARQL

All model responses explicitly identify the version they represent. The UI holds that version while exploring so completion of a newer import does not mix facts from different versions.

The API authorizes the request, resolves the configured RDF4J repository and exact stored model and ontology graph IRIs from its published manifest, and executes an application-owned query template through `HTTPRepository`. Browser clients cannot choose a repository, endpoint or graph set. Bind RDF terms safely and allow-list any selectable sort/type options. Named graphs provide dataset organisation, not access control. The first portal supplies search and graph/map parameters, not executable user SPARQL; there is no unrestricted endpoint proxy.

| Method / route | Purpose |
| --- | --- |
| `GET /api/me` | User and authorized workspace summaries |
| `GET /api/workspaces/{workspace}/models` | Paginated library |
| `POST /api/workspaces/{workspace}/models` | Create model and upload first version; multipart, returns `202` |
| `POST /api/models/{model}/versions` | Upload another version; returns `202` |
| `GET /api/versions/{version}` | Stage, status, counts, validation summary and errors |
| `GET /api/versions/{version}/elements` | Cursor pagination, search and type filters |
| `GET /api/versions/{version}/element?iri=...` | One concept and its properties |
| `GET /api/versions/{version}/graph?root=...&depth=...` | Bounded relationship expansion |
| `GET /api/versions/{version}/capabilities` | Capability DAG and hierarchy diagnostics |
| `GET /api/versions/{version}/validation` | Paginated findings |
| `GET /api/versions/{version}/artifacts/{kind}` | Authorized original/RDF/report download |
| `DELETE /api/models/{model}` | Tombstone and schedule deletion; returns `202` |

Use a consistent problem response containing status, stable code, user-facing detail and request ID. Import processing returns `202`, malformed input `400`, unauthorized `401`, missing/inaccessible resource `404`, stale/idempotency conflict `409`, oversized upload `413`, unsupported format `415`, and quota/rate limits `429` as appropriate.

Graph nodes are `arch:Element` resources; edges are qualified relationships with `arch:source` and `arch:target`. Read their actual RDF types and labels. Do not add a duplicate visible edge for the direct triple, and do not turn presentation nodes or provenance resources into architecture elements. Preserve self-loops and parallel relationships by relationship IRI.

Return bounded node/edge arrays with actual element totals where available and explicit `truncated`/limit metadata. Start with maximum depth 3, 500 displayed nodes and 1,500 edges; treat these as tunable product limits. Validate the root within the selected version and apply type filters deterministically. UI labels prefer the user's requested language, then English, then a stable available label, then the source identifier.

Capability extraction selects instances of `am:Capability` and approved subclasses found in the pinned ontology bundle. Composition and aggregation between capabilities mean parent source to child target. Keep these types distinct, preserve the raw relationships, and avoid inventing hierarchy from folder names or diagram coordinates.

A capability map is potentially a directed acyclic graph, not necessarily a tree. Return node IDs and parent/child edges. Multiple visual occurrences link to the same concept detail. Detect strongly connected components; display cycles as findings and render their members in a finite diagnostic group. Include disconnected capabilities. An empty result explains that the model has no capabilities. Maturity, cost and heat-map values require an explicit property mapping and a legend; missing data is never inferred as zero.

## RDF4J service and access boundary

RDF4J Server is part of the first implementation, serving graph exploration, capability hierarchy, catalogue and element-detail queries from one configured NativeStore repository. Access it over the private service network; do not expose Server or Workbench publicly. Package servlet-container authentication and endpoint/method constraints with the server to separate API queries, worker writes and operator-only repository administration. RDF4J's [server security documentation](https://rdf4j.org/documentation/tools/server-workbench/#access-rights-and-security) describes this mechanism; its default deployment descriptor has no security roles. The credential realm, secret delivery and exact endpoint policy still require implementation and HTTP integration tests. If the packaged constraints cannot enforce the chosen flow, add a private authentication gateway with equivalent tested enforcement. Client credentials or a private network alone do not establish operation-level enforcement or workspace authorization.

All production query templates explicitly scope every model pattern and ontology lookup to the authorized graph set. Never depend on a default graph that might union workspaces, or on a client-supplied graph IRI. Enforce query time/memory/result limits and invalidate responses if a model becomes unavailable during a long request. Cache keys include graph-manifest identity; cache lookup follows authorization.

A shared RDF4J repository is proposed for an initial pilot with controlled query templates. If arbitrary end-user SPARQL or stronger isolation between organisations is required, choose dedicated repositories/services per trust boundary with enforced access policies, or prove a structural query authorization design first. Prefix-based text rewriting does not secure nested queries, `GRAPH`, dataset clauses, `SERVICE` or update requests. Test the actual HTTP endpoint/method combinations: permitting query POST must not accidentally grant transaction, SPARQL Update or repository-administration access.

NativeStore persists its indexed data on disk. The local repository configuration sets `config:native.forceSync true` and `config:native.walSyncPolicy "COMMIT"`. Benchmark their cost and test committed-state recovery rather than treating these options as proof of durability. Choose index settings from measured graph-scoped queries, pin the repository configuration and monitor disk capacity. See the [NativeStore configuration reference](https://rdf4j.org/documentation/reference/configuration/#native-store) and the release-specific evidence in the [backend decision](rdf4j.md).

Back up a coordinated recovery point across PostgreSQL, artifacts and RDF4J: pause mutations and workers, drain in-flight publications, cleanly stop RDF4J Server, and copy its configuration and NativeStore directory together with the matching metadata/artifact snapshot. Do not copy a live NativeStore directory and assume it is consistent. Restore to an isolated instance and verify published manifests before reopening reads/writes. Canonical artifacts and graph bindings also support repository reconstruction when necessary. The [deployment plan](deployment.md) defines the detailed pause, restore and verification procedure.

## Frontend journey

The first screen shows the user's model library and an upload action. Upload explains the accepted format and limits before submission. A model page shows queued/running/ready/failed state and useful validation counts. Once ready, tabs expose graph, capabilities, catalogue and validation, sharing one selected version and element detail panel.

Use existing Navigator/la-gram capabilities where they fit, after checking their RDF parser compatibility. Their current local-file/URL loading paths do not establish authorization for private hosted models. A private integration fetches through the authenticated platform API and does not put reusable bearer credentials into model URLs.

## Graph snapshots and import-scoped exploration

This implemented extension is documented in [graph snapshots and exploration](snapshots.md). The architecture above remains a historical proposal.
