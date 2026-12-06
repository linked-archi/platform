# Local upload application

Run `make up` from the project root. The [Vue workspace](../ui/README.md#import-archimate-bpmn-and-plantuml) at `http://127.0.0.1:5174/` accepts ArchiMate Model Exchange XML, BPMN 2.0 XML and PlantUML. Original bytes are uploaded; conversion, offline SHACL validation and RDF4J loading run in the background. Progress, counts, validation outcomes, history and artifact downloads are available in Vue. The older page at `http://127.0.0.1:18082/` remains an ArchiMate-only upload client.

This is a Kotlin/JVM application on Java 25 using `HttpServer` with an earlier static browser UI, an import worker and a separate snapshot worker. The current Vue UI runs separately through Vite; it is not served from this application yet. It packages the existing converter as a separate child process, preserving the converter's RDF4J 6.0.0 dependency independently of the app's 6.1.0 HTTP client. It is a local prototype on the path to the authenticated Kotlin/Spring/PostgreSQL design in [architecture](../docs/architecture.md), not that complete hosted implementation.

## API

| Method / route | Purpose |
| --- | --- |
| `GET /` | Upload page |
| `GET /health` | Application health |
| `GET /api/import-formats` | Implemented input format IDs, labels, media types, extensions and source byte limit |
| `POST /api/imports` | Raw file, `X-Input-Format`, matching `Content-Type`, URL-encoded display filename in `X-Filename`; returns `202` and a job |
| `GET /api/imports` | Import history as `{ "imports": [...] }` |
| `GET /api/imports/{id}` | Current status, counts, validation and available download links |
| `GET /api/imports/{id}/source` | Original XML or PlantUML, with the matching media type |
| `GET /api/imports/{id}/rdf` | Canonical converted TriG |
| `GET /api/imports/{id}/report` | SHACL report when validation emitted one |
| `GET /api/imports/{id}/graph` | Bounded semantic relationship graph, optionally `root=<element IRI>&depth=1..3` |
| `GET /api/imports/{id}/capabilities` | Explicitly typed capability hierarchy, multiple-parent and cycle diagnostics |
| `GET /api/imports/{id}/snapshot` | Independent snapshot preparation status and matching artifact links |
| `GET /api/imports/{id}/graph.json` | Portable graph snapshot, source views and available core-vis positions |
| `GET /api/imports/{id}/details.json` | Descriptions and literal attributes for that snapshot |
| `GET /api/imports/{id}/search?q=…` | Search the selected import's semantic elements; up to 25 matches |

The UI and API use one origin. Use `X-Input-Format: archimate-exchange` or `bpmn` with `Content-Type: application/xml`, or `X-Input-Format: plantuml` with `Content-Type: text/plain`. Omission of `X-Input-Format` retains the original ArchiMate-only contract. Unknown formats and mismatched media types return 415. XML preflight rejects malformed files, DTDs, external entities, unsupported roots/namespaces and oversized uploads before queueing. Cross-site browser mutations remain rejected. The Vite proxy preserves the browser-facing Host so same-origin uploads pass without weakening the backend Origin check. Generated UUIDs determine artifact directories; display filenames cannot select filesystem paths.

PlantUML preflight requires one UTF-8 `@startuml` / `@enduml` block and rejects includes/imports/themes. The converter child JVM also uses PlantUML's [SANDBOX profile](https://plantuml.com/security), which denies local-file and URL access inside its preprocessor. Conversion uses the existing semantic parser rather than a browser parser or renderer. Unsupported syntax yielding no supported elements fails. BPMN uses the full mapping and rejects external model imports. Each converter has its own offline shape/ontology profile and packaged JAR. Converter hashes are retained in each import's runtime manifest. Semantic assets refresh from the configured source independently; acceptance captures the current bundle's profile files and hashes into the import directory before queueing. Validation reads these retained files, so refresh cannot change queued or historical jobs. See [refresh commands and scope](../docs/local-development.md#refresh-semantic-assets).

For ArchiMate the worker checks source element, relationship and view counts. BPMN and PlantUML expose `conversion.coverage: converter-subset` and a converter warning count; full source-count equivalence is not verified. Their graph responses repeat this coverage limit. Validation findings remain inspectable and do not reject model publication; a validation execution failure does. Source and canonical RDF remain available independently of the storage representation. Already-converted RDF is not yet accepted.

BPMN identity uses the definitions ID, falling back to the display filename. PlantUML preserves a declared `'!la-model:` header; otherwise a stable filename-derived model ID is supplied. Changed filenames can therefore change model identity when no source ID exists. Imported files are stored as `source.xml`, `source.bpmn` or `source.puml`; jobs created before the format field existed continue to resolve `source.xml`.

Each import has its own graph contexts. A single `SNAPSHOT_READ` transaction loads remapped TriG with numeric abbreviation disabled; a fresh connection compares the committed dataset through N-Quads before publication. Resource identities and the downloaded canonical TriG remain unchanged. Repeat uploads retain earlier imports and their graph sets.

## Bounded semantic endpoints and earlier static UI

Ready imports, including those converted before the viewer was added, expose both views without
reconversion. The application reads only the semantic graph contexts in that import's validated
manifest through RDF4J. It never reparses the XML to draw a second interpretation or lets the
browser select an endpoint, repository, graph set or SPARQL query.

- **Relationship graph:** real `arch:Element` resources and qualified relationships; source/target
  direction, parallel relationships, self-loops and disconnected elements remain distinct. Search,
  type filtering and element details operate on the returned bounded view; pan/zoom changes only
  the presentation. This is an automatic semantic layout, not a reproduction of source diagrams.
  Relationships targeting other relationships remain in the canonical/stored RDF but are not drawn
  by this element-only viewer; its warnings disclose exclusions rather than inventing element nodes.
- **Capability map:** explicit ArchiMate 3.2 `Capability` instances connected by qualified
  Composition and Aggregation relationships, from parent source to child target. It includes
  disconnected capabilities, exposes shared children and reports cycles without recursive rendering.
  Source folders and diagram geometry do not determine hierarchy. Subclass inference from an
  ontology bundle and maturity/cost/heat-map property mappings are not implemented.
- **Evidence:** responses identify the import/model, preserve full resource IRIs and source IDs,
  and carry totals, limits and truncation. Details include actual RDF types and documentation.
  Empty capability maps explain absence rather than inventing a hierarchy.

Each view returns at most 500 nodes and 1,500 qualified edges, with no dangling endpoints. A graph
root must belong to the selected import; neighbourhood expansion follows either direction while
retaining original edge direction. The current prototype reads a bounded semantic model before
projection and serializes view loads to limit memory use; this is not production server-side
pagination. Unknown roots return 404, unfinished/failed imports return 409, unsupported or duplicate
parameters return 400, and unavailable/busy RDF reads return 503. Capability diagnostics concern the
displayed subgraph when limits truncate it. These graph boundaries are not user authorization.

## Persistence and limits

`app-data` retains source/RDF/report artifacts, runtime dependency hashes, per-import semantic files and provenance manifests, graph mappings and job metadata under `/var/linked-archi`. RDF4J alone owns `rdf4j-data`. Restarting the app retains completed imports; interrupted jobs are marked failed rather than retried invisibly. Failed storage attempts may need reconciliation after an RDF4J outage. Keep both volumes together when backing up the local workspace; the separate RDF-only proof is not an app backup procedure.

One import worker and one independent snapshot worker run per app instance, with bounded queues and subprocess/resource limits. This filesystem queue is not a distributed job service. There is no authentication, workspace membership, deletion UI, automatic retry or production quota enforcement yet. Both exposed ports bind to loopback. Do not expose this prototype as a hosted platform.

The source limit is 20 MiB. Canonical RDF is separately bounded to 64 MiB and 500,000 distinct
statements across all named graphs, including diagram and provenance statements. These are not
element counts: a smaller XML file can expand into many RDF statements. Exceeding a read limit
reports the particular limit; invalid TriG reports a parsing failure without exposing source text.
The app has a 1 GiB Java heap within a 3 GiB container limit, leaving room for the bounded child
process and JVM overhead. Conversion retains a 512 MiB heap and two-minute deadline; offline
validation uses a separate 1 GiB heap and five-minute deadline. Timeouts and output limits have
specific safe messages, without subprocess log contents. The original canonical model is released before
stored-dataset verification to avoid retaining an unnecessary third copy. The bounded graph/capability endpoints retain their 500-node and 1,500-edge limits. Vue loads a larger snapshot separately, then caps its drawing at 500 entities and 1,000 relationships. Larger imports still require a measured streaming
storage design, not unbounded in-memory parsing.

`make verify-upload` tests the real HTTP/worker/converter/RDF4J path in an isolated Compose project, including invalid uploads, conversion, validation findings, repeated imports, failed-import isolation and app restart. See [local development](../docs/local-development.md) for the retained evidence location.

## Snapshot worker

After an import is published, `GraphSnapshots` invokes the packaged Python projector on retained `model.trig`. Both JSON files become visible together under `graph-snapshot-v1/`. Missing snapshots for ready imports are backfilled at startup. Snapshot failure does not roll back published RDF or mark the import failed; its separate status exposes the error. See [current runtime and storage](../docs/repository.md) and [snapshot API details](../docs/snapshots.md).
