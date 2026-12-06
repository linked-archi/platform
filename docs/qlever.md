# QLever evaluation — superseded

**Historical record, superseded on 2026-09-27.** The user selected RDF4J after reviewing the unconfirmed RDF 1.2 / SPARQL 1.2 support in QLever. The active backend design is [RDF4J Server with NativeStore](rdf4j.md). No QLever instance was deployed and no stored model data needs migration. The remainder records the earlier proposal and its unexecuted acceptance checks; its recommendations and approval wording no longer govern implementation.

## Decision and status

The user prefers an RDF triplestore, naming QLever, and is considering deployment on an instance. Adopt an RDF backend for the first release and evaluate QLever first. Use a DigitalOcean Droplet as the proposed pilot topology. This supersedes the earlier proposal to query SQL element/relationship projections on App Platform.

QLever is a candidate, not yet an installed or tested dependency in this project. The existing Java/RDF4J proof establishes conversion and validation, not QLever compatibility. Do not substitute a different engine without reporting the result of the QLever evaluation.

## Verified upstream capabilities

Official documentation was retrieved on 2026-09-27. Pin and test a particular release before relying on these capabilities; current documentation is not proof that every older image supports them.

| Topic | Upstream evidence | Consequence for this platform |
| --- | --- | --- |
| Queries and named graphs | [QLever README](https://github.com/ad-freiburg/qlever/blob/master/README.md) documents SPARQL 1.1, federation and named graphs | Views can query model RDF and its pinned ontology graphs |
| Live mutation | [Update reference](https://docs.qlever.dev/update/) documents SPARQL Update and Graph Store HTTP GET/PUT/POST/DELETE | Uploads can load new graphs into the running service |
| Privileged operations | [Update reference](https://docs.qlever.dev/update/) requires an access token unless checks are explicitly disabled | Keep writes private and send credentials in the Authorization header |
| Restart persistence | [Qleverfile settings](https://docs.qlever.dev/qleverfile/) describes `PERSIST_UPDATES` and `<NAME>.update-triples` | Enable persistence and retain the delta with the matching base index |
| Update-heavy workloads | [Rebuild reference](https://docs.qlever.dev/rebuild-index/) explains that many update triples can become less efficient than the base index | Measure import/query behaviour and schedule controlled rebuilds |
| Rebuild operations | [Rebuild reference](https://docs.qlever.dev/rebuild-index/) documents `qlever rebuild-index`, extra disk and interruption at restart | Budget old/new index space and define write pause and cutover |
| Runtime options | [Quickstart](https://docs.qlever.dev/quickstart/) documents Debian/Ubuntu, Apple Silicon and containers | A Linux Droplet is a supported deployment direction |
| Standards details | [Compliance reference](https://docs.qlever.dev/compliance/) records numeric datatype and certain OPTIONAL/EXISTS deviations | Compare application queries and term handling against RDF4J |

These pages establish RDF/SPARQL 1.1 capabilities. They do not establish native support for the RDF 1.2 triple terms produced by this converter or application-level per-workspace access control. These remain evaluation and application-design work, respectively.

## Responsibility split

- **QLever:** model, relationship, view, provenance and ontology graphs; SPARQL for catalogue, graph and capability views.
- **RDF4J/converter worker:** source conversion, RDF parsing, SHACL validation and graph-load preparation.
- **PostgreSQL:** identities, memberships, sessions, jobs, version publication and exact graph manifests.
- **Artifact storage:** sources, byte-preserved canonical TriG, validation reports and semantic bundles.
- **API:** user authorization, safe query construction, graph scope, request limits and UI JSON responses.

Architecture data remains RDF throughout. JSON is the response format for selected visualisations. SHACL execution remains in the existing worker even when QLever is the query service.

## Dataset and version layout

Keep resource identities stable across versions. Assign separate stored graph IRIs to each workspace/version/attempt and semantic role. For example:

```text
Stable concept:
https://model.example.org/workspaces/demo/archimate/commerce/element/billing

Stored graph for one import attempt:
https://model.example.org/workspaces/demo/versions/version-a/attempts/attempt-a/graph/semantic
```

The publication manifest binds stored graph IRIs to canonical converter graph IRIs, roles, counts, artifact hashes and the pinned ontology graph set. The four converter roles remain semantic, model, views and provenance. Validation reports can use a separate version role. Shared ontology bundles have immutable bundle-specific graph names; a new bundle does not overwrite the one used by old versions.

The loader reads canonical TriG through RDF4J and prepares one graph at a time for Graph Store HTTP, or uses an equivalent tested SPARQL Update load. Preserve blank-node identity across the dataset: splitting it into separate HTTP requests can turn one cross-graph blank node into different nodes. The proof must test this; use a documented reversible skolemization mapping or a verified dataset-preserving load method where needed. Canonical artifacts retain the exact original dataset.

Load all graph roles into a fresh attempt namespace, verify their contents, then publish their manifest with one PostgreSQL transaction guarded by the job lease. There is no cross-database transaction. Partial loads remain unpublished, and retries do not mutate another attempt's graphs. Use idempotent graph replacement within an unpublished attempt and reconcile ambiguous HTTP outcomes before publication.

## Query and isolation contract

The API resolves graph identifiers from an authorized manifest and uses fixed SPARQL templates with safely bound RDF terms. Every model pattern and ontology lookup is explicitly scoped. Initial templates cover:

1. Element catalogue, labels, type filtering and properties.
2. Directed relationship neighbourhoods using `arch:source` and `arch:target`.
3. Capabilities and composition/aggregation edges, with subclass lookup in selected ontology graphs.
4. Model/view summaries and provenance details.

Keep relationship identity so direct triples do not duplicate visible edges and parallel qualified relationships survive. Compare QLever results against the RDF4J fixture expectations, including multiple capability parents and disconnected nodes. Detect cycles in the API before building a finite display hierarchy.

An initial shared QLever index is proposed behind this controlled API boundary. A named graph is not a permission boundary, and the privileged token does not identify an application user. Keep the port private and do not proxy arbitrary client queries or graph-store requests. Test workspace separation with identical labels/source IDs and deliberately overlapping resource IRIs in synthetic datasets, not only different namespaces.

If the product needs an end-user SPARQL editor, decide its trust model separately. Dedicated workspace/organisation indexes are one option. A shared-store authorizer needs structural validation of graph/dataset selection, subqueries, federation and all executable operations; wrapping user text in a `GRAPH` clause is insufficient.

## First compatibility experiment

Run a local, isolated QLever service with a recorded image digest/version and temporary synthetic data.

| Check | Acceptance evidence |
| --- | --- |
| Canonical input | Rebuilt converter output retained with hashes and version pins |
| RDF 1.2 | Qualified/direct relationships and `rdf:reifies` triple terms survive load and query/export, or an explicit compatibility decision is required |
| Graph roles | Semantic/model/views/provenance remain distinct; queries do not union history |
| Blank nodes | Shared cross-graph nodes and internal links retain identity through the chosen loader |
| Literals | Language tags, escaping, long strings, numeric datatype/range and important lexical distinctions checked against source RDF |
| Actual queries | Catalogue, neighbours and capability hierarchy agree with RDF4J; include the existing graph-query pattern |
| Live updates | Import A, import B, replace an unpublished attempt, delete B and re-import without mandatory full rebuild per upload |
| Publication | Interrupted multi-graph load never exposes partial data or replaces the prior successful version |
| Persistence | Inserts and deletes survive clean restart, process interruption and the tested restore procedure |
| Isolation | API rejects cross-workspace graph selection and queries return no unauthorized-manifest facts |
| Maintenance | Controlled write pause, rebuild and cutover preserve published versions and subsequent persisted writes |
| Capacity | Memory/disk/latency recorded for indexing, successive uploads, queries and rebuild with co-located services |

The converter fixture produces 151 statements, five elements, four relationships and four capabilities, including a capability with two parents. Extend it with two versions/workspaces, literal edge cases, cross-graph blank nodes and cyclic capability input for this experiment.

The compliance documentation notes that QLever returns integer values as `xsd:int` and uses a signed 60-bit representation. Its query/export output must not be assumed to reproduce arbitrary source numeric types or lexical forms. Preserve canonical artifacts regardless; treat any loss affecting required application semantics as a selection issue.

If RDF 1.2 support fails, report the exact failing input and query. Then choose either an explicitly specified compatibility representation in QLever, retaining canonical RDF and a reversible mapping, or an engine whose tested release supports the required terms. Do not silently remove reification/provenance statements to obtain a passing import.

## Operational fit

The initial assumption is occasional uploads followed by many reads. QLever is plausible for that workload based on its documented query and live-update capabilities. Frequent interactive editing needs its own measurement.

Start with one shared service and one import at a time for the pilot. Enable persistent updates, bound query/import resources, and operate rebuild with a write pause and verification as described in the [deployment plan](deployment.md). A tiny fixture test is a compatibility result, not a scale or durability guarantee.
