# Discovery evidence

## Existing projects

| Project | Verified reuse |
| --- | --- |
| Meta (`meta-core`, `meta-archimate` and the other module repositories, assembled by `meta-index`) | Core and ArchiMate ontologies, element/relationship SHACL shapes, metamodels and notation assets |
| `tools/converters/linked-archi-converters` | Kotlin converters, Docker packaging, ArchiMate Exchange import and offline SHACL validation |
| `tools/linked.archi-viewer-docs` | React/TypeScript Navigator with browser RDF parsing, graph and catalogue views |
| `tools/modellers/la-gram` | RDF modeller with graph exploration, runtime metamodels, validation and optional collaboration |

The workspace root is not a Git repository. The semantic assets, converters and la-gram are independent repositories. At the initial inspection the semantic assets and la-gram had pre-existing local modifications; the converter worktree was clean. These are historical observations, not dependency locks. This proposal adds a separate project directory.

Observed converter source revision: `2d867de5bf247ff135df8d154bee3ffedbec7c1d`. Observed semantic repository HEAD: `8df8b735991c4b9f52265857e679e6c20d6a5c74`; this is not a guarantee that the whole semantic worktree equals that revision.

## Integration details that affect implementation

- The ArchiMate converter accepts Exchange XML, not an arbitrary native Archi document.
- The source specifies Java 25 and RDF4J 6. The default shell Java was 21; an installed Java 25 runtime can execute the existing JAR.
- The ArchiMate CLI uses `--base`; its default model path is `model`. Other converters use `--base-iri` and notation-specific paths.
- A stable explicit `--model-id` avoids model identity changing when an uploaded filename changes.
- TriG retains semantic/model/views/provenance graph boundaries. Flattened Turtle does not.
- Current source supports direct relationship triples and RDF 1.2 triple terms. The initial local JAR did not produce those direct/reified triples in the smoke test even when requested. Rebuilding from the recorded clean source revision resolved this discrepancy, and the integration proof verifies them explicitly.
- The converter validator accepts explicit local `--shapes` and `--ontology` arguments with `--offline`; validation need not depend on fetching mutable published URLs during a user import.
- A non-zero validation result can be a modelling finding rather than a process error. The API needs separate conversion and validation states.
- Native graph display already exists in both viewers. No dedicated capability-map implementation was found in the inspected application sources.
- The available Docker client could not access its daemon under the current sandbox. No container build was attempted. `doctl` and Terraform were not found on PATH, and no standard doctl configuration was found. This does not establish whether deployment credentials exist elsewhere.

## Executed local experiment

The existing `archimate2linkedarchi.jar` reports `1.3.0-SNAPSHOT`. It successfully converted the converter repository's `sample-with-views.xml` fixture with Java 25, a reserved example namespace, explicit model ID, TriG output and direct-relationship option.

Observed output: **3 elements, 2 relationships, 1 view and 130 statements**, including all four named graph roles. Output was written to a temporary directory outside the project.

Offline validation used:

- `core/core-onto.ttl` and `core/core-shapes.ttl`.
- `modelingLanguages/archimate/3.2/archimate3.2-onto.ttl`.
- `modelingLanguages/archimate/3.2/archimate3.2-element-shapes.ttl`.
- `modelingLanguages/archimate/3.2/archimate3.2-relationship-shapes.ttl`.

Validation completed with exit code `1` and a machine-readable SHACL report. It found an invalid Composition from an ApplicationComponent to an ApplicationService in the sample. This verifies the conversion-to-validation integration and a useful nonconformance path; it is not a passing-model test or a benchmark.

## Rebuilt converter and reproducible capability proof

Rebuilt the ArchiMate shadow JAR from the recorded converter source revision using Java 25 and the cached Gradle dependencies:

```sh
./gradlew :converter-archimate:shadowJar :converter-archimate:test --offline --no-daemon
```

The build completed successfully; Gradle considered the existing test task up to date. The converter's tracked worktree remained clean.

The new `scripts/verify-converter.sh` then converted `fixtures/capability-demo.xml` and ran offline validation and the Java fixture verifier. Verified results:

- Five elements, four qualified relationships, four capabilities and one semantic view; 151 statements.
- All four expected named graphs and model membership for each element.
- Four direct relationships with corresponding RDF 1.2 `rdf:reifies` triple terms and matching endpoints.
- Four capability hierarchy edges, retaining both parents of the shared capability.
- Conforming SHACL validation using the actual core and ArchiMate 3.2 assets. The current CLI returns zero on conformance but only writes a report file for nonconformance; this fixture does not produce a conforming report artifact.
- A TriG write/read round trip and a JSON graph/hierarchy projection.

The round-trip check exposed numeric lexical normalisation by the default RDF4J Turtle writer (`20.0` becomes `2.0E1`). The verifier disables number abbreviation so dataset isomorphism also checks preservation of literal spellings. This was a verifier configuration adjustment; no converter source was changed.

The projection verifier intentionally assumes this fixture's exact content. It is not the production projection engine and does not claim coverage of arbitrary model structure, malicious input, tenant isolation, pagination, authentication or deployment. Those remain implementation work. Representative user-approved models are still needed for sizing.

## Earlier RDF triplestore design revision (superseded)

The user initially preferred an RDF triplestore such as QLever and considered deploying on an instance. That revision proposed RDF/SPARQL for model views, QLever as the first candidate and a DigitalOcean Droplet as the pilot topology. PostgreSQL retained application metadata/jobs; the earlier SQL model-projection proposal was superseded.

Retrieved QLever's current upstream README and official quickstart, update, Qleverfile, rebuild and compliance documentation. They document named graphs, SPARQL Update, Graph Store HTTP, explicit persistent updates and index rebuild operations. They also document datatype/query-semantic caveats for the query proof. Sources and acceptance checks are in [QLever evaluation](qlever.md).

No QLever executable was found on the local PATH and no QLever configuration was found in the searched workspace files at that inspection. No QLever installation, indexing, live-store query, restart test or DigitalOcean provisioning was performed. RDF 1.2 compatibility was not established in QLever.

## RDF4J selection and query proof — 2026-09-27

The user selected RDF4J to replace QLever after reviewing the absence of confirmed native RDF 1.2 / SPARQL 1.2 support in the QLever sources. The active design uses a private RDF4J Server with NativeStore, while retaining PostgreSQL, immutable artifacts and graph publication manifests. See the [RDF4J decision](rdf4j.md) for official sources and pending gates. No existing QLever model data needs migration.

The converter pins RDF4J 6.0.0. The proposed platform server/client target is 6.1.0, whose release notes include an API migration. No converter upgrade or server deployment was performed. A proposed [repository configuration](../config/rdf4j-repository.ttl) specifies NativeStore, default indexes and force sync; it does not configure service authentication.

The expanded `scripts/verify-converter.sh` passed with Java 25 against the existing converter JAR and local semantic assets. It produced the same 151 statements and passing SHACL validation (6 of 82 shape target classes matched this small fixture). In addition to the previous conversion/round-trip checks, the verifier now:

- Commits the dataset to an embedded, nonpersistent MemoryStore and compares every statement, context and RDF term against the parsed source.
- Queries all four capabilities within the semantic graph and verifies the model graph returns none.
- Queries all four relationship triple terms using `isTRIPLE`, `SUBJECT`, `PREDICATE` and `OBJECT`, comparing endpoints/predicates and joining to the corresponding direct triples.
- Executes a SPARQL insertion and deletion in one transaction, observes both effects, rolls back, and compares the complete dataset with the original.
- Requires the shared capability's two parents to be the distinct Billing and Order fulfilment resources.

This is RDF4J 6.0.0 MemoryStore evidence. Matching NativeStore 6.0.0 dependencies were not available in the inspected local caches, so no NativeStore test was run and no dependencies were downloaded. Persistence, crash recovery, RDF4J 6.1.0 behavior, HTTP serialization/transactions, service authentication and workspace isolation remain untested. The script still consumes mutable sibling artifacts rather than enforcing dependency hashes.

## Local RDF4J runtime implementation — 2026-09-28

Added a loopback-bound Compose service, persistent NativeStore volume, non-root Tomcat runtime and an isolated HTTP/restart/restore harness. `make up` starts the development repository; `make verify` creates a separate disposable project and checks the actual converter output. The [local development guide](local-development.md) records prerequisites and the exact stages.

The server WAR is RDF4J 6.1.0, downloaded from Maven Central and checked against SHA-256 `161ade6c89c91f30be1c57a1c9d43246b90967d56f63449b7b37b9db59787e23`. Tomcat 11.0.26/Java 25 and Maven 3.9.16/Java 25 image manifest digests are pinned in [runtime.env](../config/runtime.env). The client BOM is 6.1.0. The converter remains a separate 6.0.0-based process; each full proof run records the JAR and input/configuration hashes.

Completed checks:

- Compose configuration validation and shell syntax checks passed.
- Relative document links, Maven XML and text-formatting checks passed.
- The HTTP verifier compiled with Java 25 against the 172 libraries extracted from the verified 6.1.0 WAR. This exposed and fixed a query-result-format package import. The Maven/container build subsequently passed during the startup investigation below.
- RDF4J 6.1.0 parsed and validated the checked-in repository configuration. `NativeStoreFactory` produced `spoc,posc` indexes, `forceSync=true`, `walEnabled=true` and `walSyncPolicy=COMMIT`.
- A fresh, empty NativeStore initialized and shut down successfully. The default `autoRecover=false` was observed; this check does not establish automatic repair or any recovery outcome.

Compilation and configuration diagnostics are under `integration/target/api-check/` (ignored generated output). Runtime stage evidence is retained in `.local/proofs/run.*`.

The initial container attempt was blocked: Docker Desktop reported running, but Docker engine calls hung and a direct socket ping timed out after five seconds. The subsequent startup investigation recovered the engine and exercised the containers as recorded below. Service authentication and application workspace isolation are still outside this local proof.

## Startup investigation and HTTP format correction — 2026-09-28

`make up` initially stalled because Docker Desktop's engine was unresponsive. A normal restart timed out; a forced Docker Desktop stop followed by startup recovered the engine. The first actual image build then failed with `curl: not found`: the pinned Tomcat image did not include the tool used by the WAR download and health check. The server Dockerfile now explicitly installs `curl` and CA certificates.

`RDF4J_PORT=18081 make up` then built and started the service successfully. Compose reported a healthy container, and host requests to `/size` and a SPARQL statement-count query both returned `0` for the new development repository. Make targets now check Docker with a 15-second timeout before calling Compose, wait up to 300 seconds for repository health, and print the selected port. Temporary fake-Docker checks verified successful startup, unavailable/empty/timed-out engine responses, port overrides and suppression of success messages on Compose failure; bare `make` still starts the service.

The first HTTP proof (`.local/proofs/run.YGwB0j`) failed its complete-dataset comparison with 158 statements on each side. A local format probe against the actual 6.1.0 libraries isolated the cause: BinaryRDF statement serialization drops a directional literal's RTL marker. Default TriG preserves direction but abbreviates numeric lexical forms. N-Quads preserves both, along with triple terms and cross-graph blank nodes. The failed repository's N-Quads export also retained the original RTL literal and numeric spellings. Probe evidence is in `integration/target/api-check/rdf-formats.log`.

The HTTP client now prefers N-Quads for statement responses and binary tuple results. Uploads use TriG with numeric abbreviation disabled. All original fidelity assertions remain in place, including directional literals in tuple results. The failed proof's evidence and stopped test resources are retained for inspection.

The next run (`.local/proofs/run.uSFDVL`) passed the initial dataset and query assertions, then exposed a missing runtime dependency when preparing a transactional SPARQL update. The harness now explicitly includes `rdf4j-queryparser-sparql`; compile-time API availability alone had not established runtime parser discovery.

## Passing HTTP, persistence and restore proof — 2026-09-28

`make verify` completed with exit code `0`. Evidence is in `.local/proofs/run.xArl3m`, including `result.txt`, the dependency tree, built-image identities, hashes, stage logs, server logs and the cold backup. The test's disposable containers, network and volumes were removed successfully; the development service remained running on port 18081.

All five client stages (`seed`, `check`, `commit-before-kill`, `after-kill`, `recovered`) passed against RDF4J 6.1.0 Server/NativeStore:

- Exact dataset comparison: 151 converter statements plus seven synthetic/state statements, across seven named graphs. Literal spellings, directional language literals, RDF 1.2 triple terms and a blank node shared across graphs were preserved.
- Graph-scoped capability and triple-term SPARQL queries, including both distinct parents of the shared capability.
- `SNAPSHOT_READ` HTTP transactions: observed insert/delete effects, complete rollback, and committed insertions/deletions verified through a fresh connection.
- Clean server stop/restart retained the expected committed state.
- A fresh insertion/deletion committed after that restart survived `SIGKILL` and the next server startup.
- A cold archive of the complete data directory restored into a separate volume/server retained the same verified state.

The verified transport is TriG upload with number abbreviation disabled, N-Quads statement responses and binary tuple results. This fixture establishes the listed local cases, not full SPARQL conformance, authentication, workspace isolation, concurrent publication, ambiguous commit recovery, host/power failure, coordinated PostgreSQL/artifact restore or production capacity.

## Local upload interface and conversion workflow — 2026-09-29

Added the browser upload page at `http://127.0.0.1:18082/`, with a Java 25 HTTP API and one background converter/validator worker. `make up` now starts the app and RDF4J together. The app packages the existing converter JAR and offline semantic assets, records their hashes and stores imports/artifacts in a separate persistent volume. Each import retains canonical RDF and gets its own stored graph contexts.

The app image compiled and all **11 unit tests passed**, covering XML/entity rejection, streaming size limits, safe filename handling, same-origin requests, metadata persistence and actual validation report handling. Live integration first exposed a delayed oversized-upload rejection caused by JDK HTTP request-body draining; explicit response flushing and disabling that draining corrected it.

`KEEP_UPLOAD_PROOF=1 make verify-upload` then passed in `.local/upload-proofs/run.v9bwyuui`:

- The page and sample download were served. Malformed/native XML, DTDs, oversized requests, wrong content types and cross-origin submissions were rejected before jobs were created.
- A real XML upload converted, validated and stored **151 statements, five elements, four relationships, four capabilities, one view and four graphs**. Source and canonical RDF downloads were checked.
- Re-importing the same model created separate graphs, increasing repository size to 302 without changing the first artifact.
- An invalid Composition imported with a nonconforming validation result and its report. A missing relationship endpoint failed with an explicit 3-of-4 relationship count; the repository size stayed unchanged.
- Completed/failed statuses and downloads survived app restart. Simulating committed RDF with still-`loading` metadata verified that startup removed only the interrupted import's graphs and retained earlier imports. This tests that recovery branch, not a host crash or arbitrary ambiguous-commit failure.

The retained test project was also exercised in Chrome 154 through Playwright: actual file upload, automatic progress to ready, counts, validation, RDF download, reload persistence and invalid-file feedback passed with no page JavaScript errors. A separate 375-pixel viewport check verified the development page's empty state and upload control without horizontal overflow. Browser evidence is under `.local/browser/`; the API proof has its own stage logs and `result.txt`. After browser verification, the successful test project's containers and volumes were removed.

`RDF4J_PORT=18081 make up` started the development app on **18082**, with RDF4J on **18081**. The development workspace remains available for the user's own upload; test imports used the separate project. At this upload-only milestone, hosted authentication, workspace access, PostgreSQL jobs, distributed workers, graph/capability browsing and cloud deployment were not implemented. The next milestone adds local browsing as recorded below.

## Interactive graph and capability map — 2026-09-29

Ready imports now expose **Explore graph** and **Capability map** in the local browser UI. They reuse the converted RDF already published in RDF4J, without reconversion. The read boundary validates the import's graph manifest and retrieves only its semantic contexts. Presentation, provenance and other imports' contexts cannot supply view elements. This is import/version scoping, not user authorization.

The relationship graph preserves real qualified relationship identities, source/target direction, parallel edges, self-loops and disconnected elements. Search, type filters, pan/zoom, keyboard selection and an element-detail panel operate on the loaded view. Its automatic layout is not the converter's original diagram geometry. The capability map uses explicit ArchiMate Capability instances and qualified Composition/Aggregation links, retaining shared concepts and finite cycle diagnostics. It does not infer ontology subclasses or fabricate maturity, cost or heat values.

Each response is bounded to 500 nodes and 1,500 edges and reports totals, limits and truncation. The local implementation reads a bounded semantic model before projecting it; production server-side pagination and large-model performance remain open. See the [app contract](../app/README.md) for query parameters, error statuses and exact limits.

The Java 25 app build passed **28 unit tests**, including 13 projection tests and four graph-boundary/parameter tests. The converter-backed HTTP proof passed in `.local/upload-proofs/run.q6fq1g5_`:

- The real fixture produced five graph nodes, four directed qualified edges and four capabilities, with both parents of the shared capability and the isolated application component intact.
- A second upload reused the same source identifiers but changed labels. Each import's graph and map retained its own values, proving version scoping even when RDF resource identities match.
- Invalid view parameters, out-of-import roots, unknown imports and unfinished/failed imports were rejected. Nonconforming imports remained explorable with their validation evidence.
- Actually converted no-capability and cyclic variants exercised empty maps and cycle diagnostics; no hand-authored RDF replaced the converter output.
- Input rejection, conversion/validation, failed-import isolation, artifacts and visual responses survived the existing restart/recovery checks. Interrupted publication cleanup removed only that import's graphs.

Chrome 154 through Playwright then passed seven browser check groups against this retained proof project, with no page JavaScript errors. Checks covered graph selection/details/filtering/zoom, keyboard tabs, both occurrences of the shared capability, empty/cyclic models, 390-pixel layouts, reload persistence and a real browser-uploaded XML-escaped hostile label displayed as text rather than HTML. Four desktop/mobile screenshots and `result.json` are retained under that run's `browser/` directory and were visually inspected. The narrow graph overview needs zoom or the accessible element list for small labels; the capability cards remain readable without horizontal overflow.

The first visual proof attempt, `.local/upload-proofs/run.e3hwimsa`, stopped before the view assertions because Docker Compose reported an ephemeral RDF4J binding as `invalid IP:0`. The harness now resolves and validates loopback ports with a bounded retry and project-specific Docker inspection fallback; this does not alter the development ports. That failed run is not passing evidence.

The tested app image was then deployed locally on **18082**, recreating only the app container while leaving RDF4J on **18081** running. Before/after checks confirmed unchanged import metadata and 151 stored statements. The existing ready `capability-demo.xml` import opened both JSON views without reconversion; the served viewer JavaScript matched the tested source byte for byte. Pre-existing failed imports remained unchanged. Evidence is in `.local/visual-development-before.json` and `.local/visual-development-after.json`.

A read-only Chrome check on the development app also opened both views and the shared-capability details, with no JavaScript errors and unchanged import history. Screenshots and results are in `.local/browser/live-visuals/`. The successful isolated proof project's containers were subsequently stopped, retaining its evidence and volumes; the development services remain running.

Hosted authentication, workspace access, PostgreSQL jobs, distributed workers, original-diagram rendering, data-backed heat maps and DigitalOcean deployment remain unimplemented. The UI delivers the first local visual journey, not the entire proposed platform.

## Canonical import limits and relationship endpoints

The canonical reader now distinguishes byte-limit, statement-limit and TriG syntax failures with
fixed messages that do not expose RDF tokens or filesystem paths. Its statement budget is 500,000
distinct statements, with the existing 64 MiB RDF and 20 MiB source bounds retained. Duplicate
statements at the limit are accepted; the same triple in separate contexts still counts separately.
The app heap is 1 GiB inside a 3 GiB container limit. Conversion retains its 512 MiB heap and
two-minute deadline; offline validation has a separate 1 GiB heap and five-minute deadline.
The original canonical model is cleared after preparing its remapped dataset, before
stored-dataset verification. Timeouts and subprocess output limits use fixed, specific messages
without exposing subprocess logs.

The ArchiMate converter also resolves relationship endpoints to elements or other relationships,
consistent with the core ModelConcept contract. Preindexed relationship identities preserve forward
references and cycles. A reference to a skipped relationship cascades the exclusion rather than
creating a dangling or incorrectly minted element endpoint. Genuine missing-reference checks,
source/output completeness checks, offline validation and transactional publication remain active.

The app's 41 unit tests passed, including eight synthetic reader tests, a generated
200,001-statement regression and five subprocess-limit tests. The converter's 84 tests passed, including eight synthetic endpoint
tests, and its Java 25 offline shadow-JAR build succeeded. The staged converter SHA-256 is
`8b2811bd90517094e3ed7d0d79cb05ee784fa5189a30efe389fea74f5271ce09`.
The converter-backed upload proof passed in `.local/upload-proofs/run.5g8h0mr7`, including a
synthetic relationship-to-relationship endpoint import and the existing isolation/restart checks.
Only synthetic data is used in regression fixtures and recorded proof evidence.

## Build migration, 18 October 2026

The earlier Maven build commands and `target/` paths above record historical investigations.
Current application, HTTP proof and rule qualification code use Kotlin and the root Gradle
wrapper. See [current JVM build](repository.md#jvm-build) for commands and report locations.
