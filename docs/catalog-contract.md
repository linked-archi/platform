# Catalog and package contract

Proposed V1 contract, **14 October 2026**. Queries, visualizations, validations and derivations share revision, dependency, permission and portability behavior. Each retains its native definition format and a type-specific editor/executor. A [draft machine-readable manifest and synthetic examples](contracts.md) were added on 18 October 2026. Package handlers and the complete lifecycle below remain to be built.

## Artifact model

An artifact has a stable logical ID, kind, title, description, owner scope, tags, license, origin and revisions. A revision contains a manifest and immutable payload files. The platform allocates its own internal ID; a package's logical ID is an import identity, never an authorization token or database key.

| Common revision field | Meaning |
| --- | --- |
| `schemaVersion`, `kind`, `logicalId`, `version` | Contract version, one of four kinds, portable identity and author-visible version |
| `title`, `description`, `tags`, `license`, `origin` | Discovery and upstream attribution |
| `entrypoint`, `files` | Relative payload paths, media types, sizes and SHA-256 checksums |
| `parameters` | Typed inputs, required/default status and safe display metadata |
| `requires` | Exact dependency revisions/hashes, profile roles, backend/engine/renderer capabilities and semantic bundle requirements |
| `outputs` | Result schema/media types and binding names used by downstream artifacts |
| `tests` | Included fixture references and expected outputs/assertions |
| `execution` | Approved engine/renderer ID and bounded execution policy; never a shell command |

Tenant/workspace ownership, grants, credential references, schedule and MCP exposure belong to deployment state. They are not imported as effective permissions. Dataset bindings are selected at execution or explicitly rebound during import.

### Query

Payload: `.rq` plus metadata. Support SELECT, ASK, CONSTRUCT and scoped DESCRIBE. Parameters are RDF terms, enums or bounded scalars; graph scope is supplied by the platform. Bind parameters through a parsed/template contract and RDF term serialization, never arbitrary textual substitution.

Adapt APM's existing catalog metadata, templates and profiles. Preserve role/capability requirements, output columns, provenance and refusal semantics. Keep upstream APM revisions identifiable; tenant customization is a fork or a separately versioned local definition. A query may be runnable by an analyst but not approved for MCP exposure.

### Visualization

Payload: JSON/YAML renderer configuration with exact query revision dependencies, bindings, filters, layout, styles and export options. Deliverable artifacts may additionally include RDF `arch:DeliverableTemplate` sections and Handlebars templates. Register renderer IDs such as `relationship-graph`, `capability-map`, `table`, `matrix`, `imported-view` and `deliverable`; each declares supported schemas and export formats.

Layout changes save to this artifact. RDF source/view graphs remain immutable. Treat imported original diagrams and generated semantic layouts as distinct presentations; a layout fallback must not claim pixel-faithful reproduction. Retain source IRI attribution for nodes/cells.

Existing capability-map YAML/SPARQL and la-generate RDF/Handlebars can be imported by explicit adapters. Templates execute only in the registered bounded renderer. No package may register arbitrary template helpers, command lines, JavaScript or remote script dependencies. HTML export is rendered content, separate from the editable definition bundle.

### Validation

Payload: SHACL Turtle/TriG, explicit ontology imports/bundles, coverage expectations and test fixtures. A validation revision declares its supported constraint dialect, engine capability requirements, data graph roles and inference policy. Publication blocking/advisory policy is configured by the workspace/source and pins a rule revision.

Reports retain verdict, focus/path/value/shape/severity, target coverage, unsupported features and execution status. A standard RDF report and a platform execution envelope are distinct: an imported RDF report alone cannot prove target coverage or that the platform executed it.

### Derivation

Payload: ordered `.rq` CONSTRUCT rules or a qualified SHACL SPARQL-rule file, with dependencies and execution policy. Declare one-pass or bounded fixpoint behavior, rule order, supported target/condition features, blank-node policy, maximum iterations and generated statements. Rule output is new derived data, never a caller-selected writable source graph.

Capture input revision, rule revision, engine revision, inference policy and run identity. Preserve graph-level lineage even if a rule also emits statement-level PROV. Distinguish valid/potential results where the rule pack does. Authoring fixtures must check expected derived facts, forbidden source changes, duplicates and nontermination behavior.

## Revision lifecycle

```text
create or import -> draft -> lint and test -> published revision -> deprecated
                       ^                         |
                       +------ fork/new draft ---+
```

Published payloads never change. Draft writes require the current ETag/revision token; a conflicting save returns a conflict with recoverable content. Tests run against an explicitly selected fixture or dataset revision and store evidence. Publishing does not automatically schedule a job or expose it to MCP. Deprecation hides a revision from new default selections but preserves reproducibility of prior runs.

All dependency resolutions are pinned when a run begins. Updating a query does not silently change an existing visualization revision. Dependency cycles are rejected except an executor's explicitly declared internal rule iteration. Deleting a referenced revision is prevented until retention permits removal of its dependent run/artifact records.

## Portable package

Use a ZIP containing a versioned `manifest.yaml`, definitions and optional fixtures. Native single-file import is also supported: the importer creates a draft and asks for missing metadata through the UI. A native single-file export need not contain dependencies; the UI explains when the complete package is needed.

```text
package.zip
  manifest.yaml
  queries/capabilities.rq
  visualizations/capability-map.yaml
  validations/capabilities.shacl.ttl
  derivations/capability-rollup.rq
  fixtures/example.trig
  tests/expected-results.json
  LICENSE
```

Illustrative manifest fragment; placeholders are not a valid release package:

```yaml
schemaVersion: linked-archi.platform.package/v1
packageId: org.example.capability-analysis
version: 1.0.0
artifacts:
  - logicalId: org.example.queries.capabilities
    kind: query
    version: 1.0.0
    title: Capabilities
    entrypoint: queries/capabilities.rq
    requires:
      profileRoles: [element, label]
      capabilities: [select, namedGraphs]
    parameters:
      language:
        type: string
        default: en
    outputs:
      kind: bindings
      columns:
        - { name: iri, termType: iri, required: true }
        - { name: label, termType: literal, required: false }
files:
  - path: queries/capabilities.rq
    mediaType: application/sparql-query
    sha256: "<64 hexadecimal characters>"
bindingsRequired:
  - dataset
```

The illustrative fragment above is not a complete validator input. The [draft package schema](../contracts/schemas/package.schema.json) and [four-kind synthetic manifest](../contracts/examples/package/manifest.json) define the currently executable structural baseline. Native parameter/output contracts, dependency resolution and server handlers still need qualification before this becomes a stable public package format.

### Import transaction

1. Inspect without execution: enforce compressed/uncompressed byte counts, file count, allowed paths/types, checksums, schema version and safe parsing. Reject symlinks and path traversal.
2. Resolve dependencies locally or from an explicitly approved package source. Never follow arbitrary remote imports while parsing. Show missing versions/capabilities and licenses.
3. Produce a preview listing created/forked/conflicting definitions, requested bindings and tests. Packages with identical logical ID/version but different hashes conflict.
4. Apply a user-selected conflict policy: keep existing, fork with a new logical ID, or create an allowed new revision. Never overwrite an immutable published revision.
5. Commit all accepted metadata and retained payload references atomically. If any required artifact fails, expose none of the package as published. Clean up unreferenced uploaded objects separately.
6. Leave imported content in draft; test and publish through ordinary permissions. Scheduling and MCP exposure require separate configuration by an authorized curator.

Export pins dependency versions and includes their payloads where license/permission permits. Otherwise, declare unresolved dependencies explicitly. Exclude secrets, user memberships, provider identifiers and active schedules. Optional fixture/data inclusion is off by default and permission-checked. Content hashes verify integrity; they do not establish trust in executable semantics.

## Dataset package

A dataset export uses a separate package kind, not a query artifact. It contains source files if requested, canonical RDF, original graph manifest, model/source identifiers, pinned semantic/profile references, validation/derivation lineage and hashes. External endpoint credentials are never included.

On import, allocate new tenant storage graph bindings while retaining semantic IRIs and original-context metadata. Keep derived graphs identifiable. Imported reports/results are evidence from the exporting system; they do not count as fresh local verification. Live datasets export a connection description requiring rebinding, or an explicitly acquired snapshot. The export UI must distinguish these.

## Execution envelope

Every query, visualization, validation and derivation run records:

- Authorized tenant/workspace, requesting principal and immutable run ID.
- Dataset revision/manifest hash or live endpoint observation scope; exact constituent and semantic bundle revisions.
- Artifact/dependency/profile hashes, typed parameters subject to retention policy, and engine/renderer version.
- Start/end time, stage/status, timeout and row/triple/byte/iteration limits, truncation/completeness and capability warnings.
- Output artifact IDs/hashes/media types and lineage; separate publication state and validation verdict where relevant.

Results expose only what the reader is authorized to see. Operational logs keep IDs/hashes and outcomes; retained parameter/query/result content is protected application data. A definition export and a run export are separate actions so importing a definition does not accidentally transfer model content.

## Required contract tests

| Case | Required behavior |
| --- | --- |
| Four artifact kinds | Export/import/edit/test/publish/rerun preserves definitions and pinned dependencies |
| Source formats | APM catalog, SHACL, capability-map YAML and RDF/Handlebars adapters retain meaningful metadata |
| Revision conflict | Concurrent draft saves and same-version/different-hash imports cannot overwrite silently |
| Scope | Cross-tenant package dependencies, runs, result downloads and dataset bindings are denied |
| Malicious package | Unsafe paths, decompression expansion, secret fields, remote contexts and active scripts fail safely |
| Missing capability | Unsupported SHACL/rule/renderer/term feature is explicit; no false success |
| Data migration | Dataset round trip preserves logical contexts and terms with new physical graph bindings |
| No implicit execution | Import alone does not run queries/rules, schedule a connector or expose an MCP tool |
