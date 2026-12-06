# Validation and derivation qualification

This independent Kotlin/JVM / Java 25 / RDF4J 6.1.0 module tests a prospective platform rule adapter. It is **not loaded by the current application** and exposes no HTTP or MCP endpoint.

Run from the platform root:

```sh
make qualify-rules
```

The runner checks `config/rule-qualification.lock.json`, stages only the selected public semantic assets into an ignored temporary directory and mounts those assets read-only in the pinned JDK container using the Gradle wrapper. Test models are hand-authored synthetic RDF in `RuleQualificationTest`. No private architecture repository or development RDF4J instance is used.

- `QualifiedValidation`: SHACL predicate preflight, explicit target coverage, a ShaclSail run and distinct `conforms`, `nonconforms`, `no-targets` outcomes. Unsupported features and execution failures throw errors.
- `BoundedRules`: explicit targets, `$this` binding, declared order, one-pass/bounded fixpoint, deduplicated outputs, term and scope checks. All rules preflight before execution. Only the separately returned derived model can be considered for later publication; the input is not mutated.
- `RuleSupport`: pinned parser policy, local prefix declarations, target selection and capability error codes.

The module uses an isolated MemoryStore containing a caller-prepared default graph. It does not implement graph authorization, general SHACL-AF, ontology downloads, rule conditions, custom functions, scripts, durable run lineage, or publication. JVM memory and process limits bound the qualification run; production worker isolation and cancellation still need implementation.

See [the qualification report](../../docs/rule-qualification.md) for observed coverage, TIME gates and the next integration steps. The existing converter validation remains unchanged.
