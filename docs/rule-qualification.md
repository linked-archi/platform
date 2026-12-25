# Validation and derivation qualification

Qualification last recorded on **25 December 2026**, with RDF4J 6.1.0 and Java 25. Use RDF4J `ShaclSail` for validation and an explicit bounded SPARQL CONSTRUCT adapter for derivation. The independent `qualification/rules/` module exercises this choice against pinned public semantic assets and synthetic models. It is **not integrated into the application, catalog, worker or MCP service**.

The [machine-readable evidence](../contracts/qualification/rules.json) records the checks, dependency-lock hash, qualification-source hash and outstanding gates. The sibling semantic repository, converter code and private architecture repositories are unchanged.

Runtime semantic assets [refresh independently from source](local-development.md#refresh-semantic-assets). This qualification retains exact input versions as evidence; it neither blocks runtime refresh nor automatically certifies refreshed content.

## What passed

| Area | Evidence | Scope limit |
| --- | --- | --- |
| ArchiMate 3.2 and 4 rule parsing | All 21 CONSTRUCT definitions in each pack pass preflight | Parsing is not behavioral coverage of every DR/PDR |
| Valid derivation | Real qualification rule plus DR1 produces transitive specialization, qualified relationships, RDF 1.2 `rdf:reifies`, rule and premise provenance | Representative DR1 fixture; 22 new statements, convergence after two iterations for each version |
| Potential derivation | Real PDR1 requires relationship-table permission and labels its output `Potential`; removing permission prevents the result | Representative PDR1 fixture |
| Certainty isolation | A potential premise does not become a premise for valid DR1 closure | Does not establish every promotion or mixed-rule case |
| Repeatability and source preservation | Identical reruns yield identical output; rerunning against the augmented fixture adds nothing; source model stays unchanged; derived TriG round-trips | In-memory boundary; durable publication is still future work |
| ArchiMate element shapes | Full selected element-shape packs accept a labelled component and reject self-composition | Synthetic positive/negative cases, not every constraint |
| ArchiMate relationship shapes | Full selected relationship-shape packs accept specialization between compatible components and reject an untyped endpoint | Includes the nested `sh:and`/`sh:or` structure in those packs |
| Derivation restrictions | Actual `DerivationRestrictions` constraint accepts specialization and rejects access to an active component | Runs the constraint separately from derivation |
| TIME validation | Actual shapes accept the complete assessment fixture and reject an out-of-range score | Required fields, class, datatype, enumeration/range and warning behavior are represented |
| Execution boundaries | Wrong query form, SERVICE, caller dataset, named input, custom functions, unsupported conditions and new blank nodes fail; iteration/output limits fail without returning partial results | Qualification adapter, not a security certification or hosted worker |

The selected asset files and hashes live in `config/rule-qualification.lock.json`, separate from the converter/runtime locks. The ArchiMate rule packs describe themselves as draft; a passing fixture does not change their status or establish specification completeness.

## Architecture

```mermaid
flowchart LR
    Assets[Pinned shapes, rules and ontology bundle] --> Preflight[Feature and query preflight]
    Snapshot[Explicit dataset snapshot] --> Scope[Prepare isolated default graph]
    Preflight --> Validation[SHACL validation]
    Scope --> Validation
    Validation --> Verdict[Verdict, target coverage and severity]
    Preflight --> Rules[Ordered CONSTRUCT execution]
    Scope --> Rules
    Rules --> Limits[Deduplicate and enforce limits]
    Limits --> Derived[Separate derived model]
    Derived --> Checks[Validate derived output]
    Checks -. future integration .-> Publish[Versioned graph publication and run lineage]
```

`QualifiedValidation` combines shapes and data in one validation transaction. Loading an explicit `sh:targetNode` shape first can otherwise fail against an empty graph before its intended data arrives. It checks engine-supported SHACL predicates and the selected target/query subset before execution. RDF4J documents partial SHACL support and exposes its supported predicates programmatically; the wrapper uses that API and supplements it with behavioral fixtures. [RDF4J SHACL documentation](https://rdf4j.org/documentation/programming/shacl/#supported-shacl-features).

Verdicts remain distinct:

- `conforms`: validation passes and at least one focus node is covered.
- `nonconforms`: the engine returns findings, retaining their individual severities.
- `no-targets`: no active explicit target matches. An engine's vacuous `sh:conforms true` report is not promoted to a covered success.
- Unsupported features, malformed queries and execution errors throw errors; they are not conformance outcomes.

Validation enables RDF4J subclass reasoning; derivation target selection follows explicit `rdfs:subClassOf` paths. Neither adapter performs general OWL reasoning or implicit import retrieval.

Coverage counts active targeted shapes and distinct focus nodes for the qualified explicit selectors. Subclass paths are considered. Deactivated shapes do not count. Warning-only findings still produce `nonconforms` in the pinned engine; a future workspace policy must decide whether they block publication without rewriting the raw verdict or severity.

`BoundedRules` operates on a separately prepared default graph containing the selected source snapshot and explicit ontology/table dependencies. It refuses named input rather than silently merging an entire repository. Its output is a separate model; it never updates input graphs. Resource targets use `targetNode`, `targetClass`, `targetSubjectsOf` or `targetObjectsOf`; literal focus nodes are outside this subset. `$this` is bound through the query API.

The runner honors explicit shape order and rule order. Equal-order rules evaluate against the same data, with their accumulated output added together. Lower-order output is available to higher-order rules. One-pass execution reports whether it actually reached stability; bounded fixpoint execution stops only when an iteration adds nothing, or fails at its limit. The module is a declared subset, **not general SHACL-AF conformance**.

## Limits and capability gates

The qualification runner accepts at most 100,000 input statements and 1,000 resource targets per target selection. Rules have a three-second query limit, a cooperative 30-second derivation deadline, at most 10,000 evaluations, up to 32 iterations and a caller-selected generated-statement limit capped at 100,000. One evaluation is capped at 100,000 returned statements. New blank-node generation is rejected because repeated generation can prevent convergence; existing input blank nodes may be carried through.

The Docker proof has a 2 GiB memory cap; the test JVM has a 1 GiB heap and a 240-second Gradle test-task limit, with an outer runner timeout and forced cleanup. JVM development assertions are disabled to match normal runtime behavior: the engine's assertion-time query serialization check made the large relationship-shape probes much slower. JUnit assertions remain active. Validation report output is capped at 1,000 findings, retaining the engine's truncation metadata.

Representative capability codes include `RULE_FEATURE_NOT_QUALIFIED`, `RULE_QUERY_FORM`, `RULE_SERVICE_FORBIDDEN`, `RULE_DATASET_OVERRIDE`, `RULE_INPUT_SCOPE`, `RULE_NONDETERMINISTIC_TERM`, `RULE_GENERATED_LIMIT`, `RULE_ITERATION_LIMIT`, `VALIDATION_FEATURE_NOT_QUALIFIED` and `LEGACY_RDF_STAR_NOT_QUALIFIED`. These are internal Kotlin exceptions, not new HTTP error contracts. The legacy-syntax guard is conservative and can also reject that syntax inside query text literals/comments; it is not a general syntax migration parser.

The worker still needs hard cancellation, network isolation, tenant concurrency quotas, bounded snapshot acquisition and controlled dependency resolution. The small function allowlist (`SHA1`, `SHA256`, `fn:concat` and `fn:substring` for the derivation rules; `fn:substring-before`, `fn:substring-after` and the `xsd:integer` cast, which the ArchiMate 4.0 element shapes use for multiplicities) is sufficient for the tested packs, not arbitrary user-defined SPARQL functions. No ontology import is downloaded by the adapter.

## TIME derivation remains gated

Both TIME CONSTRUCT strings parse in RDF4J 6.1.0. **Parsing alone does not qualify them for the platform's RDF 1.2 path.** They annotate embedded triples in subject position using legacy RDF-star syntax. The declared runner subset refuses that form. A reviewed migration must represent the fact using an explicit reifier, RDF 1.2 `rdf:reifies` and its provenance, then prove serialization and query behavior.

The two TIME shapes also omit `sh:order`. The movement calculation depends on `previousDisposition`, and its “only if absent” guard can preserve an early `NewAssessment` result. A synthetic regression reproduces that dependency pattern: equal-order execution computes the early result, while explicit previous-disposition-before-movement ordering computes the intended result. The original TIME pack is not executed through a hidden rewrite.

Before enabling TIME derivation:

1. Create a separately versioned, reviewed RDF 1.2-compatible pack or adapter output; retain the original pack hash and transformation lineage.
2. Declare previous-disposition before movement explicitly.
3. Test prior/current assessment dates, ties, absent history, every movement category and manually asserted overrides against expected outputs.
4. Validate the derived result and retain both rule-level provenance and platform run-level lineage.

No source-pack changes were made by this qualification. TIME validation can be qualified independently of TIME derivation.

## Run and maintain the proof

From the platform directory:

```sh
make qualify-rules              # Verify pinned assets and execute the qualification suite
make record-rule-qualification # Execute, then refresh the committed summary only on success
make verify-contracts          # Check summary freshness and the other platform contracts
make docs-build
```

Prerequisites are Docker, Python 3, and the selected files in `.local/meta-assets`, which `make meta-assets` assembles from the Meta module checkouts, or an explicit `SEMANTIC_ASSETS` directory with the same layout. Gradle downloads its dependencies in the pinned build container; this is not an offline build. The proof never connects to the development RDF4J repository or reads private architecture data.

For an intentional dependency update, use `make meta-assets lock-rule-qualification`, review the separate lock diff, then rerun `make record-rule-qualification`. The lock records the `meta-index` revision and the revision of each module the selected files came from. This does not refresh the runtime/converter locks.

`qualification/rules/cases.json` is the explicit case inventory. A missing, failed or skipped case prevents a passing summary. `.local/rule-qualification/run.*/` retains staged assets, test logs, XML reports and per-run JSON evidence. `qualification/rules/build/` contains generated Gradle output. These directories are ignored; only public hashes, synthetic checks and the summary are committed-source candidates. Contract verification rejects stale lock/source hashes and missing cases or gates.

## What comes next

This establishes the engine choice and a tested initial subset. It does not complete P03 or M0: exhaustive ArchiMate rule behavior, TIME migration, the public typed RDF 1.2 result envelope and tenant API contracts remain. Hosted integration must resolve authorized input revisions, record rule/engine/policy hashes and run identity, write fresh derived graphs, validate them, and publish through the same durable revision mechanism as imports. Source/rule changes must invalidate previous derived results.

Implement the typed result and tenant contracts next, then PostgreSQL/identity and durable publication. The future validation/derivation editors can use this boundary without executing rule text in the browser.
