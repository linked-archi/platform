# Local platform development

The Vue workspace on 5174 provides the current upload, graph, capability-map and report UI. The Kotlin app on 18082 provides the API, an earlier static UI, an import/conversion/validation worker and a separate snapshot worker. See the [repository and runtime map](repository.md) for directories, ports and Mermaid diagrams. RDF4J Server 6.1.0 runs on Tomcat 11 and Java 25 with a persistent NativeStore repository. Both prototype ports bind to loopback. The [hosted service](hosted-foundation.md) is separate from this prototype, and the [starter](../examples/starter/README.md) runs it on one computer.

Local startup and the isolated HTTP/NativeStore proof have passed. `RDF4J_PORT=18081 make up` started an empty repository, and `make verify` completed term/query checks, transactions, clean restart, recovery after a fresh acknowledged commit followed by `SIGKILL`, and cold restore into a separate volume. All stages retained 157 canonical statements plus 37 synthetic/state statements across 13 contexts. Test resources were removed successfully; the development repository stayed healthy and unchanged. The separate RDF4J 6.0.0 converter/MemoryStore proof also passed. See [discovery evidence](discovery.md) for exact results and remaining checks.

## Prerequisites and dependency pins

Starting the app requires a running Docker engine, Docker Compose v2 or newer, Python 3 and `make`, plus the released ArchiMate, BPMN and PlantUML converter JARs and semantic assets. `make converters` fetches the JARs of the converters' release the platform pins (`RELEASE` in `scripts/converter_release.py`) from [linked-archi/converters](https://github.com/linked-archi/converters/releases) into `.local/converters/<version>/`, and puts the folder in place only when every JAR matches the release's `SHA256SUMS`. `make up` stages the locked JARs under `.local/runtime` for the app image and refreshes selected offline ontologies/shapes/licenses under `.local/semantic-assets`. Compose mounts the semantic bundle directory read-only; its content is independent of the image. Conversion then runs in the container; uploading a model does not require Java on the host.

The separate RDF4J HTTP proof (`make verify`) additionally requires Bash, `shasum` and Java 25 on the host because that proof invokes the converter directly. Gradle and the HTTP client run inside the proof image. The upload proof (`make verify-upload`) uses the packaged converter and needs no host Java.

The public pins are in [config/runtime.env](../config/runtime.env): RDF4J 6.1.0, the server WAR's SHA-256, and Tomcat/JDK image digests. The first service build downloads the WAR from Maven Central and rejects a checksum mismatch. It also installs `curl` and `ca-certificates` from Ubuntu repositories; those package versions are not individually pinned. The first proof build downloads Gradle and JVM dependencies. Network access and space for images, disposable repositories and backup evidence are required.

The default converter JARs are the release's, under `.local/converters/<version>/`. Set `CONVERTER_JAR`, `BPMN_CONVERTER_JAR` or `PLANTUML_CONVERTER_JAR` to use other builds, such as a converters checkout's, and `SEMANTIC_ASSETS` to select another tree with Meta's layout. Converter JAR hashes must match `config/adapters.lock.json`, which also records the release and source revision they came from. Semantic content is refreshed and hashed per bundle; its source revisions are recorded as provenance, not enforced as a runtime lock. `JAVA_BIN` selects Java 25 for the separate HTTP proof; that script otherwise uses Homebrew's `/opt/homebrew/opt/openjdk@25/bin/java` when present, then `java` from `PATH`.

```sh
JAVA_BIN=/path/to/java25/bin/java CONVERTER_JAR=/path/to/archimate2linkedarchi.jar make verify
```

The HTTP harness consumes the converter's emitted RDF. It does not upgrade the converter's separately pinned RDF4J 6.0.0 libraries or replace the offline SHACL check.

## Start and stop

| Address | What runs there | Start command |
| --- | --- | --- |
| <http://127.0.0.1:5174/> | The Vue workspace: imports, graphs, capability maps and reports | `npm run dev` |
| <http://127.0.0.1:18082/> | The backend: the `/api` routes and the earlier static upload page | `make up` |
| <http://127.0.0.1:18080/rdf4j-server/repositories/linked-archi> | The RDF4J repository's endpoint, not a page to open | `make up` |

The Vue workspace passes its requests for `/api` to port 18082, so it and the earlier page show the same imports. The
backend does not serve the Vue workspace: port 18082 shows the earlier page only.

For the new Vue workspace, run `npm run setup` and `npm run dev` from the platform directory, then open `http://127.0.0.1:5174/`. These commands use Node/npm and do not require the backend for synthetic examples. For persistent imports, start the backend below and choose **Import model** in Vue; it supports ArchiMate Exchange XML, BPMN and PlantUML. Stop with Ctrl+C; use `npm run dev -- --port 5175` if that port is occupied. See the [UI README](../ui/README.md) for tests and connection options. The commands below start the separate upload API and RDF4J services.

Run these commands from the root of the repository:

```sh
make up
```

This checks Docker with a 15-second timeout, prepares the converter/assets, builds the app and RDF4J images, starts both services and waits for health. Return to **http://127.0.0.1:5174/** for the current workspace:

1. Choose **Import model**, select the input format and choose a source file, up to 20 MiB. Export native `.archimate` models as Open Exchange XML first.
2. Follow queued → converting → validating → loading → ready.
3. Open **Relationship graph**, inspect source views or search for an entity. Original/RDF/report downloads are available in import history.
4. Use capability maps or reports for the same selected import.

The earlier ArchiMate-only page remains available at **http://127.0.0.1:18082/**. It uses the same imported data but does not contain the new Vue graph controls. The Vue dev server and backend start independently. Run `make docs` for this documentation on port 8000.

Previously completed imports in the history can be explored immediately after rebuilding the app. Opening a view reads that import's existing semantic graphs from RDF4J; it does not rerun conversion or validation. Uploading the same source again creates a separate import, and opening the old card continues to show the old version even when both imports share element IRIs. Failed or unfinished imports have no explorer action. A ready but nonconforming model remains inspectable with its validation status and report visible.

Use `PLATFORM_PORT` to change the page's port. `RDF4J_PORT` changes only the separate SPARQL service:

```sh
PLATFORM_PORT=18082 RDF4J_PORT=18081 make up
```

`make logs` follows the service logs. Stop it with:

```sh
make stop
```

The app's `app-data` volume preserves import history and artifacts; RDF4J's separate volume preserves imported statements. Stopping or rebuilding keeps both. RDF4J Server alone owns its data volume. Its startup script installs repository configuration only for a new repository, preserving existing configuration. See the [local app contract](../app/README.md) for interrupted-job behavior and prototype limits.

RDF4J's default repository URL is `http://127.0.0.1:18080/rdf4j-server/repositories/linked-archi`. It expects a SPARQL query; `/size` returns the statement count. A response of `0` means an empty database, not a missing upload form. Use the app URL above to upload.

## Refresh semantic assets

After a change to Meta:

```sh
make meta-assets refresh-semantic-assets
# Or select another source directory with the same layout:
SEMANTIC_ASSETS=/path/to/tree make refresh-semantic-assets
```

`make up` and `make prepare-app` also refresh assets. On the first upgrade to this implementation, run `make up` to rebuild the app and install the bind mount. Subsequent semantic-only refreshes need no restart or converter rebuild. The standalone refresh command does not check converter binaries.

The default source is `.local/meta-assets`. `make meta-assets` has `meta-index` assemble the Meta module checkouts beside it in the workspace's `meta/` folder, each module under its folder of the published layout (`core/`, `modelingLanguages/archimate/`, and so on) with its licence notice, and records the revision each module was read at in `modules.json`. Assembly reads the modules' current working-tree files, including local edits; it does not fetch/pull Git or change those repositories. Only the runtime profiles' selected ontology, shape and licence files are staged, and the bundle's manifest names the revisions they came from. Arbitrary new rules or files are not automatically executed. Configured Git/HTTPS acquisition and scheduled refresh are planned connector work.

```mermaid
flowchart LR
    Source[Assembled Meta tree] --> Stage[Copy and verify selected assets]
    Stage --> Bundle[Bundle identified by content hash]
    Bundle --> Current[Atomically switch current pointer]
    Current --> Capture[New import captures exact profile files]
    Capture --> Validate[Offline validation with retained files]
    Old[Earlier import snapshot] --> History[Original results and provenance retained]
```

Bundles live in `.local/semantic-assets/bundles/{hash}` with `current` pointing to the selected bundle. A failed or incomplete copy leaves the existing pointer intact. Old bundles are retained; automatic garbage collection is not implemented. Checksums verify copying, not semantic correctness: malformed or incompatible shapes can fail a subsequent validation job.

Each import retains its selected files in `app-data:/var/linked-archi/imports/{id}/semantic-assets/`, plus `semantic-manifest.json` (bundle and file hashes) and `semantic-source.json` (source observation). These files are currently operator-visible retained artifacts, not additional download API routes. Back them up with the rest of `app-data`; retain the configured source/bundle directory for future imports as well.

Refreshing affects **new imports**. It does not rewrite existing RDF, reclassify an existing graph, rerun completed validations, or change queued jobs. Re-import to validate with the latest assets today. Explicit revalidation, dependency freshness indicators and scheduled source updates remain platform work. Qualification reports still describe their recorded versions; refresh alone does not requalify new content.

## What the visualizations represent

The overview is a generated semantic network. Source views with core-vis geometry preserve recorded occurrence positions; full notation symbols, styles and source connection routes are not reproduced. Diagram geometry, folders, provenance resources and direct-triple shortcuts do not become extra architecture nodes or duplicate visible relationships.

- The graph displays explicitly typed `arch:Element` resources and qualified relationships with unique `arch:source` and `arch:target` endpoints. Direction, relationship identity, parallel relationships, self-loops and isolated elements are preserved. Relationships with invalid or unavailable endpoints are omitted with an explicit warning.
- The capability map selects explicit ArchiMate 3.2 `am:Capability` instances. Composition and aggregation between capabilities run from parent source to child target, retaining their distinct types. No subclass reasoning or capability inference from labels, folders or geometry is performed.
- Shared capabilities retain all recorded parents. Repeated references open the same concept details; cycles appear as finite diagnostic groups rather than recursive nesting. Disconnected capabilities remain visible, and models with no capabilities show an explanatory empty state. No maturity, cost or heat-map values are fabricated.
- Vue loads the richer graph snapshot, then draws 100 elements initially (up to 500 elements and 1,000 relationships). Server neighbourhood/capability responses remain bounded to **500 nodes and 1,500 relationships**, with totals and truncation warnings. Typing filters the loaded graph immediately; debounced entity search checks the entire selected import. Hierarchy diagnostics cover the displayed subset. See [snapshot and drawing limits](repository.md#scope-and-limits).

Vue reads the app-owned `/snapshot`, `/graph.json`, `/details.json`, `/search`, `/graph` and `/capabilities` routes under `/api/imports/{id}`. It never connects to RDF4J directly. The earlier static UI uses only the bounded graph/capability projections. The app chooses the stored semantic graph set from the import's immutable manifest. The graph API additionally accepts an element IRI as `root` and `depth=1`, `2` or `3`; neighbourhood expansion follows relationships in either direction while preserving each returned edge's original direction. Rooted responses distinguish matching `totals` from complete `modelTotals`. Capability maps take no query parameters. These local version-scoping checks are not a substitute for the workspace authorization still to be implemented.

## If startup fails

If `make up` reports that the Docker engine did not respond, the failure occurs before the image build or RDF4J startup. Open Docker Desktop on macOS and wait for its engine to become ready. `docker info` must succeed before retrying `make up`; changing `RDF4J_PORT` cannot fix an unavailable engine. The bounded check is also available as `make check-docker`.

If the engine is ready but startup fails, inspect the build output and run `make logs`. Missing converter/assets are reported by `prepare-app.py` with the expected paths. For a port-allocation error, change `PLATFORM_PORT` for the app or `RDF4J_PORT` for the store. Existing volumes are preserved on failure.

## Verify the upload workflow

```sh
make verify-upload
```

This starts a separate app/RDF4J project on ephemeral loopback ports. It checks the upload API, rejects invalid XML/DTDs/oversized/cross-origin requests and external PlantUML includes, converts and validates actual ArchiMate/BPMN/PlantUML fixtures, verifies independent graph sets on repeated uploads, retains nonconforming models with their reports, rejects incomplete conversions and checks history/downloads after app restart. It also refreshes a private semantic-source copy while the app stays running, proves that the next import captures it and that the previous import retains its original files. It leaves the development workspace alone.

The proof also checks graph and capability JSON against the converter-produced RDF: five graph elements, four capabilities, four directed qualified relationships, an isolated application component and a shared capability with two parents. It tests rooted graph queries, invalid read parameters, same-IRI imports with different labels, empty and cyclic capability maps, and view isolation through app restart and interrupted-publication cleanup. It does not substitute hand-authored RDF or mocked API data for converter output. Once an import is ready, these read checks reuse it rather than reconverting before each assertion.

Evidence is retained under `.local/upload-proofs/run.*`. Successful runs remove their own test containers and volumes; failed runs preserve evidence and attempt to stop their resources. `KEEP_UPLOAD_PROOF=1 make verify-upload` retains a successful test project for browser inspection; its project name and URL are recorded in the evidence directory.

The 2026-09-29 run `.local/upload-proofs/run.v9bwyuui` passed, followed by a real Chrome upload/download check. Its retained test resources were then removed. The [discovery record](discovery.md) separates this upload evidence from the RDF4J-only persistence proof below.

### Verify the current Vue workspace

```sh
npm test
npm run build
npm run check:boundaries
npm run test:browser
npm --prefix ui run test:portable
```

The portable check also needs Python/PyOxigraph; see the [Vue guide](../ui/README.md#verify-portability). For actual browser uploads, use `IMPORT_TEST_API_URL` pointing to the isolated backend created by `KEEP_UPLOAD_PROOF=1 make verify-upload`, then run `npm run test:imports`. These checks must not upload fixtures into a user's development model store.

### Verify the earlier static visualizations in a browser

The browser harness requires Node.js, Playwright and an installed browser. It uses installed Google Chrome on macOS when available; otherwise install Playwright Chromium or set `BROWSER_EXECUTABLE` to a compatible browser binary. Dependencies stay under the ignored `.local` directory:

```sh
npm install --prefix .local/browser --no-save playwright@1.63.0
```

If neither installed Chrome nor `BROWSER_EXECUTABLE` is available, install Chromium:

```sh
./.local/browser/node_modules/.bin/playwright install chromium
```

Prepare and retain the converter-backed test imports:

```sh
KEEP_UPLOAD_PROOF=1 make verify-upload
```

Use the evidence directory printed by that successful proof, not a development app URL. The retained project contains the converter-backed normal, empty and cyclic fixtures required by the browser harness:

```sh
PROOF='.local/upload-proofs/run.<printed-suffix>'
node scripts/test-views.mjs "$(cat "$PROOF/app-url.txt")" "$PROOF/browser"
```

The script exercises graph/map rendering, node details, search, type filters, graph controls, keyboard tab switching, multiple parents, empty/cycle messages, mobile layouts and reopening an existing import. It also uploads a model containing an HTML-looking label and verifies that the converted label renders as text, not executable HTML. This adds an import to the isolated proof project. `PLAYWRIGHT_MODULE` can point to an existing Playwright installation instead of `.local/browser/node_modules/playwright`.

Screenshots and a successful `result.json` are written under the selected browser evidence directory. A retained API proof or partial screenshots alone do not establish a passing browser run; inspect its exit status and result file. After inspection, remove only that recorded test project:

```sh
docker compose --env-file config/runtime.env \
  --project-name "$(cat "$PROOF/compose-project.txt")" down --volumes --remove-orphans
```

## Run the isolated proof

```sh
make verify
```

The script checks Docker availability with a bounded timeout, creates a unique Compose project and separate volumes, and converts the synthetic capability fixture. It uses an ephemeral loopback port rather than the development service's port. It does not use or delete the development repository.

The harness performs these checks in order; each passed in the recorded run:

1. Load the converted dataset through `HTTPRepository`, verify RDF 1.2 terms and graph-scoped queries, and exercise rollback and committed insert/delete operations. Additional probes cover a blank node shared by two graphs, exact numeric lexical forms and a directional literal.
2. Stop and restart the RDF4J service cleanly, then check the committed state.
3. Commit a fresh replacement marker and await the acknowledgement, send `SIGKILL` to the server, restart it and verify that latest committed state.
4. Stop the repository owner, archive the complete RDF4J data directory, restore it into a separate volume, and verify the restored state through a second server.

The process-kill check happens after an acknowledged commit. It does not simulate power loss, a host crash, interruption during commit or an ambiguous commit acknowledgement. The cold backup covers the RDF repository only. For the hosted service's database and model store together, see [Back up and restore](hosted-foundation.md#back-up-and-restore). Graph-scoped query checks do not establish workspace authorization or service-role enforcement.

Uploads explicitly use TriG with numeric abbreviation disabled (`TurtleWriterSettings.ABBREVIATE_NUMBERS = false`) to preserve numeric lexical forms. Statement responses use N-Quads; tuple responses use RDF4J's binary tuple format, including a literal-direction assertion. The first HTTP run exposed direction loss in RDF4J 6.1.0's BinaryRDF statement writer. The complete proof passed using N-Quads instead, preserving direction, triple terms, lexical forms and shared blank nodes through HTTP, restart and restore. JSON/XML result fidelity remains outside this proof. See the [HTTP verifier contract](../integration/README.md) for the stage assertions.

## Evidence and failed runs

Each invocation retains an evidence directory under `.local/proofs/run.*`, including its Compose project name, public runtime/repository configuration, conversion output, resolved dependency list, built-image IDs, hashes, stage logs and cold repository backup when those stages complete. A final `result.txt` is written only after the full proof succeeds. Logs and a backup from an incomplete run are not evidence that all stages passed.

The passing run is `.local/proofs/run.xArl3m`, with Compose project `la-rdf4j-proof-xarl3m`. Its command exited successfully, including cleanup. The [discovery record](discovery.md) summarizes this local evidence without requiring retained Docker resources.

Successful runs remove only their own disposable containers and volumes; evidence files remain. Failed runs attempt bounded log collection and stop their test resources, retaining the resources and evidence for inspection. If Docker is unresponsive, stopping resources may also fail; inspect the recorded project once the engine is available. Re-running the proof creates a new isolated project.

The recorded `compose-project.txt` identifies the failed run for inspection, for example:

```sh
docker compose --env-file config/runtime.env --project-name 'la-rdf4j-proof-<recorded-suffix>' --profile verify ps --all
```

## NativeStore durability configuration

The [repository configuration](../config/rdf4j-repository.ttl) selects `spoc,posc` indexes, `config:native.forceSync true` and `config:native.walSyncPolicy "COMMIT"`. These settings are supported by the tagged RDF4J 6.1.0 [configuration parser](https://github.com/eclipse-rdf4j/rdf4j/blob/6.1.0/core/sail/nativerdf/src/main/java/org/eclipse/rdf4j/sail/nativerdf/config/NativeStoreConfig.java) and [store factory](https://github.com/eclipse-rdf4j/rdf4j/blob/6.1.0/core/sail/nativerdf/src/main/java/org/eclipse/rdf4j/sail/nativerdf/config/NativeStoreFactory.java).

The tagged [WAL configuration](https://github.com/eclipse-rdf4j/rdf4j/blob/6.1.0/core/sail/nativerdf/src/main/java/org/eclipse/rdf4j/sail/nativerdf/wal/ValueStoreWalConfig.java) defaults to `INTERVAL`; `COMMIT` requests a force at commit boundaries. The value-store WAL is separate from statement indexes, so keep the whole data directory together and verify recovery on the actual storage stack. The passing local proof establishes only its listed restart and restore cases.

## Converter and offline validation check

Run the existing fixture proof separately to check conversion, offline SHACL validation, projection, TriG round-trip fidelity and RDF4J 6.0.0 MemoryStore queries/rollback:

```sh
JAVA_BIN=/path/to/java25/bin/java sh scripts/verify-converter.sh
```

This script also accepts `CONVERTER_JAR` and `SEMANTIC_ASSETS`; the latter defaults to `.local/meta-assets`, which `make meta-assets` assembles. It cleans its temporary output. Its passing result does not establish NativeStore durability or HTTP interoperability.
