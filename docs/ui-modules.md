# Vue workspace and reusable modules

Decision and first implementation: **14 October 2026**. The new platform portal uses Vue 3, TypeScript and Vite. The old React Navigator is no longer the implementation baseline. Its sibling project remains intact. The user selected the **dataset and visualization workspace** as the first screen.

Graph exploration uses **Cytoscape.js**; custom hierarchical visualizations use **D3**, currently `d3-hierarchy` for treemaps. Both are local dependencies. The portal loads the graph module on demand. Shared [brand tokens](../ui/apps/portal/src/brand.css) match the public Linked.Archi navy/teal/coral/gold palette; reusable module CSS uses optional variables with standalone defaults. Overlay colours retain their data meaning.

The working code is in [ui/](../ui/README.md). This document adds implementation detail to [VIS-01–VIS-06 and catalog requirements](requirements.md); it does not reduce the full V1 scope or move semantic model modification into V1.

## Reference inspection and reuse decisions

Private architecture examples were inspected for code structure, generator entry points, layout families and query-result contracts. Their model files, notes and documents were not copied or used as fixtures. No private query, template or implementation code was imported into this workspace. The findings below are generalized functional observations, not a claim that each reference feature was executed or qualified.

| Reference | Useful functionality observed | Treatment |
| --- | --- | --- |
| `archi-atlas/models/archi-graph` (private local reference) | Cytoscape/D3 explorers with type facets, layout selection, directed neighbourhoods, shortest paths, selection details and exports; element catalogs, coverage/hierarchy/reconciliation reports and publication evidence | Independently implemented the generic explorer interactions in `graph-view`. Section-report contracts remain separate. Keep domain rules, identities, queries, templates and dataset bindings outside renderers. Advanced metric colouring, compound/notation-aware views, additional layout engines and typed validation/coverage adapters remain future work |
| `archi-atlas/models/business-architecture-core` (private local reference) | Capability landscape and three-level maps; treemap, sunburst, network, Sankey and disposition heatmaps; application overlays; shared result loading | Use a common hierarchy/overlay contract. Landscape/treemap/matrix are implemented first. Sunburst, Sankey, application-focused drilldown and comparison layouts need separate implementation and tests |
| [cap-map-gen-v2](../../../generators/cap-map-gen-v2/README.md) | Query-configured capability hierarchy; numeric, categorical and list overlays; grouping; imported-view geometry | Adapt generic `iri`, `label`, `description`, `parentIri` rows and `capabilityIri`, `value` overlays. A query-result adapter is implemented. Full YAML/config import, grouping/sort metadata, geometry and server execution remain work |
| [la-generate](../../../generators/la-generate/README.md) | Ordered deliverable sections; result-key binding; reusable report templates and multiple export renderers | Adapt scalar `meta`, `sections`, `data` RenderContext results into safe table sections. Template/config import, renderer execution and full engine integration remain worker/catalog work |

Generator compatibility has explicit limits: numeric overlays need an explicit numeric declaration; conflicting scalar rows are rejected rather than silently selecting one; callers choose language/aggregation in queries. The capability adapter accepts flattened strings or ordinary SPARQL JSON URI/literal bindings. It rejects blank-node identifiers and triple-term objects. The report adapter supports scalar table cells, not executable templates or typed RDF-term rendering. The canonical RDF dataset stays on the server; these are display projections.

## Concrete module architecture

```mermaid
flowchart TB
    Portal[Vue portal: datasets, navigation, editor, catalog UX] --> Sources[ViewDataSource interface]
    Sources --> Demo[Synthetic adapter]
    Sources --> Prototype[Local prototype HTTP adapter]
    Sources -. future .-> Hosted[Authenticated dataset/query adapter]
    Hosted -.-> API[Platform API and scoped query gateway]
    Prototype --> Local[Existing import API]
    Portal --> Map[Capability-map module]
    Portal --> Graph[Relationship graph: Cytoscape.js]
    Portal --> Report[Section-report module]
    Map --> Contracts[Data / evidence / definition contracts]
    Graph --> Contracts
    Report --> Contracts
    Generators[Generator result adapters] --> Contracts
```

| Package | Input and output | Dependencies and intended release boundary |
| --- | --- | --- |
| `@linked.archi/view-contracts` | Capabilities, overlays, graph nodes/edges, report sections, evidence; validated capability-map definition v1 | No framework or platform dependency; first standalone-library candidate |
| `@linked.archi/capability-map` | CapabilityData + MapDefinition; selected semantic IRI | Vue peer, contracts, D3 hierarchy; separate reusable renderer candidate |
| `@linked.archi/graph-core` | GraphData → bounded display projection; traversal, deterministic containment/collapse, diagram occurrences | Contracts only; no DOM, Vue or IO |
| `@linked.archi/graph-engine` | Display projection → Cytoscape canvas; selection, layouts, SVG/PNG | Core, contracts, Cytoscape/fCoSE; browser DOM, no Vue or platform IO |
| `@linked.archi/graph-view` | GraphData; selected semantic IRI; current-view SVG/PNG | Vue host for core/engine with controls and fullscreen |
| `@linked.archi/explorer-static` | Relative graph/details snapshots → standalone explorer | Framework-free host; owns file HTTP reads; core/engine shared with Vue |
| Python `linked-archi-graph-projector` | Explicitly supplied local RDF + JSON profile → matching graph/details snapshots | PyOxigraph; no platform or private repository dependency |
| `@linked.archi/report-view` | ReportData; Vue tables and standalone escaped HTML | Vue peer and contracts; render arbitrary strings as text, never supplied scripts/helpers |
| `@linked.archi/view-adapters` | Existing prototype responses, capability query bindings and deliverable contexts → common view contracts | Framework independent; split platform-specific HTTP from generic generator adapters before publishing if desired |
| `@linked.archi/portal` | Dataset selection, view navigation, details, editing, local definition storage and downloads | Composition/application layer; owns browser persistence and API source selection |

These are npm workspace packages with explicit source exports and package descriptors. Renderers do not import the portal/adapters or contain HTTP/storage code. There is no runtime installation of user-supplied JavaScript plugins. Future renderer registration remains an application-controlled registry of qualified modules. A local descriptor identifies each renderer; a complete catalog renderer-capability registry is still to be implemented.

### Identity and evidence

- Preserve the semantic IRI for selection and overlay joins. Shared children have separate display occurrence keys under their parents; do not create new semantic entities to force a tree.
- Stop recursive expansion at cycles; show the warning and repeated node. Bound hierarchy depth to 20 and occurrences to 1,500. Graphs initially display 100 entities, configurable up to 500 entities and 1,000 relationships, remove edges whose endpoints are outside the display, and disclose limits. Filtering and traversal run before display caps, within the supplied projection.
- Graph node/edge identifiers have separate internal namespaces; original semantic IRIs remain intact. Parallel edges and self relationships retain their identity/direction. Hop traversal and shortest paths respect type/relationship/search filters and report when no path exists in the loaded scope. Node dragging never mutates semantic source objects.
- Report dataset ID, revision, synthetic status, truncation and warnings. The local adapter's revision is an immutable import ID, not a hosted publication generation.
- Keep missing metric values distinct from numeric zero. The prototype exposes no overlays; its UI receives none.
- Saved capability-map definitions contain `schemaVersion`, `kind`, `title`, `layout`, `overlayId`. Dataset selection and transient search are external to this payload. This native payload is not the platform ZIP package manifest.
- HTML exports escape all labels, columns and cells and include restrictive CSP metadata. Capability SVG exports serialize Vue-created graphics. Graph SVG exports serialize owned shapes/text from current Cytoscape geometry, including loop/parallel curves, and escape supplied strings. No SVG plugin or arbitrary template evaluation is used. SVG includes evidence metadata; graph SVG/PNG also includes a visible source/revision/partial caption. PNG uses Cytoscape's renderer with a bounded image size. Data appears only in explicitly requested view/report exports.
- Graph filters, layout and moved positions are ephemeral; saved definitions currently cover capability maps only. Graph SVG is an editable rendered artifact, not a persisted graph-definition package. Original diagram layout, graph-definition import/export and endpoint-backed expansion remain separate features.

### API evolution

The current read adapter uses `GET /api/imports`, then `/api/imports/{id}/capabilities`, `/snapshot` (status), `/graph.json` and `/details.json`. The imported graph comes from the validated matching snapshot pair; `/search?q=…` searches the selected import and `/graph?root=…&depth=…` loads a focused neighbourhood. The ingestion client discovers `GET /api/import-formats`, posts original bytes to `POST /api/imports` with an explicit format/media type, and polls import metadata for status and artifact links. The portal owns this upload/history flow; renderers remain free of API calls. It validates response shapes, import identity, unique IDs, relationship endpoints, counts and evidence; bounds response bytes and request time; and cancels stale requests. The backend has a single projection permit, so requests are sequential. This API has no authentication and must remain a trusted local prototype.

The hosted adapter will use proposed `/api/v1/tenants/{tenantId}/…` routes and server-enforced memberships/workspace scopes. It will resolve a dataset revision and approved query artifact to a typed projection and evidence envelope. The browser receives no RDF4J password. Repository and graph IRIs come from registry/manifests; the renderer does not infer them. The same gateway/publication contracts serve visualizations, reports and MCP.

Vue Router and shared session/state services should be introduced with the real tenant routes, rather than fake tenant routes in this local slice. Route state should encode dataset revision, artifact revision and harmless view parameters; credentials never belong in URLs. The current prototype uses in-memory navigation.

## Implementation sequence

| Work | Status / dependency | Acceptance |
| --- | --- | --- |
| UI-01 Workspace and package boundaries | Implemented initial slice | Dataset-first landing, reusable packages, synthetic examples, build and boundary checks |
| UI-02 Capability/graph/report renderers | Implemented initial slice and interactive graph expansion | Three map layouts; overlay missing/zero behavior; shared identity/cycles; Cytoscape drag/pan/zoom, four layouts, facets, neighbourhoods and shortest paths; section tables and SVG/PNG/HTML exports |
| UI-03 Native view authoring and local catalog | Implemented for capability-map definitions | Strict import/export, edit/apply, explicit local save/open/remove; no model mutation |
| UI-04 Prototype/generator result adapters | Implemented for the documented subset | Shape/scope failures visible, no fabricated overlays or example fallback; sequential prototype reads; independent adapter tests |
| UI-05 Tenant/session and dataset API integration | Next, with P04–P09 / M1–M2 | Authenticated dataset library, real routes, permission-aware actions, immutable revision selection, cross-tenant negative tests |
| UI-06 Acquisition/history/integration screens | Local ArchiMate/BPMN/PlantUML upload, progress, history and downloads implemented; remaining formats/connectors with P09–P12 / M2–M3 | Upload every supported input family or already-converted RDF; configure live/snapshot integrations, view conversion/validation jobs and download artifacts |
| UI-07 Shared catalog and query workbench | With P13–P14 / M4 | Server drafts/revisions, query editor, typed results, query bindings, dependency-aware package import/export and conflict recovery |
| UI-08 Additional visualizations and deliverables | With P15 / M5 | Sunburst, Sankey with declared weight semantics, application coverage/comparison, original-view geometry; tested generator config import and worker exports |
| UI-09 Validation/derivation workspaces | With P16 / M6 | Edit/import/export rules; execute with status/coverage/provenance; inspect derived graphs, preserve source data |
| UI-10 MCP/admin and deployment | With P17–P20 / M7–M8 | Dataset/tool exposure, credentials/grants, client setup and tenant administration; browser checks against internal/DO/AWS deployments |
| UI-11 Modeller input integration | Editing track E1–E3, in the separate workspace repository ([PD-13](decisions.md#pd-13)); this repository publishes the renderers it reuses ([PD-15](decisions.md#pd-15)) and serves its build ([plan](plan.md#editing-track)) | Reviewable semantic change sets, modeller saves, concurrency/conflicts and publication |

UI-01–04 are an early, independent frontend slice; they do not satisfy all of M5 or the platform catalog requirements. Full shared report/graph-definition editors and query/validation/derivation catalogs remain required.

## Large-graph reference review (16 October 2026)

Inspected the implementation files in the supplied `public-dataset/explorer-cy/` and `public-dataset/explorer/` reference directories. No graph/details JSON, generated model content, private notes or documentation was copied. The functionality below was implemented independently in the platform's graph package.

| Reference behaviour | Platform change or remaining dependency |
| --- | --- |
| Cytoscape fCoSE network; small degree-sized nodes; selective labels | Implemented fCoSE, automatic compact/cards, display-degree sizing and label controls; [upstream fCoSE API](https://github.com/iVis-at-Bilkent/cytoscape.js-fcose) |
| Bounded overview chosen by measures; neighbourhood/path contexts | Implemented connected traversal before overview caps in Java and UI, nearest-first focused caps, searchable entity picker; import-wide server search and focused neighbourhood retrieval, with full-snapshot traversal for paths/dependencies/impact |
| Layer/source colours and readable fit | Stable notation-layer colours, readable zoom and expanded view implemented; source/model facets require contract extensions |
| Compound nesting and collapse with aggregated edges | Relationship type IRIs are retained for filtering. Still outstanding: explicit containment rules, cycle/multiple-parent handling and aggregate-edge evidence |
| Original diagram coordinates; automatic ELK for class/state views; sequence layout | Implemented: automatic snapshot loading, searchable source-view catalog, membership and core-vis occurrence positions/sizes. Outstanding: notation-specific geometry adapters, recorded bendpoint rendering, ELK and sequence/message-order layouts |
| D3 canvas bubble explorer and custom layouts | Reference uses D3 force/collision/zoom/drag for a separate network representation. Keep Cytoscape for ordinary networks; use D3 for future custom views with explicit semantics |
| Search, metrics/facets, table, URL context and portable exports | Current entity list, filtering, focus, path and SVG/PNG exist; full-model search, metric definitions, table sorting, shareable graph context and persisted graph definitions remain required |

The observed loaded model previously returned 500 arbitrarily IRI-ordered nodes with 169 relationships. The revised overview returned the same 500-node budget with 1,375 relationships, without modifying its source RDF. This is still a bounded sample, not a full-model view or proof of completeness. Only aggregate counts were recorded; model content was not saved as a test fixture or screenshot.

Next implementation order:

1. Wire the existing server neighbourhood endpoint and introduce dataset-wide search, cancellation and scope evidence; retain the rendering package's no-IO boundary.
2. Add source view selection and geometry contracts/adapters, including original element/relationship identity and diagram occurrences.
3. Implement compound groups/collapse and typed relationship styles, with explicit semantic rules and faithful exports.
4. Add ELK layout for declared layered views and D3-based custom views where the result needs notation-specific geometry, then persist/version graph-view definitions and shareable navigation state.

## Portable graph extraction (16 October 2026)

The generic behaviour is now independently implemented in this repository. The supplied reference generator and static viewer remain unchanged; no proprietary data, mappings, documents or viewer source files were copied. See [run and test instructions](../ui/README.md#portable-graph-snapshots-and-standalone-explorer).

```mermaid
flowchart LR
    RDF[Explicit local RDF files] --> Projector[Python projector + JSON profile]
    Projector --> Snapshot[graph.json + details.json v1]
    Snapshot --> Static[Static host]
    Snapshot --> Adapter[SnapshotDataSource]
    Adapter --> Vue[Vue graph host]
    API[Existing import API] --> Vue
    Static --> Core[Graph core]
    Vue --> Core
    Core --> Engine[Cytoscape engine]
```

The snapshot contract separates semantic IRIs from drawing occurrence IDs. It records source views, model identity, configurable facets/measures and relationship rules. The projector keeps qualified relationship IRIs, deduplicates direct restatements and preserves genuine parallel edges. A shared fingerprint identifies the graph/details pair, and readers validate IDs, endpoints, occurrence-parent cycles and connection semantics before rendering.

Completed since the earlier reference review: declared containment rules with deterministic parent selection and cycle rejection; collapse with relationship-member provenance; dependency/impact traversal; source-view/model/facet filters; metric-seeded capped overviews; repeated diagram occurrences with explicit connections; static and Vue hosts consuming the same engine. The snapshot adapter loads in browser memory and does not infer capability mappings.

Remaining: rich snapshot output from the live API and worker publication pipeline; server search/neighbourhood expansion; native BPMN/UML geometry adapters; exact routing/notation styling; ELK and sequence-specific layouts; saved graph definitions and shareable state. Original positions are available for portable core-vis snapshots, not yet for live flat API projections. The default projector reads explicit types and does not infer ontology membership. Static hosting needs deployment-level access control if the exported dataset is restricted.

Both hosts use the platform palette and local bundled assets. The static explorer runs from an HTTP file host.
The npm workspace links the TypeScript and Vue sources during development. The private Apache-2.0
archives provide compiled entries, declarations and the Vue graph's scoped stylesheet for standalone installs.

## Open-source preparation

Keep proprietary overlays/rules/templates/configuration in separately owned content packages and registered
server-side bindings. Use synthetic fixtures in module tests, demos, screenshots and CI artifacts.
The six renderer candidates use Apache-2.0 under [PD-04](decisions.md#pd-04). R01 tracks release approval
and installation from the registry under [PD-15](decisions.md#pd-15).

## Verification

Run the commands in [ui/README.md](../ui/README.md#verify). Unit checks cover hierarchy identity/cycles/bounds, graph traversal/filters/limits/identity and source immutability, overlay semantics, definition validation, report escaping and generator/API adapters. Browser checks exercise the dataset landing, all three map layouts, entity selection, real Cytoscape dragging/pan/zoom, four layouts, filters, neighbourhoods, shortest paths, SVG/PNG exports including parallel/self relationships and hostile labels, report/definition exports, import/edit/save/reload, synthetic API responses, errors, cancellation and narrow-screen workspace/graph width. Real hosted authentication, actual private datasets, generator execution and cloud deployments are outside this run.

Recorded local run on **14 October 2026**, including the Cytoscape update: TypeScript/Vue type checking and production build passed; **24 unit tests** passed; module boundary checks and the Chrome browser workflow passed. Desktop and 390-pixel workspace/graph screenshots were inspected. The API contract was checked against the existing Java endpoint/projection implementation and synthetic HTTP fixtures; this was not a live RDF4J/private-repository integration run. Package installation reported zero known dependency vulnerabilities at the time of this run. Platform/UI Markdown documents were checked for broken relative file links, with none found.

Import integration run on **15 October 2026**: **29 UI unit tests** and **51 backend tests** passed, alongside the original browser workflow. The isolated upload proof exercised all three converters with real offline validation and RDF4J persistence, including restart checks. The additional `test:imports` browser workflow uploaded synthetic ArchiMate, BPMN and PlantUML files through Vite, verified their graph revisions and original/RDF downloads, reloaded history, and checked malformed/native-file errors, cross-origin rejection and mobile width. It used a disposable test repository, not private reference models. Backend startup and format discovery were also checked through the normal port-5174 proxy.

Large-graph run on **16 October 2026**: **33 UI unit tests** and **52 backend tests** passed. TypeScript/Vue checking, production build, module boundary checks and the browser regression passed. The browser suite now uses a generated 500-entity workload with 359 relationships, an isolated prefix, connected tail, long labels and multiple layers. It checks connected sampling, 100/500-node limits, compact/card modes, automatic labels, SVG circles, readable zoom, focus beyond the drawing limit, expanded view and fitting after a narrow-screen resize. Desktop/mobile synthetic screenshots were inspected. A separate read-only browser check against the running port-5174 workspace displayed 100 entities and 281 relationships with finite positions and no page errors; no model content or screenshot was retained from that check. The normal backend was rebuilt and its existing RDF4J imports were reused. Vite reports a 582 kB graph chunk (179 kB gzip); it remains lazy-loaded when the graph view opens.

Full-screen addition on **16 October 2026**: the graph uses native browser fullscreen with an edge-to-edge viewport fallback, a collapsible filter/control panel and compact persistent scope indicators. The panel is beside the canvas on desktop and overlays it on mobile. Element/relationship filters remain active across enter/exit; relationship filters now use the semantic type IRI when supplied, independently of authored edge labels. Escape, browser-driven exit, keyboard focus containment/restoration and body-scroll cleanup are handled. See [full-screen instructions](../ui/README.md#full-screen-architecture-network). Validation: **34 UI tests**, module boundaries, production build and the browser workflow, including native/fallback fullscreen, painted canvas checks, filters, focus, exit and mobile screenshots.

Portable extraction verification on **16 October 2026**: **43 UI unit tests** and **7 Python projector tests** pass. Both production builds, module boundaries, the existing browser regression and the new RDF-to-static/Vue browser workflow pass. The latter uses only the new synthetic portable-graph fixture. No backend code was changed for this extraction; tenant authentication and production deployment were not tested.

Graph usability update on **17 October 2026**: the platform now presents a search/action toolbar and a collapsible side panel with Context, Filters, Display and nesting, and Selection. Ranked keyboard-accessible entity search replaces the Start from dropdown; path destinations use the same search component. Search navigates to a neighbourhood rather than removing every nonmatching neighbour. The shared renderer removes the post-layout coordinate swap, separates overlapping sibling bodies/containers, and suppresses conflicting automatic compact labels. Source diagram coordinates remain unchanged.

A read-only check of an existing imported model found 18 overlapping body pairs in the initial 100-node projection and 161 at 500 nodes before the fix; the revised renderer measured zero at both counts and in 500-node card mode. Only aggregate diagnostics were retained; no model content or private screenshots were saved. Regression coverage now asserts zero body overlap for generated large-graph fixtures, search across excluding filters, no-match feedback, keyboard suggestions and fullscreen focus handling. The reference repository remains read-only. Rich source-view publication from the live API remains a separate integration step.

Verification for the 17 October update: **46 UI unit tests**, TypeScript checking, both production builds, module-boundary checks and both browser workflows passed. Desktop/mobile screenshots use synthetic fixtures only.

## Automatic import snapshot lifecycle

`GraphSnapshots` runs the portable Python projector in a bounded child process. New ready imports are queued after RDF4J publication; ready imports without artifacts are backfilled at startup from their local canonical TriG. Snapshot errors do not change import status or delete RDF. A separate single worker prevents concurrent projections. Artifacts are immutable under `/var/linked-archi/imports/{id}/graph-snapshot-v1/`; increment the cache-directory version when changing the generated contract/profile in a way that requires regeneration.

The Vue graph component accepts optional `searchEntities` and `loadNeighbourhood` callbacks. Only the host/HTTP adapter knows platform routes; the reusable renderer and core still have no platform dependency. Search uses debounce and cancellation; changing imports, focus, depth or view cancels stale neighbourhood results. The static host remains independent of the platform.
