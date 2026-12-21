# Linked.Archi Platform

The current platform is a **local upload-and-explore prototype** with a modular Vue workspace, a Kotlin API, background conversion/validation and snapshot workers, and RDF4J storage. This documentation distinguishes that implementation from the planned shared, authenticated platform.

## Which page should I open?

| Address | What runs there | Start command |
| --- | --- | --- |
| <http://127.0.0.1:5174/> | Current Vue workspace: imports, graphs, capability maps and reports | `npm run dev` |
| <http://127.0.0.1:18082/> | Java backend, `/api` routes and the earlier static upload interface | `make up` |
| <http://127.0.0.1:18080/rdf4j-server/repositories/linked-archi> | RDF4J repository endpoint; not a workspace UI | `make up` |
| <http://127.0.0.1:8000/> | This MkDocs documentation site | `make docs` |

Run commands from `tools/platform/linked-archi-platform`. Install frontend dependencies once with `npm run setup`. See [local development](local-development.md) for backend prerequisites and [documentation setup](documentation.md) for the separate documentation environment.

The Vue workspace proxies `/api` to port 18082. The older page and Vue therefore use the same backend imports. The backend does **not** serve the Vue build yet; opening port 18082 will not show the new workspace.

## Start here

- [Repository and runtime](repository.md): directories, entry points, ports, module boundaries and data flow, with Mermaid diagrams.
- [Integrator's guide](integrators-guide.md): building on the hosted platform: the starter, the Workspace with your name, colours and screens, a page of your own, and programs with a key.
- [Vue workspace guide](../ui/README.md): import formats, source views, live search, fullscreen, exports and standalone viewer.
- [Backend and API](../app/README.md): HTTP routes, workers and storage limits.
- [Requirements](requirements.md) and [target architecture](architecture.md): the proposed full platform.

## Implemented versus planned

| Implemented locally | Still planned |
| --- | --- |
| ArchiMate Exchange, BPMN and PlantUML uploads | Remaining converter inputs and direct RDF upload/integration |
| Offline SHACL validation during imports | Editable validation/derivation catalogs and execution workbenches |
| Persistent RDF4J imports and matching graph snapshots | Tenant/workspace authorization, OIDC and durable distributed jobs |
| Vue graph explorer, capability maps and inventory reports | Shared query/visualization catalogs and hosted MCP integration |
| Browser-local capability-view definitions and exports | Cloud deployment and coordinated production recovery |
| Portable projector, graph core and standalone viewer | Semantic model editing and modeller integration: the editing track, now planned beside V1 |

Snapshot source positions reproduce available coordinates, not full ArchiMate symbols, styles or connection routing. BPMN DI and UML-specific source-diagram layouts still require adapters. All current platform services are local prototypes; the planned architecture diagrams are not claims of deployed services.
