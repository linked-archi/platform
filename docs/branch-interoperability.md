# Branch interoperability for Phase B

The [hosted editing contract](../contracts/openapi-editing.json) is a draft for F02–F04 and W05. The
workspace and other editors can submit change sets. la-gram can work on Git branches and submit
commits through the Git bridge. Read-only clients can resolve a branch head and read the authorized
RDF at an immutable version. [PD-20](decisions.md#pd-20) proposes branch identity and merge behavior.

| Client action | Contract |
| --- | --- |
| Start work independently | Create a branch from an immutable model version. Keep its branch ID and current head. |
| Load a model | Read the branch head, then get that version's manifest and TriG. The manifest identifies its logical graph IRIs, pinned asset bundle and RDF SHA-256. |
| Submit an edit | Send the base version and separate added and removed TriG parts to the branch's change-set endpoint. Each part keeps the graph IRIs of the quads it changes. |
| Merge independent work | Submit the source branch and exact source version with the expected target head. The server finds the common ancestor and records a review. |
| Publish reviewed RDF | Read the exact candidate TriG from the review, then send its digest and expected target head. Publication advances that head atomically. A merge records the target and source versions as parents. |

Hosted version IDs are opaque and distinct from Git object IDs. Git ingress checks the repository and ref
binding and records the originating Git commit. It submits a review before the hosted head advances.
F04 must also qualify the published export back to Git and define how protected refs are managed.

The manifest includes the `model`, `semantic`, `views` and `provenance` graph roles. A restricted reader
receives a scoped manifest and digest for its filtered RDF, with `complete: false`. An edit that
touches any forbidden graph fails in full. Model provenance travels in RDF. Review attribution
and publication audit come from authenticated platform activity.

## Run the two editing backends

The platform's loopback editing service runs the editing API against a Git or RDF4J store. For Git,
each model has a private bare repository. An immutable commit retains the version TriG and version
record, with real Git parent commits. The branch ref determines which versions are published. RDF4J
retains the exact TriG and materializes its RDF into per-version named contexts. The transaction
compares the expected branch head and verifies the stored quads before publishing.

With Java 25, Node.js, Git, and Docker available, run the fixture against both HTTP backends from
the platform repository.

```sh
make qualify-editing-backends \
  LA_GRAM_GIT_CLI=../../modellers/la-gram/packages/la-gram-git/dist/la-gram-git.js
```

The command builds the platform JAR, starts a loopback editing service with disposable Git storage,
then uses the same scenario on RDF4J NativeStore with a Git-backed model on the same listener. It
restarts the editing service after each test and checks branch heads and the published RDF digest.
All fixture repositories, server credentials, and test models are disposable. The RDF4J run uses
the image pin in `config/runtime.env`. For a Git-only run, build `:app:shadowJar` and invoke
`scripts/qualify-editing-backends.py --backend git --la-gram-cli /absolute/path/to/la-gram-git.js`
with the qualification Python environment.

### Start a local editing instance

Build the JAR with `./gradlew :app:shadowJar`. Run the same service with a local configuration file,
or pass its path to `./gradlew :app:runEditing --args`.

```sh
java -cp app/build/libs/linked-archi-app.jar \
  org.linkedarchi.platform.editing.EditingPlatformApp /absolute/path/editing-config.json
```

Set `backend` to `git` or `rdf4j`. Set `gitRoot` to the private Git storage directory when using Git.
For RDF4J supply `rdf4jServer` (the `/rdf4j-server` URL) and `rdf4jRepository`. With both configured,
an optional `modelRoutes` object maps `tenantId/modelId` to its authoritative backend. Keep the
assignment stable for a populated model. Use `port: 0` for a free loopback port or supply a specific
port. `laGramGitCli` is the absolute entry point of the unchanged la-gram-git package with its
bundled assets. The asset pin hashes the sorted relative asset paths and file digests.

Each entry in `principals` supplies `id`, `tenantId`, `tokenSha256`, `privileges`, `read` and `write`.
The token hash is the SHA-256 of a generated bearer secret. `read` and `write` list graph roles.
Privileges are drawn from `provision`, `edit`, `publish`, and `ingest`. A separate curator publishes
each review. The loopback service uses these principals for qualification. The F01 hosted
identity provider and tenant administration are future work.

Optional Git ingress uses `gitInbox` and a relative `gitModelFile` ending in `.trig`. An operator
places a trusted source checkout under `{gitInbox}/{tenantId}/{modelId}`. Provisioning can tie the
exact `main` seed to a Git commit. Ingress checks the requested commit against the bound ref and
the current version's Git parent before staging the review. The control endpoints under
`/api/v1/tenants/{tenantId}/editing` supply asset pin, model provisioning and Git ingestion for the
test driver. See `scripts/qualify-editing-backends.py` for the HTTP requests.

## Run the Shop scenario

From the platform repository, point the target at a built la-gram-git CLI with its assets available.

```sh
make verify-branch-interop \
  LA_GRAM_GIT_CLI=../../modellers/la-gram/packages/la-gram-git/dist/la-gram-git.js
```

The scenario starts with the [Shop TriG fixture](../contracts/qualification/branch-interop/shop.trig).
It renames Payments on one branch and moves the Payments node on a Git branch. Both changes must
survive the merge. After each branch advances independently, the next merge must use the previous
source version as its common ancestor. The check compares exact RDF quads, including the graph
names, geometry, triple terms and provenance. Repeating an integrated Git merge leaves the target
head in place. A later same-label conflict must leave both heads unchanged. Git history and source
files created by this command live in a temporary directory.

## Qualify a hosted candidate

Run the same scenario with a driver for an isolated backend deployment and the tested asset bundle's
`{"id":"…","sha256":"…"}` pin. The candidate run also checks stale publication, graph-scoped reads,
atomic refusal of a mixed-scope edit, and exact historical exports. The driver needs credentials for
distinct principals and the ability to configure disposable model and Git fixtures.

```sh
make qualification-setup
.local/qualification-venv/bin/python scripts/verify-branch-interop.py \
  --la-gram-cli /path/to/built/la-gram-git.js \
  --driver /path/to/candidate-driver --asset-bundle /path/to/asset-bundle.json
```

Each invocation of the driver receives one JSON request on stdin with `operationId`, `principal`,
`pathParameters` and, when needed, `body`. Its stdout contains `{"status": …, "body": …}` with the
observed HTTP status and parsed JSON body, or raw TriG text for `getVersionRdf`. Configure the tenant,
endpoint and credential mapping in the driver. Use the named OpenAPI operations for the HTTP calls.
The driver also supplies two test setup and integration operations.

| Driver operation | Input and expected result |
| --- | --- |
| `provision` as `fixture` | `{modelIri,trig,sha256,assetBundle,gitRepository,gitSeedCommit}`. Create an isolated model and Git binding fixture, with the seed on `main`. Return 201 and `{modelId,main}`, with `main` shaped as the contract's `Branch`. The source repository path remains available until the scenario finishes. |
| `ingestGit` as `git-ingress` | On the addressed branch, import the exact commit given by `{gitRef,gitCommit,expectedHeadVersion}` through the candidate's real Git ingress. The commit is reachable from the ref, whose tip may be newer. Return 201 and its saved `Review`. The scenario publishes that review through the API. |

Map `workspace-editor` to an editor with access to all four graphs, `reviewer` to a separate curator,
`reader` to an unrestricted reader, and `scoped-reader` and `scoped-editor` to principals without
access to the provenance graph. The driver should perform the operations and report the candidate's
responses. The script owns the reference datasets and the assertions.

The local Git check verifies merge and RDF behavior. The loopback HTTP qualification adds
readable review candidates, SHACL blocking, scoped delta handling, and concurrent publication
with recovery by retry. Phase B still requires hosted identity and workspace and la-gram editing
and reload checks, Git publication, and the remaining [E2 exit checks](plan.md#e2-server-editing-contract).
Use the hosted scenario to evaluate Flexo and other backend candidates against the same contract.
