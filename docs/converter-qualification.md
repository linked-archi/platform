# Structurizr, Backstage and LeanIX qualification

Qualification last recorded on **25 December 2026**, using synthetic platform fixtures and checksum-pinned, prebuilt converter JARs. These three converters now have repeatable fixture-level evidence for integration. They remain `platformStatus: planned`: this work does not add them to the current upload API or UI.

The [machine-readable report](../contracts/qualification/converters.json) records each probe, counts, original graph IRIs, validation coverage, mapping diagnostics and integration gates. The report pins the fixture contents, verifier and dependency lock by SHA-256. `make verify-contracts` rejects stale or incomplete evidence.

Runtime semantic assets [refresh independently from source](local-development.md#refresh-semantic-assets). This qualification retains exact input versions as evidence; it neither blocks runtime refresh nor automatically certifies refreshed content.

## Qualified subsets

| Converter | Positive fixtures | Assertions | Boundary |
| --- | --- | --- | --- |
| Structurizr | Workspace JSON; explicit custom-type mapping | Four C4 element levels, four elements/two relationships/one view, containment, source-view membership and links, semantic identity after filename changes, two relationship triple-term bridges | Native DSL is not input. The pinned build does not emit the fixture's x/y coordinates. Software-system instances are omitted; custom types need explicit mapping |
| Backstage | Seven-kind multi-document catalog; two-file directory; annotation namespace mapping | Seven elements/six deduplicated relationships; kind-aware identity for same-name Component and Group; cross-file ownership; inverse membership deduplication; original per-file semantic contexts | No original diagrams. Index/source-map bundles, remote acquisition and platform bundle handling remain separate work |
| LeanIX v4 | Canonical fact-sheet export; explicit custom type/subtype mapping; separate diagram export | Three elements/two relationships from four inverse declarations; published type mappings; mapping-report gate; two triple-term bridges; one diagram's membership | Arbitrary GraphQL JSON is not canonical input. Diagram state/layout blobs and broader tenant schemas are not qualified |
| LeanIX v3 | v3 types and a relationship-bearing export | v3 classes for Application/BusinessCapability/ITComponent and UserGroup/Project fixtures; generic qualified relationships without borrowing v4 relationship types | `mapping-report --fail-on-unmapped` returns zero for relationships marked **n/a**. Exit zero does not prove relationship-class coverage |

The nominal outputs pass offline SHACL validation against the pinned core and relevant C4/Structurizr, Backstage or LeanIX assets. Matched target classes are recorded separately from declared target classes. This is evidence for the selected fixtures, not a claim that every constraint, source feature or rule pack is covered. The unresolved Backstage-reference fixture produces a nonconforming report, demonstrating that the negative validation path is exercised too.

## Findings the platform integration must handle

1. **All three converters accept unrelated, syntactically valid documents as empty models.** The suite deliberately records that behavior. Platform preflight must validate the source envelope and each record before conversion; neither exit zero nor an empty semantic graph is sufficient input validation. Intentional empty sources need an explicit policy.
2. **Some losses are informational diagnostics.** Structurizr reports omitted software-system instances and unmapped custom elements at `[INFO]` level. Capture those messages as mapping findings; a warning counter alone will miss them.
3. **Backstage unresolved references retain a relationship with an absent endpoint.** Preserve the finding and apply the workspace's validation/publication policy. Unknown annotation prefixes are omitted until a namespace mapping is supplied; the mapped fixture proves that configuration restores the predicate.
4. **LeanIX may skip duplicate or missing identities.** Preflight must reject ambiguous fact-sheet IDs before publishing a partial result. Custom types/subtypes and workspace-defined fields need explicit mapping/namespace choices, and the selected metamodel must accompany every run.
5. **View membership is not layout fidelity.** Structurizr's fixture coordinates do not reach RDF in the pinned build; LeanIX's opaque layout state is not interpreted. A generated layout must be labeled as such.
6. **Keep graph manifests explicit.** The Backstage directory case emits two semantic contexts, one per source file, alongside model/provenance graphs. Do not assume that every converter emits exactly one semantic graph or that every input has a views graph.

```mermaid
flowchart LR
    Fixtures[Synthetic source and mapping fixtures] --> Convert[Pinned converter JAR]
    Convert --> RDF[Counts, identities, contexts and triple terms]
    RDF --> Shapes[Offline SHACL and target coverage]
    Convert --> Findings[Mapping diagnostics and malformed-input behavior]
    Shapes --> Report[Versioned qualification evidence]
    Findings --> Report
    Report --> Gate[Required preflight, mappings and bundle policy]
    Gate --> Future[Future platform upload integration]
```

## Run the checks

From `tools/platform/linked-archi-platform`:

```sh
make qualify-converters
make verify-contracts
```

The runner creates `.local/qualification-venv` and installs `requirements-qualification.txt` on first use. Java 25 or newer is required. It uses the Homebrew Java 25 executable when available, otherwise `java` on PATH. Set `JAVA_BIN` to use another installation.

The default inputs are the JARs of the converters' release the platform pins, which `make converters` fetches into `.local/converters/<version>/` and checks against the release's `SHA256SUMS`, and Meta as `make meta-assets` assembles it in `.local/meta-assets`. Overrides are `STRUCTURIZR_CONVERTER_JAR`, `BACKSTAGE_CONVERTER_JAR`, `LEANIX_CONVERTER_JAR` and `SEMANTIC_ASSETS`. Overrides must still match the lock.

Each run writes logs, converted RDF, available SHACL reports, renamed-input results and `report.json` to a new `.local/converter-qualification/run-*` directory. It does not call the platform API, load RDF4J, alter development imports or rebuild sibling repositories. Inputs are hand-authored synthetic examples in `fixtures/converter-qualification/`.

To intentionally accept a different converter build or semantic asset set (for another release, change `RELEASE` in `scripts/converter_release.py` and run `make converters` first):

```sh
make lock-converter-qualification
git diff -- config/converter-qualification.lock.json
make record-converter-qualification
make verify-contracts
```

`record-converter-qualification` reruns every probe and updates `contracts/qualification/converters.json` only after all probes pass. A dependency change during a run fails the run. The qualification lock is separate from `config/adapters.lock.json`, so these new JARs are not silently added to the existing application's runtime dependencies.

## What a pass means

A pass means the pinned converters exhibit the documented fixture behavior. Known empty-input acceptance and mapping limitations are passing **regression probes**, not approved production behavior. Promotion to the upload API requires the integration gates above, retained source/quality evidence and end-to-end platform tests.

This qualification tests released JARs and records the release and its source revision separately. It does not attest that the JARs were reproducibly built from that revision. Full RDF 1.2 query/MCP fidelity, broad SHACL/derivation qualification, live connectors, tenant authorization and production capacity remain outside this report.
