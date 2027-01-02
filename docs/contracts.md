# Executable contracts and compatibility

Implementation increment: **18 October 2026**. The platform now has dependency locks, an OpenAPI description of the running local API, draft JSON Schemas for the shared platform, synthetic examples and executable checks. [Structurizr, Backstage and LeanIX qualification](converter-qualification.md) adds pinned converter probes and explicit integration gates. The full M0 exit criteria are not yet met.

## What is executable today?

| Contract | File | Scope |
| --- | --- | --- |
| Current HTTP API | [OpenAPI 3.1](../contracts/openapi-local.json) | Local import discovery, upload/history, artifacts, snapshots, graph, capabilities and search; no tenant or MCP routes |
| Editing API | [OpenAPI 3.1 draft](../contracts/openapi-editing.json) | Every route of the hosted API: workspaces, members and invitations, models, versions and their exports, independently advancing branches, graph-aware change sets, review and publication, History, report definitions, searches, metamodel sets and Git, with the session, sign-out and health. The loopback editing service with Git and RDF4J answers the editing routes. [Run and qualify the backends](branch-interoperability.md) |
| Hosted model storage manifest | [Model version manifest v1](../contracts/schemas/model-version-manifest.schema.json) | Workspace administrator view of the four logical graph roles, per-role digest, RDF4J physical contexts and immutable version asset pin. [Hosted model binding](hosted-foundation.md#bind-published-models-to-workspaces) |
| Dataset and graph manifest | [Dataset schema](../contracts/schemas/dataset.schema.json) | Draft registry structure: tenant/workspace, revision, original default/IRI/blank-node contexts, physical graph bindings, roles and canonical artifact |
| Execution record | [Run schema](../contracts/schemas/run.schema.json) | Draft revision-bound execution evidence, engine limits, outputs, timestamps and distinct validation verdicts |
| Portable definitions | [Package schema](../contracts/schemas/package.schema.json) | Draft common manifest for query, visualization, validation and derivation definitions |
| Adapter capability | [Adapter schema](../contracts/schemas/adapter.schema.json) | All six converter families and six RDF syntaxes; explicit implementation and qualification status |
| Shared value types | [Common schema](../contracts/schemas/common.schema.json) | Checksums, artifact paths, scope, revisions and RDF context identity |
| Runtime dependency pins | `config/adapters.lock.json` | Enforced hashes of the three converter JARs; semantic hashes in this legacy lock are a historical baseline, not a runtime gate |

The schemas use [JSON Schema 2020-12](https://json-schema.org/draft/2020-12/json-schema-core); the API uses [OpenAPI 3.1](https://spec.openapis.org/oas/v3.1.0.html). Schema references resolve locally during verification. Their `$id` URLs are identifiers, not a requirement to fetch a hosted schema service.

```mermaid
flowchart LR
    Lock[Converter binary lock] --> Stage[Verified converter staging]
    Source[Semantic source checkout] --> Refresh[Atomic current bundle]
    Refresh --> Snapshot[Per-import retained assets and hashes]
    Snapshot --> Import
    Stage --> Import[Existing local import service]
    Import --> API[Current OpenAPI contract]
    API --> Tests[Serialized synthetic response checks]
    Dataset[Draft dataset and graph manifest] --> Run[Draft execution record]
    Package[Draft portable definitions] --> Run
    Dataset --> Registry[Future dataset registry]
    Package --> Catalog[Future shared catalog]
```

## Run verification

From the platform repository:

```sh
make verify-contracts      # Python environment, schemas, examples and negative checks
make verify-api-contracts  # Docker/Java 25 tests, RDF compatibility and emitted API responses
make verify-rdf-compatibility # JVM checks plus isolated HTTP/store/export/recovery proof
make verify-upload         # Isolated real converter -> RDF4J -> HTTP proof
make qualify-converters    # Structurizr/Backstage/LeanIX file-converter qualification
make qualify-rules        # Pinned SHACL and bounded derivation qualification
make docs-build            # Strict documentation build
```

The first command creates `.local/contracts-venv` using `requirements-contracts.txt`. After installation, its validation does not require network access, Docker or sibling repositories. The JVM test command uses the digest-pinned JDK build image in `config/runtime.env`; the first run downloads its dependencies. It builds tests in `app/build/` without staging or requiring converter/semantic assets. It does not restart the development services. The upload proof uses its own Compose project and synthetic fixtures.

`ApiContractTest` emits responses using the actual Kotlin serializers into `app/build/contract-fixtures/`. The verifier checks those responses against OpenAPI and compares advertised formats with the adapter descriptors. The test uses nonempty graphs and search results; it does not rely on empty arrays passing a schema. Snapshot JSON is only envelope-checked by OpenAPI; the existing TypeScript snapshot validator owns full graph/details pair validation.

`HostedApiContractTest` compares the Editing API with the hosted service's controllers: it fails on a route the service answers that the contract does not describe, and on a described route that the service does not answer. Sign-out is answered by the security filters and is listed as such. The Workspace application's files and the invitation pages are pages, not API routes, and are not compared. `make qualify-hosted-foundation` and GitHub CI run it.

Negative checks cover missing scope/revision, unknown versions, duplicate original or physical graph bindings, package path traversal, duplicate or missing payloads, symlinks, changed checksums, unexpected credential fields, dependency drift, and invalid validation-success records.

## Dependency updates

`make prepare-app` and `make up` verify converter JAR hashes against the lock before staging. Semantic assets refresh from the configured source, independently of that lock. `make refresh-semantic-assets` publishes a complete content-addressed bundle and atomically switches its current pointer without rebuilding or restarting the app. Incomplete or changing copies leave the previous pointer intact. Checksums establish content integrity; syntax/SHACL execution is checked when an import runs.

Each accepted import resolves the pointer once, retains its profile's exact ontology/shape files, checks their hashes, and saves `semantic-manifest.json` plus `semantic-source.json` alongside `runtime-manifest.json`. Queued and historical imports therefore keep their original inputs when the source changes. The legacy lock's semantic hashes remain historical evidence; qualification locks still bind their own exact test inputs and do not block runtime refresh. A refreshed bundle is not automatically covered by older qualification results.

For an intentional **converter binary** update:

```sh
make lock-adapters
git diff -- config/adapters.lock.json
make verify-contracts
make verify-api-contracts
make verify-upload
```

Review the changed dependency hashes and qualification results together. The runtime manifest records the lock hash, preserving the exact selected dependency set alongside each retained runtime manifest.

Source checkout revisions and selected-file modification flags are recorded separately. They are observations, **not proof that an existing JAR was built from that revision**. A fresh checkout still needs the matching JARs and a current semantic source supplied via sibling builds/checkouts or explicit paths. Reproducible artifact distribution/build provenance and locks for future adapters remain P01 work. No sibling repository code is modified by this workflow.

## Compatibility coverage

| Area | Current evidence | Still required |
| --- | --- | --- |
| ArchiMate, BPMN, PlantUML | Three locked converter adapters; synthetic upload/conversion/validation/RDF4J checks | Broader source-feature coverage; BPMN/PlantUML remain converter subsets |
| Structurizr, Backstage, LeanIX | Separate dependency lock, positive/negative fixtures, configured mappings, identity checks and offline SHACL; see [qualification](converter-qualification.md) | Platform preflight/bundle policy, broader source features and platform upload journeys |
| TriG, N-Quads, Turtle, N-Triples, RDF/XML, JSON-LD | Six syntax import/export paths, explicit loss gates and [dataset-context/store/export proof](rdf-compatibility.md) under RDF4J 6.1.0 | Direct platform upload; remote-context policy; broader syntax coverage and alternate backends |
| RDF 1.2 | TriG/N-Quads dataset and Turtle/N-Triples graph probes, nested triple terms, directional literals and NativeStore recovery | JSON-LD/RDF/XML are gated; typed public query/MCP envelope and renderer projections remain |
| SHACL | [Pinned validation qualification](rule-qualification.md): representative real ArchiMate 3.2/4 and TIME shape cases, coverage, severity and explicit feature gates | Broader constraint coverage; hosted runner and editable rules |
| Derivation | [Bounded CONSTRUCT subset](rule-qualification.md), real ArchiMate DR1/PDR1 probes, provenance, repeatability, source immutability and limits | Full rule behavior; TIME syntax/order migration; durable lineage and publication |

All 12 adapter descriptors live under `contracts/adapters/`. The verifier fails if a required family disappears from the matrix. A parser fixture passing does not make its format available in the upload UI.

## Contract boundaries and next implementation

The new dataset/run/package structures are **draft contracts**, not new HTTP services. The existing Kotlin prototype still uses `graph-manifest.properties` and immutable import IDs. Migrating those imports into a tenant-aware registry is a later step; this change does not rewrite their RDF or graph bindings.

Dataset registry manifests contain deployment-local graph bindings. They are not portable dataset export packages. A future exporter must remove/rebind physical storage information. An external-live manifest records an observation and connection reference, not an immutable RDF snapshot; it cannot contain a canonical artifact. The draft run example covers a revision-bound dataset; richer live-query observation evidence remains to be specified.

The [synthetic package manifest](../contracts/examples/package/manifest.json) includes all four artifact kinds with real checksummed fixture payloads. The checker validates an already-extracted directory only. ZIP limits, dependency resolution/cycles, engine registration, native parameter/output schemas, authorization, draft publication and server-side import/export remain catalog-service work. Schema acceptance does not authorize or execute a package.

Finish the compatibility gaps above and the tenant API contract before treating M0/P01–P04 as complete. Then implement PostgreSQL metadata, tenant/workspace access and the first authenticated import/RDF-to-dataset journey.
