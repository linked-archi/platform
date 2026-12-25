# Linked.Archi Platform

Acquire architecture models and RDF, publish controlled datasets, and use them through queries, visualizations, validation, derivation and MCP. Model modification through modellers and other inputs is phase two.

**Status: local upload-and-explore prototype, new modular Vue workspace and verified RDF4J backend.** The Vue workspace uploads ArchiMate Exchange XML, BPMN and PlantUML to background converters, performs offline SHACL validation and loads each import into separate RDF4J graphs. Ready imports open an interactive relationship graph or capability map, alongside progress, validation results and original/RDF/report downloads. The new [Vue workspace](ui/README.md) adds a dataset library, reusable Cytoscape graph explorer, D3 capability treemap and report modules, local capability-view definition editing/import/export and standalone SVG/PNG/HTML exports. It uses the Linked.Archi palette, starts with in-memory synthetic examples and supports persistent local imports with progress/history and artifact downloads. Authentication, shared catalogs, production hardening and cloud deployment remain later work. This directory is an independent Git repository. The existing semantic assets, converters, old Navigator and la-gram remain separate projects; Navigator is no longer the UI baseline.

A separate converter proof verifies offline SHACL validation, graph/capability projection, RDF 1.2 round-trip fidelity, and graph-scoped SPARQL triple-term queries and update rollback in RDF4J MemoryStore. Both proofs use synthetic fixtures; see [discovery evidence](docs/discovery.md) for results and limits.

The graph explorer now also has a [portable RDF projector and standalone static host](ui/README.md#portable-graph-snapshots-and-standalone-explorer). Vue and static hosts share the same graph core and Cytoscape engine; portable snapshots add source views/occurrences, nesting, collapse and dependency/impact traversal. Imports now generate these snapshots automatically; the Vue workspace loads them directly, with searchable source views and import-wide entity search. Existing ready imports are backfilled from retained RDF when the app starts.

## Run locally

To start the **new Vue workspace**, run these commands from this platform directory (`tools/platform/linked-archi-platform`). Use Node 22.12+ on the 22.x line, or Node 24+:

```sh
npm run setup
npm run dev
```

`setup` installs the locked dependencies under `ui/`; the root npm commands delegate to that workspace. Open **http://127.0.0.1:5174/**. Synthetic examples need no backend. A Python `.venv` can stay active; this frontend uses Node/npm. Stop the dev server with Ctrl+C. If the port is occupied, use `npm run dev -- --port 5175` and open the URL printed by Vite.

Run UI checks from the same platform directory in another terminal:

```sh
npm run build
npm test
npm run check:boundaries
npm run test:browser
```

These are frontend checks; backend verification still uses the `make` targets below. Selecting **Import model** or **Local platform API** in Vue opens upload/history and ready imports from the backend, which must be started separately. Running directly inside `ui/` with `npm ci` and `npm run dev` also works. See [UI setup and verification](ui/README.md).

With Docker running, Compose v2 and Python 3 installed, start the app and RDF4J from this directory. The sibling ArchiMate, BPMN and PlantUML converter JARs and semantic assets must be available; see [prerequisites](docs/local-development.md#prerequisites-and-dependency-pins).

```sh
make up
```

Return to **http://127.0.0.1:5174/**, choose **Import model**, select ArchiMate Exchange XML, BPMN or PlantUML, then **Upload and convert** (up to 20 MiB). Follow progress and choose **Open graph** when ready. Native `.archimate` files must first be exported as Exchange XML. Re-importing preserves earlier imports. The older page at **http://127.0.0.1:18082/** remains an ArchiMate-only client. See [formats, storage and instructions](ui/README.md#import-archimate-bpmn-and-plantuml).

In Vue, open **Relationship graph** for a ready import. Search updates the graph and entity list as you type; selecting an entity loads its neighbourhood. **Context → Find a source view** filters a visible list of imported diagrams. Views with coordinates use source positions; generated network layouts remain available. Existing imports are backfilled from retained RDF without reconversion. The capability map shows explicit Composition/Aggregation hierarchy without invented maturity scores.

Startup checks Docker with a 15-second timeout, packages locked converter binaries into the app image and refreshes semantic assets from the configured source into a read-only mounted bundle. Override the app port with `PLATFORM_PORT=18083 make up`. RDF4J's separate endpoint defaults to port 18080; `RDF4J_PORT=18081 make up` changes only that port. Its `/size` endpoint is a statement count, not the upload page. Both services bind to loopback; this prototype has no sign-in and is intended for trusted test models.

Semantic assets are dynamic. Meta is written in its module repositories, checked out beside `meta-index` in the workspace's `meta/` folder; `make meta-assets` has `meta-index` assemble them into `.local/meta-assets`, every file at its published path. After a change to Meta, run `make meta-assets refresh-semantic-assets`; use `SEMANTIC_ASSETS=/path/to/tree make refresh-semantic-assets` for another directory with that layout. New imports use the refreshed ontologies/shapes without an app rebuild or restart, and retain their exact files and hashes. Existing imports keep their original validation evidence. Run `make up` once when upgrading to this implementation to install the mount and updated app. See [semantic refresh](docs/local-development.md#refresh-semantic-assets) for the scope and remaining connector work.

Check the complete upload/conversion workflow in a separate disposable project:

```sh
make verify-upload
```

Run the isolated HTTP/NativeStore verification with Java 25, a built converter JAR and Python 3 available:

```sh
make verify
```

The run preserves the converter's 157 canonical statements plus 37 synthetic/state statements across 13 contexts, and removes its disposable containers and volumes. It does not touch the development repository.

Stop the development service while retaining its data with `make stop`. The first builds download the checksum-pinned RDF4J WAR and digest-pinned Tomcat/JDK images, plus Ubuntu packages for `curl` and certificates. See [local development](docs/local-development.md) for prerequisites, overrides, proof stages and retained evidence.

## Hosted identity and workspaces

The Spring Boot `hosted/` service signs users in through OIDC and signs them out, at the identity provider
too, accepts the keys that a workspace's administrators issue to programs, and authorizes workspace metadata
with PostgreSQL memberships. Run `make qualify-hosted-foundation` with Java 25 and Docker to exercise the
authorization-code flow, sign-out, keys, role checks, tenant boundaries and durable audit. See
[Hosted foundation](docs/hosted-foundation.md).

To run it on one computer, with a database, a sign-in for development and a sample model, build its image
with `make hosted-image` and start the [starter](examples/starter/README.md) in `examples/starter/` with
`docker compose up --detach`.

An installation can add a stylesheet and a script of its own to the Workspace page, to give the Workspace
its name and screens of its own, and a page of its own can embed the Workspace
([Extend the Workspace page](docs/hosted-foundation.md#extend-the-workspace-page)). The starter's `shell/` is
such an extension, and its `own-ui/` such a page, to start from. The
[integrator's guide](docs/integrators-guide.md) walks through both, and a program that proposes a change with
a key.

## Documentation site

```sh
make docs
# Starts at http://127.0.0.1:8000/; tries the next port if busy.
# Choose a different starting port: make docs DOCS_PORT=8100
```

This creates an isolated documentation environment under `.local/docs-venv` on first use. `make docs-build` performs a strict MkDocs build into `.local/docs-site`. The site includes Mermaid runtime/module/import-flow diagrams, a [repository map](docs/repository.md), current guides and a separate planned-platform section. See [documentation maintenance](docs/documentation.md) for dependencies and diagram rendering.

The [Documentation workflow](.github/workflows/docs.yml) builds the site from `main` after every push and publishes it at <https://linked-archi.github.io/platform/>.

**Ports:** 5174 is the current Vue workspace; 18082 is its API plus the earlier static UI; 18080 is RDF4J; 8000 is documentation. The backend does not yet serve the Vue production build.

## Documents

- [Validation and derivation qualification](docs/rule-qualification.md): the bounded engine subset, pinned rule packs, TIME gates and `make qualify-rules`.
- [RDF dataset compatibility](docs/rdf-compatibility.md): graph mappings, lossless format subsets and `make verify-rdf-compatibility`.
- [Executable contracts and compatibility](docs/contracts.md): dependency pins, OpenAPI, draft schemas and `make verify-contracts` / `make verify-api-contracts`.
- [Converter qualification](docs/converter-qualification.md): `make qualify-converters`, supported Structurizr/Backstage/LeanIX subsets, retained mapping findings and integration gates.
- [Requirements baseline](docs/requirements.md): full V1 scope, phase-two boundary and testable acceptance criteria.
- [Capability inventory](docs/capability-inventory.md): what exists across the workspace, supported formats, reusable components and integration gaps.
- [Architecture](docs/architecture.md): modules, tenants, URLs, data model, graph manifests, execution and MCP integration.
- [Vue workspace and modules](docs/ui-modules.md): reference inspection, reusable package contracts, open-source boundaries and UI implementation sequence.
- [Publishing npm packages](docs/npm-releases.md) lists package owners, release order and how to verify the published archives.
- [Catalog and package contract](docs/catalog-contract.md): editable query, visualization, validation and derivation definitions, revisions and import/export.
- [Local development](docs/local-development.md): upload a model, start/stop services and run the checks.
- [Local app](app/README.md): upload API, worker, persistent artifacts and prototype limits.
- [Deployment](docs/deployment.md): internal, DigitalOcean and AWS profiles, release and recovery.
- [RDF4J backend](docs/rdf4j.md): selected storage engine, repository configuration, transactions and verification gates.
- [Discovery evidence](docs/discovery.md): verified integration details and an executable conversion experiment.

## Proposed first release

The expanded V1 baseline was recorded on **14 October 2026**. A user signs into a tenant/workspace, uploads any currently supported converter input or RDF, or configures an integration. The platform retains source snapshots and immutable dataset revisions, then offers query and visualization workbenches, validation, derivation and read-only MCP against the same authorized graph manifests.

Queries, visualizations, validation rules and derivation rules have editable drafts, immutable published revisions, tests and import/export packages. V1 presentation editing changes layouts and definitions; derivation writes separate traceable output graphs. Changes to model elements, relationships and semantic view content, including modeller integration and collaboration, belong to V2.

```mermaid
flowchart LR
    User[Browser] --> Web[Portal and authenticated API]
    Web <--> Identity[OIDC identity provider]
    Web <--> Database[(PostgreSQL: tenancy, registry, catalogs, jobs)]
    Web --> Store[(RDF4J tenant repositories)]
    Web <--> Objects[(Persistent artifacts)]
    Database <--> Worker[Acquisition and execution workers]
    Worker <--> Objects
    Worker --> Store
    Converter[Versioned converter] --> Worker
    Assets[Current source semantic bundle] --> Capture[Per-import asset snapshot]
    Capture --> Worker
    Web --> Views[Query and visualization workbenches]
    Agents[AI clients] --> MCP[MCP service]
    MCP --> Web
```

The selected managed RDF backend is **Eclipse RDF4J**, replacing the earlier QLever candidate. The proposed shared deployment uses a repository per tenant, an authorized query gateway, PostgreSQL metadata/jobs and filesystem or S3-compatible artifacts. Existing SPARQL endpoints can be registered for live reads or snapshot acquisition. The same application release targets internal Compose, a DigitalOcean Droplet and AWS EC2 initially; managed-service variants can follow measured needs. See [architecture](docs/architecture.md) and [deployment](docs/deployment.md).

RDF4J 6 documents RDF 1.2 triple terms and SPARQL 1.2 support. The verified server and HTTP-harness baseline is **6.1.0 on Java 25**; the existing converter and passing MemoryStore proof use **6.0.0**. The [backend document](docs/rdf4j.md) separates those versions, the tested transport/recovery cases and the remaining operational checks. No cloud service has been deployed. The [QLever evaluation](docs/qlever.md) is retained as a superseded decision record.

## Run the converter and MemoryStore proof

Requires Java 25 and the released ArchiMate converter. From this project directory:

```sh
make converters meta-assets
JAVA_BIN=/path/to/java25/bin/java sh scripts/verify-converter.sh
```

`make converters` fetches the JARs of the converters' release the platform pins into `.local/converters/`, checked against the release's checksums, and `make meta-assets` assembles Meta into `.local/meta-assets`. Override `CONVERTER_JAR` and `SEMANTIC_ASSETS` for another build or layout. It uses temporary files and cleans them up. The synthetic fixture contains four capabilities, a capability with two parents, a disconnected application component and one diagram. See [discovery evidence](docs/discovery.md) for verified results and remaining limits.

## Decisions needed

The implementation can start with synthetic tenants and fixtures. The first work is to pin component revisions, qualify RDF/rule compatibility and commit the API/manifest/package contracts, then build the tenant and durable-publication foundation.

Actual identity provider, pilot sources/graph IRIs, deployment accounts/regions/domains, workload, retention and recovery objectives are deployment inputs, needed before the environment they concern is qualified. Credentials belong in deployment secret storage. This planning baseline does not make the full platform implemented or deployed.

## JVM build (Gradle + Kotlin)

From this directory with JDK 25 installed:

```sh
./gradlew :app:test :app:shadowJar :integration:shadowJar
```

[GitHub CI](.github/workflows/ci.yml) runs the app tests, application JAR build, contract checks and strict
documentation build on pull requests and pushes to `main`. Beside them it runs `make verify-starter`, which builds
the hosted service's image and runs the [starter](examples/starter/README.md) on it, alone and with its page of
its own, and `make verify-app-image`, which tests the app and builds its JAR the way `make up` does, inside the
app's image. The local Git and RDF4J qualification is in
[Branch interoperability](docs/branch-interoperability.md).

No Maven installation or POM is required. The wrapper pins Gradle 9.3.0; the build pins Kotlin
2.3.21 and RDF4J 6.1.0. Existing `make up`, `make verify`, `make verify-upload` and
`make verify-api-contracts` commands use the Gradle build inside the pinned JDK container.
Run `./gradlew clean` once when upgrading an existing checkout, then refresh your IDE as a
Gradle project. Rule qualification remains a separate asset-dependent command:
`make qualify-rules`. See [JVM build and module diagram](docs/repository.md#jvm-build) for
artifacts, test reports and the qualification boundary.
