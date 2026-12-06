# Delivery plan

> Historical upload-prototype scope, superseded on 2026-10-14 by [requirements](requirements.md), [architecture](architecture.md) and [implementation plan](plan.md). Completed checkboxes describe the earlier scope only.

## Outcome

Deliver a private, authenticated architecture repository on DigitalOcean with an RDF triplestore as the model query backend. Users import existing models and inspect the same converted information as a graph, a capability hierarchy and an element catalogue. The first release handles ArchiMate Model Exchange XML; additional converters use the same job and artifact contract.

## Working assumptions

The selected RDF backend is RDF4J Server with a persistent NativeStore repository, replacing the earlier QLever candidate. Version 6.1.0 is the proposed server and platform-client baseline; the existing converter/proof retains its RDF4J 6.0.0 pin. A Droplet remains the proposed hosting baseline. The [RDF4J backend decision](rdf4j.md) separates supported upstream features from local proof and pending service integration. Other choices remain proposals:

| Decision | Working recommendation | Reason |
| --- | --- | --- |
| Product boundary | Separate platform API with a small upload portal | Both existing browser tools can become clients |
| Authentication | OpenID Connect with a managed provider | Avoid implementing passwords, recovery and MFA |
| Access | Private workspaces; owner, editor and viewer roles | Model confidentiality and future collaboration |
| Hosting | DigitalOcean Droplet with Docker Compose and persistent volumes | Direct control of RDF storage, worker and resource limits |
| Model backend | RDF4J Server 6.1.0, Java 25 and one persistent NativeStore repository | RDF 1.2/SPARQL 1.2 support and reuse of the converter's semantic stack |
| Application state | PostgreSQL for accounts, sessions, jobs and graph manifests | Durable authorization and job coordination |
| Artifacts and backups | Persistent artifact directory; private Spaces for off-instance copies or primary artifacts | Retain originals and exact canonical RDF for recovery |
| Backend | Kotlin/JVM, Java 25, Spring Boot and Spring Security | Reuse the converters' runtime and RDF4J semantic stack |
| Frontend | React/TypeScript; reuse Navigator patterns where suitable | Existing read-oriented viewer uses this stack |
| Initial query surface | Bounded model-version APIs executing scoped SPARQL | Query the actual RDF while enforcing workspace access |
| Canonical model | Immutable TriG dataset | Preserve all named graphs and semantic information |
| Validation policy | Imported models remain inspectable with visible findings | A modelling violation is different from an execution failure |
| Initial limits | 20 MiB source, 100,000 elements, 300,000 relationships | Provisional limits to validate against measured memory and latency |

A native Archi `.archimate` document is a different input format. Initially the UI must explain how to export Open Exchange XML and reject unsupported files clearly. Native import is a separate adapter, not an extension-based promise.

## Phases and completion criteria

### 0. Discovery and integration proof

- [x] Inspect semantic assets, conversion interfaces and existing viewers.
- [x] Identify Java 25, named graphs, identity and validation contracts.
- [x] Run an existing converter on a representative local fixture.
- [x] Run SHACL against explicitly supplied local ontologies and shapes without network downloads.
- [x] Draft architecture, release strategy and decision list.
- [ ] Confirm audience, frontend, identity provider and cloud constraints.
- [x] Rebuild the converter at its recorded clean source revision and verify RDF 1.2 reification and round-trip fidelity.
- [x] Add a conforming capability fixture and executable graph/hierarchy projection checks.
- [x] Select RDF4J Server with NativeStore and revise the RDF backend design and proposed Droplet deployment.
- [x] Verify graph-scoped capability/triple-term queries and SPARQL update rollback in the existing RDF4J 6.0.0 MemoryStore fixture proof.
- [x] Add a local Compose runtime, checksum-pinned RDF4J 6.1.0 WAR, digest-pinned Java 25 images and an HTTP/restart/restore verification harness; compile-check its Java client against the matching release.
- [ ] Pin converter/semantic asset revisions and RDF4J artifacts for a reproducible local store experiment.
- [x] Load the actual RDF 1.2 output into local NativeStore; verify term fidelity, named graphs and scoped graph/capability queries.
- [ ] Verify local transaction rollback, delete/reload and persistence after a clean close/reopen with two versions and two workspace graph sets.
- [x] Pin and run RDF4J Server; repeat loading, querying and transaction checks through `HTTPRepository` with the chosen HTTP formats.
- [x] Verify clean restart, recovery after a process kill following an acknowledged commit, and cold repository backup/restore into a separate local volume.
- [x] Implement and verify a local upload page with asynchronous conversion, offline validation, separate import graph sets, persistent artifacts/history and browser downloads. This prototype uses a filesystem queue; the hosted application phases below remain open.
- [x] Add interactive graph and capability-map views of existing ready imports, verified through converter-backed API and browser tests without reconverting before each read. Hosted authorization, ontology reasoning and server-side pagination remain open.
- [ ] Verify private service authentication, API-query/worker-write/operator-admin separation and rejection of unauthorized repository access with a standalone client harness.
- [ ] Exercise RDF4J process interruption, ambiguous commit recovery and coordinated backup/restore with the service harness.
- [ ] Benchmark representative small, medium and large user-approved models.

Exit: agreed first-release scope and reproducible conversion/validation/RDF4J experiments with recorded memory, time and output sizes. The converter/MemoryStore proof and the passing RDF4J 6.1.0 HTTP/NativeStore restart/restore proof are recorded separately in [discovery evidence](discovery.md). Two-workspace/version cases, service access, ambiguous commits, coordinated recovery and representative capacity remain open under the [RDF4J acceptance checks](rdf4j.md). These checks use a standalone harness; end-user API authorization is tested after the application exists.

### 1. Application foundation

- [ ] Create the independent platform repository and dependency/build locks.
- [ ] Implement configuration validation, health/readiness endpoints and database migrations.
- [ ] Implement OIDC login, logout, expiring server sessions and CSRF protection.
- [ ] Add workspace membership and owner/editor/viewer authorization.
- [ ] Establish local RDF4J Server/NativeStore, PostgreSQL and persistent artifact storage with Compose; only RDF4J Server mounts the store directory.
- [ ] Implement `HTTPRepository` and artifact-storage adapters with private service authentication and verified query/write/admin operation policies.
- [ ] Add structured logs and audit events without model content or credentials.

Exit: two users can sign in; one cannot enumerate, read or modify the other's workspace through any API. A restart preserves sessions according to their configured lifetime. Unauthenticated operations are rejected.

### 2. Durable import pipeline

- [ ] Add streaming upload, byte limits, input preflight and quota accounting.
- [ ] Persist immutable source artifacts and queue imports transactionally.
- [ ] Implement worker leases, heartbeats, bounded retries and recovery after a crash.
- [ ] Run the existing converter in a bounded subprocess with fixed arguments.
- [ ] Validate against a pinned, offline semantic asset bundle independently of repository commits so nonconforming models can publish.
- [ ] Retain canonical TriG, validation outcome and any emitted SHACL report; transactionally load fresh version/attempt graphs in RDF4J and verify after commit.
- [ ] Atomically publish verified graph manifests; reconcile failed multi-service imports and abandoned graphs.
- [ ] Implement processing status, useful errors, artifact download and deletion.

Exit: upload succeeds, processing survives a worker restart, retries publish only one result, and failed imports do not replace a previous usable version. Invalid XML, native Archi documents, oversized inputs and unsafe XML constructs receive explicit errors. Nonconforming models display their validation findings.

### 3. Read APIs and first user journey

The local prototype now delivers graph and capability views before hosted authentication, so a
conversion has a usable visual result. It provides import-scoped RDF reads, finite hierarchy
diagnostics and bounded browser exploration. This does not complete the production-scoped,
paginated, ontology-aware and authorized APIs listed below; see `app/README.md` for exact limits.

- [ ] Implement library/list/detail screens and conversion progress.
- [ ] Implement scoped SPARQL templates for relationship expansion with type filters and truncation metadata.
- [ ] Query capability hierarchy from actual RDF composition/aggregation relationships and pinned ontologies.
- [ ] Handle multiple parents, disconnected capabilities, cycles and empty capability models.
- [ ] Implement catalogue/search, element detail and validation navigation.
- [ ] Provide original-file and RDF downloads through authorized endpoints.
- [ ] Preserve source identifiers, labels/languages, relationship direction and provenance.

Exit: a user signs in, imports a model and uses both views without developer tools. A capability appears once as a semantic entity even if it has several displayed occurrences. Metrics with no model data remain explicitly unavailable.

### 4. Staging on DigitalOcean

- [ ] Record a bill of materials, current prices, region availability and expected monthly envelope.
- [ ] Provision the selected staging Droplet, storage and firewall using reproducible infrastructure definitions.
- [ ] Configure persistent NativeStore storage with pinned repository settings, PostgreSQL, artifact backups, secrets, DNS/TLS and OIDC callback URLs.
- [ ] Deploy immutable images and run database migrations as a controlled release step.
- [ ] Run the end-to-end journey with synthetic models and two identities.
- [ ] Exercise worker interruption, timeout, retry, RDF4J/PostgreSQL outage and artifact-store failure.
- [ ] Demonstrate interrupted RDF transactions, restart persistence and coordinated quiesced backup/restore on the instance.
- [ ] Verify monitoring, backup restore and application rollback.

Exit: a real HTTPS staging URL with an observed successful authenticated import, isolation tests and a documented recovery drill. A successful image build alone does not complete deployment.

### 5. Pilot and production

- [ ] Confirm pilot data policy, expected load, retention and support ownership.
- [ ] Measure and adjust limits and instance sizes using the staging results.
- [ ] Configure alert recipients, budget alerts and operational ownership.
- [ ] Deploy the tested release and complete smoke tests against production.
- [ ] Publish the user import guide and operational runbook.

Exit: intended users can sign in and complete the journey at the production URL; monitoring and recovery are in place. Availability claims reflect the actual single-instance or redundant deployment.

## Deferred scope

Native Archi import, additional notations, model editing, Yjs collaboration, organisation invitations UI, public sharing, an end-user arbitrary-SPARQL editor, cross-model identity resolution, scheduled connectors, billing and AI-generated analysis follow the first working import journey. The internal SPARQL triplestore is part of the first release. API-based membership administration may be needed for the pilot even when invitations UI is deferred.

## Verification priorities

| Area | Required evidence |
| --- | --- |
| Authentication | OIDC state/nonce/PKCE verification, session rotation and expiry, CSRF rejection |
| Authorization | Cross-workspace reads/writes/downloads/jobs/IDs denied for a second user |
| Upload | Enforced streamed size; wrong namespace, DTD/entities, malformed XML and archived input rejected |
| Conversion | Known fixture counts, named graphs, stable IRIs, relationship endpoints and RDF 1.2 round trip |
| Validation | Conforming and nonconforming fixtures; execution failure distinct from findings |
| Local RDF store | Actual RDF 1.2 import, graph boundaries, term fidelity, SPARQL 1.2 queries, transaction rollback, clean restart and delete/reload |
| RDF4J HTTP service | `HTTPRepository` wire fidelity, transaction commit/rollback, service authentication and enforced query/write/admin boundaries |
| Jobs | Duplicate requests, lease expiry, stale-worker publication and bounded retries |
| Views | Directed multi-edges, deterministic truncation, capability cycles and multiple parents |
| Storage | Interrupted graph load/upload, orphan cleanup, scoped downloads and full deletion |
| Deployment | Browser journey, crash/ambiguous-commit recovery, coordinated restart/restore drill, rollback and resource limits |

The first sizing experiment should measure conversion, validation, transactional graph loading, SPARQL queries and backup/restore separately, including concurrent API/worker/database load once those processes exist. Measure NativeStore heap, disk growth and sync cost alongside API/worker memory. Validation, commit sync or backup/restore may dominate resources even when conversion is fast. Choose instance capacity after measuring representative models rather than treating the local smoke test as a benchmark.
