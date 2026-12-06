# RDF4J backend

## Decision and versions

The user selected **Eclipse RDF4J** on 2026-09-27, replacing QLever as the platform's RDF backend. Use a private **RDF4J Server with a persistent NativeStore repository**, accessed by the API and worker through `HTTPRepository`. PostgreSQL continues to hold identity, membership, jobs and publication manifests. Canonical TriG and source artifacts remain independently retained.

The local server and HTTP-client baseline is **RDF4J 6.1.0 / Java 25**. The existing converter and its MemoryStore proof pin **6.0.0**. These are separate processes: do not combine mismatched RDF4J library versions on one classpath. The local runtime pins its WAR checksum, base-image digests and client BOM; the future application build must retain matching pins. This change does not upgrade the sibling converter repository.

Official evidence checked on 2026-09-27:

- [RDF4J 6.0.0 release](https://rdf4j.org/news/2026/07/02/rdf4j-6.0.0-released/): RDF 1.2 triple terms, directional literals, and SPARQL 1.2 grammar/evaluation, with a Java 25 baseline.
- [RDF4J 6.1.0 release notes](https://rdf4j.org/release-notes/6.1.0/): maintenance fixes, including a concurrent class-initialization deadlock fix with an API migration. This is the local server and HTTP-harness version; the converter remains on 6.0.0.
- [Repository API](https://rdf4j.org/documentation/programming/repository/): local and HTTP repositories, named contexts, transaction boundaries and isolation.
- [Repository configuration](https://rdf4j.org/documentation/reference/configuration/): NativeStore disk persistence, indexes and force-sync configuration.
- [Server and Workbench](https://rdf4j.org/documentation/tools/server-workbench/): data-directory configuration and servlet-container authentication/roles. Server security must be configured; the default deployment descriptor has no roles.

These sources support the engine selection. They do not establish this platform's throughput, crash recovery, HTTP interoperability or tenant isolation. The [local runtime and verification commands](local-development.md) now implement the storage experiment; completed execution evidence belongs in [discovery](discovery.md).

## Repository and process boundary

The local prototype uses one repository, `linked-archi`. The expanded [shared-platform architecture](architecture.md#storage-model-and-graph-identity) proposes one repository per tenant, each containing immutable workspace/model-version/attempt graphs and pinned ontology copies. Provisioning and repository-scoped service access still need implementation; named graphs alone do not enforce authorization.

The [repository configuration](../config/rdf4j-repository.ttl) selects NativeStore with `spoc,posc` indexes, force sync enabled and `config:native.walSyncPolicy "COMMIT"`. The [tagged 6.1.0 configuration implementation](https://github.com/eclipse-rdf4j/rdf4j/blob/6.1.0/core/sail/nativerdf/src/main/java/org/eclipse/rdf4j/sail/nativerdf/config/NativeStoreConfig.java) supports these settings; the [tagged WAL configuration](https://github.com/eclipse-rdf4j/rdf4j/blob/6.1.0/core/sail/nativerdf/src/main/java/org/eclipse/rdf4j/sail/nativerdf/wal/ValueStoreWalConfig.java) defaults to interval syncing, so commit syncing is explicit. The value-store WAL covers the value dictionary, not a complete statement-change replay log. Verify actual committed-state recovery as well as configuration. Benchmark context-leading indexes against the scoped queries before adding their storage and write costs. Keep the chosen configuration with each release and backup.

Only RDF4J Server owns and mounts its data directory. API and worker use the HTTP client; they must never open the same NativeStore directory independently. Workbench is an optional private administrative tool, not the model portal. Keep repository creation/deletion privileges separate from worker data writes.

Do not wrap the serving repository in an automatically rejecting SHACL layer for V1. Workers validate against pinned offline assets; workspace/source policy controls advisory publication versus quarantine, with execution errors distinct from findings. The platform also needs separately qualified derivation execution. Subclass queries use explicit ontology graphs/property paths; choosing RDF4J does not implicitly enable an inferencer.

## Loading and publication

1. Parse the canonical dataset once and map only its graph contexts to fresh attempt graph IRIs. Preserve element identities, RDF 1.2 terms, literals and cross-graph blank-node identity. Retain the unchanged canonical artifact and the canonical-to-stored graph bindings.
2. Use one `HTTPRepository` connection and an explicit transaction for the complete attempt graph set. Select a supported isolation level at least as strong as `SNAPSHOT_READ`; do not use `NONE` for application imports. Prefer a single remapped TriG dataset payload so separate parser requests cannot split shared blank nodes.
3. Commit the RDF transaction, then read back and verify graph roles, counts, terms and scoped queries. On an ambiguous HTTP commit result, reconcile the attempt's contents before retrying. Give each new job attempt fresh graph IRIs.
4. Publish the verified manifest and version through one PostgreSQL transaction guarded by the current job lease. An RDF4J transaction does not include PostgreSQL or artifact storage. A committed but unpublished graph set remains inaccessible through application read APIs and is reconciled or removed later.

Use repository operations or scoped SPARQL Update for deletion. Clear only graphs resolved from the authorized manifest, retaining referenced ontology bundles. Model tombstones and lease checks prevent late workers from publishing deleted versions. No index-generation cutover is part of a normal upload.

## Queries and service access

The API resolves the tenant repository and exact stored graphs from an authorized manifest. Use reviewed catalog templates and bound RDF values for element detail, relationship expansion and capability hierarchy. The V1 workbench also permits parsed, policy-checked read-only SPARQL through the shared gateway. Scope every model and ontology pattern explicitly. Preserve relationship IRIs so direct triples do not produce duplicate display edges. Responses identify the selected dataset/model revision.

Named graphs and repository names are not workspace permissions. Enforce membership in the API before each query, download or cache lookup. Do not expose the repository endpoint or arbitrary query forwarding to browsers. Restrict query duration and result size, close query results/connections, and apply service memory limits.

Use N-Quads for statement responses and RDF4J binary tuple results with the pinned 6.1.0 client. The local format experiment found that BinaryRDF statement serialization loses directional-literal metadata, while the default TriG writer abbreviates numeric spellings. The harness therefore uploads TriG with number abbreviation disabled and checks both response paths explicitly; see [discovery evidence](discovery.md). JSON/XML result fidelity requires separate verification.

Package servlet-container authentication constraints with the server deployment: the API service identity may query, the worker may transact on model graphs, and maintenance owns repository administration. Query POST requests and transaction/write endpoints need distinct policies; HTTP method alone is insufficient. Test all allowed/denied operations and reject anonymous access. These service roles do not replace application user/workspace checks. Credentials stay in protected deployment configuration and use a protected transport. Exact realm and container configuration remain implementation work.

The [extended RDF dataset proof](rdf-compatibility.md) also verifies default and blank-node graph contexts, reversible physical graph bindings, nested triple terms and logical exports. Query default graphs must be selected explicitly; an unscoped RDF4J query can read a union of contexts.

## Verification gates

The local converter proof uses RDF4J 6.0.0. It passes conversion/SHACL, TriG round-trip checks, full-dataset load into MemoryStore, graph-scoped capability and triple-term queries (`isTRIPLE`, `SUBJECT`, `PREDICATE`, `OBJECT`), and SPARQL insert/delete rollback.

The separate RDF4J 6.1.0 Server/NativeStore HTTP proof also passes: exact dataset/term fidelity, scoped capability and triple-term queries, transaction rollback, committed insert/delete, clean restart, recovery after a process kill following an acknowledged commit, and cold restore into a separate volume. See [recorded evidence and limits](discovery.md). The gates below include broader pilot requirements that this single synthetic fixture does not complete:

| Gate | Required evidence |
| --- | --- |
| NativeStore fidelity | Actual converter output retains all graph contexts, `rdf:reifies` triple terms, language/datatype/lexical values and cross-graph blank nodes through load/export and clean reopen |
| Query behavior | Scoped catalogue, neighbours and capability hierarchy match fixture expectations; exercise SPARQL 1.2 triple-term patterns/functions and multiple versions with overlapping identities |
| Transactions | Multi-graph commit and rollback work; committed insertions and deletions survive reopen; interrupted/ambiguous HTTP transactions are reconciled |
| HTTP protocol | `HTTPRepository` loads, queries and exports the required RDF 1.2 terms without fallback loss; validate result formats using the pinned client and server |
| Service access | Anonymous access and API writes/admin calls fail; worker data writes succeed without repository-administration access |
| Recovery | Process interruption and host restart retain the expected committed state; restore a coordinated repository/PostgreSQL/artifact backup into an isolated target |
| Capacity | Measure conversion, SHACL, transactional load, query latency, memory/disk, backup and restore using representative models with co-located services |

Application-level publication races and cross-workspace API checks belong to the first implemented upload-to-query journey. Run storage/protocol experiments independently first; they do not require an already complete application.

The [deployment plan](deployment.md) defines the proposed backup and upgrade procedure. Engine selection is complete; implementation, measured sizing and operational verification remain open. The [QLever evaluation](qlever.md) is retained only as historical context.
