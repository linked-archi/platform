# Platform capability inventory

Baseline: **14 October 2026**. The platform is a local upload-and-explore prototype. Several other projects contain substantial reusable functionality; they are not yet one authenticated platform. This inventory distinguishes implemented local behavior, existing components that need integration, and new work. Update **15 October 2026**: the Vue upload/history flow and backend now support ArchiMate Exchange XML, BPMN and PlantUML.

The [requirements](requirements.md) define the expanded release. Earlier platform verification remains in [discovery evidence](discovery.md); MCP verification is recorded separately. Those records describe completed local checks, not a new full-suite run or a cloud deployment.

## Existing components and their boundaries

Paths below are relative links into this workspace. Each component should keep its own release/version boundary.

| Component and evidence | What exists | Platform gap and intended reuse |
| --- | --- | --- |
| [Platform prototype](../app/README.md), [Kotlin source](../app/src/main/kotlin/org/linkedarchi/platform), [verification](discovery.md) | ArchiMate Exchange XML, BPMN and PlantUML upload; background conversion and offline SHACL; immutable import artifacts/history; RDF4J loading; relationship graph and capability map; original/RDF/report downloads | No accounts, tenants, PostgreSQL queue, connectors or managed catalogs. Extract the tested import, artifact and projection behavior into the hosted application |
| [Vue workspace](../ui/README.md), [module architecture](ui-modules.md) | New dataset-first portal; separately packaged capability landscape/treemap/matrix, relationship graph and report renderers; local definition editor/catalog; import/export; prototype API and generic generator-result adapters | Implemented initial frontend slice with synthetic fixtures. Tenant/session APIs, shared catalogs, generator configuration/execution and the remaining V1 workflows still need integration |
| [RDF4J runtime](rdf4j.md), [HTTP harness](../integration/README.md) | Java 25 / RDF4J 6.1.0 HTTP and NativeStore proof, named graph and RDF 1.2 checks, transaction/restart/cold-restore exercises | Service credentials and operation boundaries, ambiguous-commit recovery, coordinated full-platform backup and representative capacity remain release gates |
| [Converters](../../../converters/linked-archi-converters/README.md), [module registry](../../../converters/linked-archi-converters/settings.gradle.kts) | Six notation converters, common identity/provenance/output contracts, mapping configuration, validation and CLI packaging | ArchiMate, BPMN and PlantUML are wired into the local prototype with fixtures, staged JAR hashes and offline validation. Structurizr, Backstage and LeanIX still require integration; hosted qualification remains work for all six |
| [LeanIX pull](../../../converters/linked-archi-converters/docs/leanix/pull.md) | Schema introspection, fact-sheet GraphQL acquisition, diagram REST acquisition and webhook ingestion utilities | Wrap acquisition as a tenant-owned connector with secrets, schedule, status, retries and retained source snapshots; fetching is separate from conversion |
| [Backstage pull](../../../converters/linked-archi-converters/docs/backstage/pull.md) | Fetches catalog descriptors from a manifest of GitLab repositories; records resolved source commits | Integrate the existing GitLab mode first. It is not a general Backstage live API connector or an already implemented GitHub connector |
| [Semantic assets](../../../../linked-archi-meta/README.md) | Core/modeling-language ontologies, taxonomies, metamodel manifests, SHACL shapes, viewpoints, visual notation and deliverable templates | Publish pinned bundles into the platform registry; resolve imports offline during jobs; preserve upstream ownership and licenses |
| [Derivation assets](../../../../linked-archi-meta/modelingLanguages/archimate/3.2/archimate3.2-derivation-rules.ttl), [ArchiMate 4](../../../../linked-archi-meta/modelingLanguages/archimate/4.0/archimate4-derivation-rules.ttl), [TIME](../../../../linked-archi-meta/frameworks/TIME/time-derivation.ttl) | RDF definitions using SHACL SPARQL rules, including provenance and valid/potential relationship distinctions | Assets and an isolated [qualification runner](rule-qualification.md) exist, with representative rule/shape cases and bounded iteration; hosted execution, complete rule coverage, versioned outputs and execution UI remain |
| [APM](../../../ai-enablement/linked-archi-apm/README.md), [query catalog](../../../ai-enablement/linked-archi-apm/skills/linked-archi-query/assets/templates/catalog.json) | Profiles, vocabulary/capability checks, 43 documented query templates, analysis patterns, remote acquisition and local validation tools | Seed the platform query catalog through an adapter; preserve capability gating and provenance. CLI availability does not establish tenant-safe server execution |
| [MCP server](../../../ai-enablement/linked-archi-mcp/README.md), [verification](../../../ai-enablement/linked-archi-mcp/docs/verification.md) | Shared HTTP server, seven read-only tools, dataset discovery, tenant grants, API keys/JWT validation, scoped RDF4J/generic SPARQL, profile verification, Docker/demo/cloud templates | No live platform registry integration or actual cloud/client qualification. Startup configuration and verification caches are local to each process. Integrate platform authorization/publications and approved catalog revisions |
| [Navigator](../../../vis/linked-archi-static-navigator-v2/README.md), [workbench](../../../vis/linked-archi-static-navigator-v2/src/components/SparqlWorkbench.tsx) | Older React/TypeScript browsing, resource detail, D3 graphs, client SPARQL workbench, session Turtle upload and static resource pages | Not selected as the platform baseline. User chose a fresh Vue implementation after review. Do not import its bundled dataset; keep this sibling project separate. Browser WebMCP is separate from the shared HTTP MCP service |
| [la-gram](../../../modellers/la-gram/README.md) | RDF-first diagram/catalog/matrix editing, metamodel-driven notation, SHACL, RDF/Exchange import, SVG/PNG export, graph exploration, local history and Yjs collaboration | Main phase-two modeller candidate. Read-only view rendering may be reused in V1 through an adapter; local files/history/collaboration rooms do not supply platform authorization or publication semantics |
| [la-generate](../../../generators/la-generate/README.md), [GraphSource](../../../generators/la-generate/src/main/kotlin/archi/linked/generate/GraphSource.kt) | Deliverable-template SPARQL sections, Handlebars rendering, HTML/Markdown/Mermaid and graph output | Candidate execution adapter. Current file loader assumes Turtle, uses RDF4J 5.1.0/JVM 21 and loses typed terms in string results; parameter substitution and output isolation need adaptation |
| [Capability generator v2](../../../generators/cap-map-gen-v2/README.md), [RdfGraph](../../../generators/cap-map-gen-v2/src/main/kotlin/archi/linked/capmap/RdfGraph.kt) | SPARQL-configured capability hierarchy, numeric/categorical/list overlays, interactive HTML and view rendering | Seed visualization/query definitions; qualify against platform datasets and typed results. Current file loader assumes Turtle; a whole export cannot silently flatten graph boundaries |
| [rdf2docs](../../../generators/rdf2docs/README.md) | Turtle/TriG to model context Markdown and HTML resource pages | Export job adapter, with authorized inputs, escaped content, bounded output and retained provenance |

Duplicate `copy` directories and older generator variants are not selected as additional platform dependencies. Reuse active components above; choose exact revisions during the foundation milestone.

## Supporting examples and alternative implementations

These projects also contribute useful prior work. Their documented features are inputs to component selection, not additional completed platform features.

| Project | Contribution and planned treatment |
| --- | --- |
| [Example architecture project](../../../converters/example-architecture-project/README.md) | Multi-notation source layout, converter scripts, diagram indexes and GitLab CI. Reuse as a connector/import acceptance fixture and onboarding example |
| [Example aggregation graph](../../../converters/example-archi-graph/README.md) | Pre-converted RDF source index, acquisition, governance shapes and publication workflow. Use to test already-converted RDF integration and dataset composition |
| [Viewer implementation/documentation](../../../linked.archi-viewer-docs/README.md) | Another Navigator-oriented browser implementation with parsing/search/query/graph work. Reference only; the new Vue workspace is the selected portal |
| [Graph analyst](../../../ai-enablement/linked-archi-graph-analyst/README.md) and [skills collection](../../../ai-enablement/linked-archi-skills/README.md) | Additional agent instructions, SPARQL patterns and evidence contracts. Review for reusable tests/templates; APM remains the initial catalog integration baseline |
| [Meeting agent](../../../ai-enablement/la-meeting-agent/README.md) | Explicitly a specification draft with no runtime. Candidate phase-two text-to-reviewed-change input; do not count it as implemented ingestion |
| [Excalidraw collaboration demo](../../../modellers/excalidraw-linked-archi-yjs-demo/README.md) | Semantic canvas, Yjs/Hocuspocus, RDF export and client validation demonstration. Phase-two alternative/input experiment; la-gram is the primary modeller candidate |
| [Semantic asset documentation generator](../../../generators/semantic-asset-doc-generator-custom/README.md) | Static ontology/shape/taxonomy/metamodel/viewpoint/template documentation. Reuse generated documentation and inspect a possible controlled export adapter; it is separate from dataset query authorization |

## Input support baseline

“All supported formats” means the source formats actually accepted by these converters, plus the explicit RDF formats below. It does not mean every syntax or feature of every modeling tool. This table is the V1 integration target; the first three rows now work through the Vue upload UI. RDF and the remaining converters are still integration targets.

| Input family | V1 accepted input | Existing adapter | Qualification boundary |
| --- | --- | --- | --- |
| ArchiMate | Open Group Model Exchange XML | `converter-archimate` | Native Archi/coArchi `.archimate` requires an upstream Exchange export; it is not an accepted native format |
| BPMN | BPMN 2.0 XML, with supported diagram information | `converter-bpmn` | Explicit full/BPMN Lite mapping selection; disclose mapping/diagram omissions |
| PlantUML | Supported class, component, sequence and use-case text | `converter-plantuml` | Test the supported parser subset; do not promise every PlantUML dialect, include directive or external renderer |
| C4 / Structurizr | Workspace JSON | `converter-structurizr` | `.dsl` requires upstream JSON export. Preserve warnings for unsupported source constructs |
| Backstage | Catalog YAML, including multi-document input and declared index/source-map bundles | `converter-backstage` | Seven documented catalog kinds; extension mapping is explicit. Repository pull starts with the existing GitLab implementation |
| LeanIX | Supported fact-sheet JSON export and diagram exports, with configuration/index files | `converter-leanix`, `leanix-pull` | Declare v3/v4 mapping, tenant schema and unsupported fields. Generic arbitrary JSON is not an import format |
| RDF dataset | TriG, N-Quads | New platform Rio import adapter | Preserve original contexts, blank nodes, literals and supported RDF 1.2 terms; scope stored contexts using a manifest |
| RDF graph/document | Turtle, N-Triples, RDF/XML, JSON-LD | New platform Rio import adapter | Preserve JSON-LD named graphs when present; assign graph-only/default-graph data an explicit binding. Remote JSON-LD contexts use a pinned resolver |

Every row needs a conforming fixture, a malformed fixture, known identifiers/counts, a mapping-loss report and a platform end-to-end test. RDF 1.2 support is qualified per parser/writer/backend; the ability to parse ordinary RDF does not prove triple-term support. N3 and native authoring-tool formats are not implied by similar filename extensions.

## Integration support baseline

| Source mode | Existing evidence | V1 platform deliverable |
| --- | --- | --- |
| Browser/API upload | Local ArchiMate/BPMN/PlantUML path | Upload all listed source/RDF formats and bounded manifest bundles |
| Git revision | APM acquisition; Backstage pull | Tenant-configured HTTPS Git source, selected paths, resolved commit, full snapshot refresh and conversion/RDF import |
| HTTPS RDF document | APM source acquisition | Credential-aware bounded fetch, redirect/host policy, hash/ETag metadata, manual/scheduled refresh |
| LeanIX workspace | Existing pull CLIs | Connection test, schema/mapping setup, fact-sheet/diagram selection, snapshot acquisition and conversion |
| Backstage descriptor estate | Existing GitLab pull CLI | Editable source manifest, source commit provenance, explicit partial-failure handling and conversion |
| Existing SPARQL repository | MCP endpoint adapters | Register exact graph scope for live read-only access, or copy a bounded snapshot into managed storage; expose consistency/freshness differences |

## Compatibility findings that determine the implementation order

1. **Graph identities differ today.** The prototype preserves converter IRIs in canonical TriG, but stores contexts as `https://model.localhost/imports/{importId}/graphs/{index}`. [RdfStore](../app/src/main/kotlin/org/linkedarchi/platform/RdfStore.kt) writes the mapping in `graph-manifest.properties`. Consumers must use that manifest; guessing `/graph/semantic` in the repository is incorrect.
2. **RDF 1.2 support differs across components.** The platform enables direct relationship triples and `rdf:reifies` triple terms. [MCP result decoding](../../../ai-enablement/linked-archi-mcp/src/backend.ts) currently rejects triple-term bindings. This affects queries returning those terms; it does not make every ordinary element query unusable. Add a tested typed result contract and capability gating.
3. **Dataset structure is not universally preserved.** Navigator and some generators assume Turtle. Feed them deliberate scoped projections or upgrade their loaders; retain a lossless canonical dataset separately.
4. **Validation is not derivation.** Successful converter SHACL validation does not execute the semantic asset repository's derivation rules. [la-gram metamodel loading](../../../modellers/la-gram/src/metamodel-manager/interfaces.ts) even records derivation/template assets as intentionally skipped. A dedicated qualified runner is required.
5. **Catalog metadata exists in different formats.** APM has query manifests; semantic assets have RDF deliverable templates; capability maps use YAML plus SPARQL. Preserve those payloads behind a common package manifest instead of replacing their semantic vocabularies.
6. **A SPARQL endpoint is not a write adapter.** The MCP generic adapter supports reads. Managed loading/publication/deletion require a backend-specific contract and qualification; RDF4J is the first supported managed backend.
7. **Cloud templates have different scope.** MCP's AWS/DO templates deploy the MCP tier. They do not deploy the full platform, user management, PostgreSQL queue, artifact store or ingestion workers.

## Readiness summary

| State | Capability |
| --- | --- |
| Locally implemented and supported by recorded tests | XML import/explore prototype; modular Vue workspace and synthetic adapter/browser checks; RDF4J fixture/storage proof; standalone MCP fixture/demo |
| Reusable components requiring platform integration and qualification | Other converters, pullers, APM catalog/profiles, viewers, generators, semantic shapes/rules, la-gram |
| New platform implementation | Tenants/workspaces/roles; connector management; durable jobs; dataset/publication registry; versioned editable catalogs; execution orchestration; platform MCP integration; operational UI/API; complete deployment/recovery |
| Phase two integration | Semantic model editing, review/merge, modeller saves, conflict handling, collaboration and write-capable agent workflows |

The complete V1 is not ready. The [implementation plan](plan.md) turns these gaps into ordered work with exit criteria.
