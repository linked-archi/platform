# RDF4J HTTP fixture verifier

From the platform root, use Java 25 and `./gradlew :integration:shadowJar`. This Kotlin module depends on `:app` for the actual mapping/comparison implementation and includes its synthetic fixtures; it does not compile duplicate copies of application sources. The standalone artifact is
`integration/build/libs/rdf4j-http-proof.jar`; client dependencies are pinned to RDF4J 6.1.0,
independently of the converter's RDF4J 6.0.0 dependency.

```sh
java -jar integration/build/libs/rdf4j-http-proof.jar \
  http://rdf4j:8080/rdf4j-server platform-proof /proof/model.trig seed
```

The four positional arguments are the RDF4J Server base URL, an existing repository
ID, the converter-generated capability fixture TriG path, and `seed`, `check`,
`commit-before-kill`, `after-kill` or `recovered`. Keep the same TriG file for every stage: its provenance timestamp is
part of the expected dataset. Run this only against an isolated proof repository.

`seed` refuses a nonempty repository. It uploads the canonical fixture, a shared
blank node spanning two additional graphs, exact decimal/integer lexical forms,
an Arabic directional literal and an initial transaction marker in one TriG payload.
It uses `SNAPSHOT_READ` transactions, verifies SPARQL queries and insert/delete
rollback, then commits a retained marker and deletion of the initial marker. Probe
updates use a separate graph and do not alter the canonical fixture.

`check` performs read-only assertions against that committed state after a clean
restart. Then `commit-before-kill` verifies that state, commits a new marker and
deletes the previous retained marker, and checks both changes through a fresh
connection. Run it after the clean restart and immediately before killing the
server, so the recovery test exercises writes committed in the current process.

`after-kill` verifies the new state after the server restarts. `recovered` expects
the same new state after a cold backup is restored. Both are read-only. The caller
is responsible for stopping, killing, restarting and restoring the server between
stages. Each verification checks the complete dataset,
capabilities, RDF 1.2 triple terms, graph scoping, cross-graph blank-node identity,
literal fidelity and both committed marker changes. Any failure exits nonzero.

Uploads explicitly use TriG with number abbreviation disabled. Statement responses
prefer N-Quads to retain directional literals and numeric lexical forms; RDF4J
6.1.0's BinaryRDF statement writer loses literal direction. Tuple responses prefer
RDF4J binary results. This proof does not establish JSON/XML result-format fidelity. It also
does not establish authentication, authorization, concurrent access or crash safety.
Server configuration, storage choice and restart/restore orchestration belong to
the enclosing integration runner.


## Extended RDF dataset proof

The [RDF compatibility increment](../docs/rdf-compatibility.md) adds native default and blank-node graph contexts, a Unicode graph IRI, nested triple terms and a graph-name blank node used as a resource. It loads both the logical fixture and its explicitly mapped physical representation. Each stage restores logical contexts from the mapping and checks TriG/N-Quads exports, an explicitly selected default graph and a blank-node graph query. The complete proof now contains 151 converter plus 37 synthetic/state statements across 13 contexts.

Run `make verify-rdf-compatibility` from the platform root for parser/mapping/API tests followed by this HTTP proof. `make verify` runs the HTTP proof alone. No test uses the development repository.
