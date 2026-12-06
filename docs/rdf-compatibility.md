# RDF dataset compatibility

Verified subset: **18 October 2026, RDF4J 6.1.0, Java 25**. The parser, context mapping and HTTP storage proofs now cover default graphs, named IRI graphs, blank-node graph names, shared blank nodes and RDF 1.2 terms. Direct RDF upload and selectable export formats are **not yet exposed in the platform UI or API**.

## Qualified paths

| Format | Ordinary RDF graph | Multiple contexts, including blank-node names | RDF 1.2 triple terms and directional literals |
| --- | --- | --- | --- |
| TriG | Pass | Pass | Pass, including nested terms |
| N-Quads | Pass | Pass | Pass, including nested terms |
| Turtle | Pass | Reject: cannot preserve named contexts | Pass for a default graph |
| N-Triples | Pass | Reject: cannot preserve named contexts | Pass for a default graph |
| RDF/XML | Pass | Reject: cannot preserve named contexts | Explicitly gated as unqualified |
| JSON-LD | Pass, local contexts only | Pass | Explicitly gated as unqualified |

These are synthetic fixture results for the pinned parser/writer implementation, not a full standards conformance claim. The six input formats pass parser → canonical TriG → physical graph mapping → serialization → mapping restoration → original-format export checks in memory. The separate HTTP proof loads an extended TriG dataset, reads N-Quads, restores logical contexts and exports both TriG and N-Quads through an actual RDF4J NativeStore server.

Checked terms include exact decimal `01.20` and integer `007` lexical forms, boolean `1`, empty strings, language-tagged Unicode, Unicode graph IRIs, Arabic RTL literals and nested triple terms. One blank node appears across three contexts. Another is simultaneously a graph name and a subject/object, including inside nested terms. Graph names and those references must remain connected; matching statement counts alone is insufficient.

## Logical contexts and storage bindings

`DatasetGraphMapping` records an explicit binding for every nonempty logical context:

| Logical context | Physical representation | Restoration |
| --- | --- | --- |
| Default graph | Revision-owned named IRI | Statements return to the default graph |
| Named IRI graph | Revision-owned named IRI | Original graph IRI returns; resource IRIs inside statements remain unchanged |
| Blank-node graph | Revision-owned named IRI | A fresh blank node becomes the graph name and all references to that graph node |

For a blank-node graph, all occurrences of that particular node are replaced with its physical graph IRI, recursively inside triple terms. This reversible internal skolemization prevents HTTP parser blank-node renaming from breaking graph-node identity. Other blank nodes remain blank nodes. Source terms that collide with allocated storage graph IRIs are rejected. Canonical source RDF is retained independently and is never overwritten with physical identifiers.

**Query consequence:** `isBlank` and graph-name results over physical storage differ from logical RDF for skolemized graph nodes. The future query gateway must expose this distinction and implement logical dataset binding/result restoration, or explicitly reject operations it cannot preserve. The mapping proof does not claim arbitrary SPARQL queries over physical storage are semantically identical to queries over the original dataset.

Mappings reject duplicate, missing, extra or foreign graph bindings. The local limit is 32 nonempty contexts. RDF statement models do not retain declarations of empty named graphs; empty-graph inventory needs separate registry metadata. Blank-node labels are revision-local identifiers, not stable cross-import IDs. Mapping all contexts together preserves shared identity; separate per-graph parses must not replace this path.

```mermaid
flowchart LR
    Input[Qualified RDF parser] --> Canonical[Canonical logical dataset]
    Canonical --> Bindings[Explicit context and role bindings]
    Bindings --> Physical[Revision-owned IRI graphs]
    Physical --> Store[RDF4J transaction]
    Store --> Read[Single N-Quads response]
    Read --> Restore[Restore logical contexts and graph nodes]
    Restore --> Check[Whole-dataset isomorphism]
    Check --> Export[Qualified RDF export]
```

The current converter importer writes version 2 of `graph-manifest.properties`, with original context kind, original value, physical IRI and role. Its adapter assigns roles once using its known converter convention; readers select the saved `asserted` role. Existing unversioned import manifests retain their legacy read path. Versioned manifests with missing roles or an unknown version fail; they never fall back to guessing graph IRIs.

Default/blank-node mapping is qualified by the reusable component and HTTP proof. The current converter upload path still requires its existing named-IRI output. No new upload format has been advertised, and no existing stored import is migrated by this change.

## Explicit capability failures

`RdfExportCapabilities` checks the selected dataset and format before serialization:

| Code | Meaning |
| --- | --- |
| `RDF_GRAPH_CONTEXT_LOSS` | A single-graph format would discard a named context; choose TriG or N-Quads |
| `RDF12_FORMAT_NOT_QUALIFIED` | RDF/XML or JSON-LD requested for triple terms or directional literals |
| `RDF_FORMAT_NOT_QUALIFIED` | Format outside the tested subset, including BinaryRDF statement export |

These are internal Java capability errors ready for a future export API; they are not new HTTP error contracts. Writers still need to report syntax-specific serialization errors. Turtle/TriG writers disable numeric abbreviation to retain literal lexical forms.

RDF4J 6.1.0 BinaryRDF statement export loses literal direction in the earlier transport probe. Statement reads therefore use N-Quads; tuple queries use RDF4J binary results. JSON/XML SPARQL result fidelity and the public typed query/MCP envelope remain separate qualification work.

The extended fixture also exposed two implementation details:

- The previous comparison helper could reject equivalent datasets containing blank nodes inside nested triple terms. It now compares those components through a structural representation; a negative test verifies that swapping blank-node links still fails.
- RDF4J's unscoped query default can behave as a union of graphs. The HTTP proof selects the actual default graph explicitly through `SimpleDataset` and `RDF4J.NIL`, and separately tests `GRAPH ?g` with a blank-node graph name. The future gateway must bind the selected logical dataset explicitly; a missing graph selection must never mean “all repository data.”

## Run and inspect the evidence

From the platform directory, with Docker running and the existing synthetic ArchiMate converter fixture prerequisites available:

```sh
make verify-rdf-compatibility
make verify-contracts
make docs-build
```

The first target runs the Java/parser/mapping/API suite and then the isolated HTTP recovery proof. Java tests do not stage converter or semantic assets. The HTTP runner uses only the ArchiMate converter JAR to produce its existing synthetic baseline; it records its hash. It does not require the sibling semantic asset checkout or change runtime dependency locks.

Evidence locations:

- `app/build/test-results/test/`: 91 Java tests, including six syntax paths, dataset mapping, explicit capability failures, changed-identity rejection and legacy/versioned manifest boundaries.
- `app/build/contract-fixtures/`: five current API response examples checked against OpenAPI.
- `.local/proofs/run.*/`: converter/JVM/image hashes, server logs, initial load, rollback, committed insert/delete, clean restart, process-kill recovery and cold backup/restore checks.
- `contracts/adapters/`: all six RDF descriptors marked `rdf-fixture-proof`, while `platformStatus` remains `planned`.

The successful extended HTTP run verifies **151 converter statements plus 37 synthetic/state statements across 13 contexts**. Every recovery stage checks both native default/blank-node contexts and their mapped equivalents, then restores and exports the logical dataset. Successful test projects and volumes are removed; failed test resources are stopped and retained with diagnostics. Development volumes and proprietary models are not used.

## Remaining implementation gates

The registry and loader still need authenticated graph allocation, persisted bindings, profile selection, bounded upload parsing, package handling and explicit logical query datasets. JSON-LD remote contexts require a controlled acquisition policy. Empty graph inventories, external-live consistency and backend alternatives require their own proofs. This increment qualifies the storage/serialization subset; it does not complete tenant isolation, typed query results, MCP fidelity or direct RDF upload.

Next: qualify SHACL/derivation execution and the public typed result contract, then finish tenant API contracts before the PostgreSQL/identity foundation in the [implementation plan](plan.md).
