# Repository and current runtime

The [contracts and compatibility guide](contracts.md) covers `contracts/`, the dependency lock in `config/adapters.lock.json`, and the verification commands for future API and registry work.

Paths below are relative to the repository. In the Linked.Archi workspace, the folder that holds the projects' checkouts beside each other, it is at `tools/platform/linked-archi-platform`. This page describes what runs today: the [hosted service](hosted-foundation.md), and the upload prototype, which is separate from it. The [target architecture](architecture.md) describes the larger platform that is planned.

## Directory map

```text
linked-archi-platform/
├── package.json                 Root commands delegating to ui/
├── Makefile                     Backend, verification and documentation commands
├── gradlew / gradlew.bat        Checksum-pinned Gradle 9.9.4 wrapper
├── settings.gradle.kts          app, hosted, integration and qualification:rules modules
├── build.gradle.kts             Kotlin 2.4.21, Java 25, common JVM test/package settings
├── gradle.properties            RDF4J version, the JARs' version and build JVM settings
├── gradle/                      The wrapper's pin, and the script that puts the libraries' licences into the JARs
├── third-party/                 Licence texts of the Java libraries and npm packages that ship none
├── CHANGELOG.md                 What changed for those who run the platform, work in it or build on it
├── RELEASING.md                 How a release is made
├── compose.yaml                 App and RDF4J containers and named volumes
├── containers/                  Container builds and health checks; hosted.Dockerfile is the hosted service's image
├── config/                      Runtime pins and RDF4J repository configuration
├── hosted/                      The hosted service: sign-in, workspaces, members, access, and the routes over the models
│   └── src/main/resources/      Its settings, the database's migrations and the pages it serves
├── model-codec/                 Node program that reads, validates, merges and writes models with the kernel
├── contracts/                   API descriptions, JSON Schemas and synthetic examples
├── app/
│   ├── build.gradle.kts         Kotlin API application and executable JAR
│   └── src/main/
│       ├── kotlin/org/linkedarchi/platform/   The prototype's routes, imports, snapshots and RDF access
│       │   └── editing/         Model stores in Git and RDF4J, change sets, reviews and merges, used by the hosted service
│       └── resources/web/       Earlier static upload/graph interface on 18082
├── ui/
│   ├── apps/portal/             Current Vue workspace on 5174
│   ├── apps/explorer-static/    Framework-independent standalone graph host
│   ├── packages/                Reusable contracts, adapters and visualizations
│   ├── tests/                   Unit tests
│   └── scripts/                 Browser checks and module-boundary checks
├── projectors/graph-projector/   Python RDF → graph.json + details.json projector
├── integration/                 Kotlin RDF4J HTTP/persistence verification harness
├── qualification/rules/         Isolated Kotlin validation/derivation qualification
├── examples/starter/            The hosted service on one computer: Compose, a development sign-in, a sample model, the page's extension, a page of one's own
├── fixtures/                    Synthetic verification inputs
├── scripts/                     Runtime preparation, verification and docs hooks
├── docs/                        Canonical MkDocs pages and diagrams
├── mkdocs.yml                   Site navigation, theme and Mermaid configuration
├── requirements-docs.txt        Pinned documentation dependencies
└── .local/                      Ignored staging, docs build and verification evidence
```

Imported models are stored in Docker volumes, not committed under `fixtures/`, `ui/` or `docs/`. `.local/` is ignored runtime/build material and is excluded from the documentation site.

## JVM build

The platform uses one Gradle multi-project build with Kotlin DSL. Main code lives under
`src/main/kotlin`; the existing Java/JUnit tests remain regression checks under `src/test/java`.
The wrapper downloads a checksum-pinned Gradle distribution. Kotlin and Shadow plugin versions
are pinned in the root build; `gradle.properties` pins the RDF4J BOM. JDK 25 is required locally.
The JARs' version is `0.0.0-SNAPSHOT`, unless a build passes another one with `-Pversion`.
The selected versions support that runtime: [Gradle compatibility](https://docs.gradle.org/9.9.4/userguide/compatibility.html)
and [Kotlin Gradle compatibility](https://kotlinlang.org/docs/gradle-configure-project.html). For Kotlin 2.4.21,
Kotlin's page lists Gradle versions up to 9.7.0. Gradle 9.9 is newer, but it is tested with Kotlin 2.4.21 and compiles
its build scripts with it.

```mermaid
flowchart TD
    Wrapper[Gradle wrapper / Kotlin DSL] --> App[":app — Kotlin HTTP API and workers, model stores"]
    Wrapper --> Hosted[":hosted — the hosted service"]
    Hosted -->|project dependency: model stores, change sets, reviews| App
    Hosted --> HostedJar[Executable hosted JAR]
    HostedJar --> HostedImage[Hosted service's image]
    Jar -->|operator's import tool| HostedImage
    Wrapper --> Proof[":integration — Kotlin HTTP proof"]
    Wrapper --> Rules[":qualification:rules — Kotlin rule qualification"]
    Proof -->|project dependency: mapping and comparison| App
    App --> AppTests[Existing Java/JUnit regression tests]
    Rules --> RuleTests[Java/JUnit tests with staged semantic assets]
    App --> Jar[Executable application JAR]
    Proof --> ProofJar[Executable integration JAR]
    Jar --> Container[App Docker image]
    ProofJar --> ProofContainer[Disposable proof Docker image]
```

From the platform root:

```sh
./gradlew :app:test :app:shadowJar :integration:shadowJar
make verify-api-contracts       # The app tests that start no git program, in the pinned JDK container + schema validation
make verify-app-image          # The app tests that need no Node, and the app's JAR, inside its image; CI runs it too
make release-files VERSION=0.0.0-SNAPSHOT # The hosted service's image for amd64 and arm64, and the files of a release
make record-rule-qualification # Separate hash-checked, asset-dependent qualification
make verify                    # Isolated HTTP, restart, kill and cold-restore proof
make verify-upload             # Isolated three-format import proof
```

Application output is `app/build/libs/linked-archi-app.jar`; the proof is
`integration/build/libs/rdf4j-http-proof.jar`. Test XML and HTML live under each module's
`build/test-results/test/` and `build/reports/tests/test/`. API fixtures are in
`app/build/contract-fixtures/`. Shadow merges RDF4J service descriptors so packaged JARs retain
parser/writer/query discovery. Docker builds use the same wrapper with the digest-pinned
`BUILD_JDK_IMAGE` from `config/runtime.env`; Maven is no longer required.

The app's and the hosted service's JARs hold in `META-INF/` the platform's `LICENSE` and `NOTICE`, and
`third-party-licences.txt`, which lists the libraries the JAR bundles with their licences.
`gradle/third-party-licences.gradle.kts` writes that list. In the hosted service's image,
`model-codec/third-party-licences.mjs` writes the same list for the model codec's npm packages. If a new
library or package ships no licence text, the build fails and says where to add one, unless it is under
the Apache License 2.0.

Rule tests need semantic assets. Ordinary Gradle builds skip that suite unless `RULE_ASSETS`
is set. Use `make qualify-rules` for the bounded, hash-checked run; a plain `./gradlew build`
is **not** rule qualification evidence. Its separate lock includes build scripts and wrapper
hashes, and its runner rejects missing, skipped or failed cases.

After switching an existing checkout from Maven, run `./gradlew clean` once and refresh the
IDE's Gradle project import. Old ignored `target/` files are historical output and are not read
by current verification commands. The archived `spikes/VerifyDataset.java` remains a historical
source-file experiment; it is not part of the Gradle build or runtime.

## Current processes and ports

### The hosted service

```mermaid
flowchart LR
    Browser[Browser] --> Proxy[HTTPS reverse proxy]
    Program[Program with a key] --> Proxy
    Proxy --> Service["Hosted service / Java 25<br/>port 8080 of its container"]
    Browser -->|sign-in| Identity[Identity provider]
    Service -->|OpenID Connect| Identity
    Service --> Codec["Model codec<br/>Node child process"]
    Service --> Database[("PostgreSQL<br/>workspaces, access, names and settings,<br/>metamodel sets, audit")]
    Service -->|git child process| Git[("Git model store<br/>in the data volume")]
    Service -->|HTTP| RDF[("RDF4J server<br/>for models that are kept there")]
    Service -->|SSH| Host["Git host<br/>for models that are bound to it"]
```

The service's image (`containers/hosted.Dockerfile`, `make hosted-image`) listens on port 8080 inside its container. The [starter](../examples/starter/README.md) publishes it on `127.0.0.1:8080` and its development identity provider on `127.0.0.1:8081`, with PostgreSQL inside the Compose network only. It has no reverse proxy, RDF4J server or Git host.

### The upload prototype

```mermaid
flowchart LR
    Browser[Browser] --> Vue["Vue workspace / Vite<br/>127.0.0.1:5174"]
    Vue -->|"same-origin /api proxy"| App["Kotlin API / Java 25<br/>127.0.0.1:18082"]
    Browser -->|"earlier interface"| Old["Static HTML and JavaScript<br/>served by the Kotlin app"]
    Old --> App
    App -->|HTTP repository client| RDF["RDF4J Server / NativeStore<br/>127.0.0.1:18080"]
    App --> Import["Import worker<br/>converter and validator child JVMs"]
    App --> Snapshot["Snapshot worker<br/>Python projector child process"]
    Import --> Artifacts[(app-data volume)]
    Import --> RDF
    Snapshot -->|reads canonical RDF; writes JSON pair| Artifacts
    App -->|reads metadata and artifacts| Artifacts
    RDF --> Store[(rdf4j-data volume)]
    Browser --> Docs["MkDocs documentation<br/>127.0.0.1:8000"]
```

The workers run inside the app container; they are not separate Compose services. Vite and MkDocs run as host development processes. Inside the Docker network the app connects to `http://rdf4j:8080/rdf4j-server`; host port 18080 is a separate published binding. Changing `RDF4J_PORT` does not change the internal service address. The optional standalone explorer uses port 5175 by default and can run without the API or RDF4J once its JSON files exist.

The earlier interface is in `app/src/main/resources/web/`. The new interface is in `ui/apps/portal/`. Keeping both explains why 18082 and 5174 show different pages while using the same imported models. Production serving of the Vue build under the API origin remains a deployment task.

## Where to make a change

| Change | Main files or module |
| --- | --- |
| Workspace navigation, source selection, dataset panels | `ui/apps/portal/src/App.vue` |
| Upload/history controls | `ui/apps/portal/src/ImportPanel.vue` |
| API proxy and development port | `ui/apps/portal/vite.config.ts` |
| Graph controls, source-view list, fullscreen and entity search | `ui/packages/graph-view/src/GraphView.vue`, `EntitySearch.vue` |
| Traversal, filtering, containment and source occurrences | `ui/packages/graph-core/src/` |
| Cytoscape layouts, rendering and graph image exports | `ui/packages/graph-engine/src/` |
| HTTP requests and snapshot loading | `ui/packages/view-adapters/src/prototype.ts` |
| Portable graph contracts and pair validation | `ui/packages/view-contracts/src/` |
| RDF-to-JSON projection and relationship rules | `projectors/graph-projector/src/linked_archi_graph/` |
| HTTP routing | `app/src/main/kotlin/org/linkedarchi/platform/LocalPlatformApp.kt` |
| Conversion and validation lifecycle | `ImportService.kt` in the same Kotlin package |
| Automatic snapshots and startup backfill | `GraphSnapshots.kt` |
| Graph manifests, RDF4J loading and reads | `RdfStore.kt` |
| Bounded semantic views and import-wide search | `ModelViews.kt` |
| The Workspace page, its stylesheet and script, an integrator's folder, `delivery.json` | `hosted/src/main/kotlin/org/linkedarchi/platform/hosted/HostedWorkspaceDelivery.kt`, `WorkspaceExtensionFolder.kt`, `hosted/src/main/resources/workspace-delivery/` |
| Sign-in and sign-out of the hosted service, the page that sign-in lands on, the signed-out page, the page of a sign-in that did not succeed, the answer to a request without a session | `hosted/src/main/kotlin/org/linkedarchi/platform/hosted/HostedPlatformApp.kt`, `HostedSignOut.kt`, `HostedSignInHandler` in `HostedInvitationPages.kt` |
| The hosted service's image | `containers/hosted.Dockerfile`, its pins in `config/runtime.env` |
| The starter installation | `examples/starter/` |
| What a release holds, and how it is tested and published | `scripts/release.py`, `.github/workflows/release.yml`, `RELEASING.md` |
| Current runtime documentation | This page, [hosted foundation](hosted-foundation.md) and [local development](local-development.md) |
| Planned connectors, catalogues and MCP service | [Target architecture](architecture.md) |

## Portable visualization modules

```mermaid
flowchart TD
    Portal[Vue portal] --> Adapter[view-adapters: platform HTTP and snapshots]
    Portal --> Host[graph-view: Vue controls]
    Portal --> Cap[capability-map: D3 views]
    Portal --> Report[report-view]
    Host --> Core[graph-core: filtering and traversal]
    Host --> Engine[graph-engine: Cytoscape and exports]
    Static[Standalone static host] --> Core
    Static --> Engine
    Engine --> Core
    Adapter --> Contracts[view-contracts: types and validation]
    Core --> Contracts
    Cap --> Contracts
    Report --> Contracts
    RDF[Explicit RDF input] --> Projector[Python graph projector]
    Projector --> Pair[graph.json and details.json]
    Pair --> Adapter
    Pair --> Static
```

The portal owns platform IO. The Vue graph host accepts callbacks for remote search and neighbourhood loading; the graph core and renderer know neither API URLs nor tenants. Both hosts use the same graph core and engine. The contracts, graph core, graph engine, graph view, capability map and report view are [published on npm](npm-releases.md). The adapters and the two apps are used in this repository only.

## Import to exploration

```mermaid
sequenceDiagram
    actor User
    participant Vue as Vue workspace
    participant API as Kotlin API and import worker
    participant RDF as RDF4J
    participant Assets as Current semantic bundle
    participant Files as app-data
    participant Projector as Snapshot worker
    User->>Vue: Upload model
    Vue->>API: POST /api/imports with original bytes
    API->>Assets: Resolve current bundle once
    API->>Files: Retain source, exact profile assets, hashes and metadata
    API-->>Vue: 202 with import ID
    API->>Files: Convert to canonical TriG and validate offline
    API->>RDF: Publish scoped contexts and verify dataset
    API->>Files: Mark import ready
    API->>Projector: Queue derived snapshot
    Projector->>Files: Read canonical TriG including views
    Projector->>Files: Atomically publish matching graph/details pair
    Vue->>API: Read capabilities and snapshot status
    Vue->>API: Fetch graph.json and details.json
    API-->>Vue: Matching snapshot identity and source-view geometry
    User->>Vue: Type a search
    Vue->>Vue: Filter visible graph and lists from snapshot
    Vue->>API: Debounced import-wide search
    User->>Vue: Select an entity
    Vue->>API: Fetch rooted neighbourhood
    API->>RDF: Read only this import's semantic contexts
    API-->>Vue: Bounded neighbourhood with scope warnings
```

Import readiness and snapshot readiness are separate. A snapshot failure leaves the ready import and its RDF unchanged. At startup, missing snapshots for ready imports are rebuilt from retained canonical RDF; users do not need to upload the original model again. Only snapshot files are derived for this upgrade.

## What is persisted

The hosted service keeps its data in PostgreSQL and in its model store. [Back up and
restore](hosted-foundation.md#back-up-and-restore) lists what is in each, and [PD-28](decisions.md#pd-28) says what
belongs where.

The upload prototype keeps its data here:

| Location | Contents | Lifecycle |
| --- | --- | --- |
| `app-data:/var/linked-archi/imports/{id}/` | Original source, `model.trig`, reports when emitted, logs, metadata, runtime/graph manifests, retained semantic files and source/hash manifests | Retained across container restart/rebuild |
| `…/graph-snapshot-v1/` | Matching `graph.json` and `details.json` | Derived from canonical RDF; both published together |
| `rdf4j-data:/var/rdf4j` | NativeStore statements and repository configuration | Owned by RDF4J; accessed by the API over HTTP |
| Browser memory | Synthetic examples, loaded projections and manually opened snapshots | Recreated or cleared on reload |
| Browser local storage | Navigation preference and saved capability-view definitions | Local to that browser |
| `.local/semantic-assets/` | Current source bundle and previous content-addressed bundles | Read-only app bind mount; refresh without rebuilding the image |
| `.local/` | Prepared converter binaries, synthetic test evidence and documentation build | Development artifacts, not the live model store |

The default repository is `linked-archi`. Stored contexts use `https://model.localhost/imports/{importId}/graphs/{index}`. `graph-manifest.properties` maps those contexts to canonical graph IRIs. Re-imports receive new import IDs and graph sets even when semantic element IRIs are the same. JSON snapshots are display projections, not a replacement for the canonical RDF.

## Scope and limits

The snapshot reader accepts up to 100,000 elements and 300,000 relationships with a 64 MiB limit per JSON file. Drawing starts at 100 elements and is capped at 500 elements/occurrences and 1,000 edges. Server neighbourhood/capability responses are separately capped at 500 nodes and 1,500 edges; import search returns up to 25 matches. These are different limits: a bounded drawing does not mean only 100 entities were imported.

These are limits of the upload prototype, which the `compose.yaml` of this repository runs with RDF4J. The prototype has
no sign-in and no access control. The [hosted service](hosted-foundation.md) has both, and does not read the prototype's
imports. Connectors that acquire models, shared catalogues and a hosted MCP service are planned.
