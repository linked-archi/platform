# Branch interoperability

The [Editing API](../contracts/openapi-editing.json) lets people and programs work on branches of a model. The
workspace and other editors can submit change sets. la-gram can work on Git branches and submit
commits through the Git bridge. Read-only clients can resolve a branch head and read the authorized
RDF at an immutable version. [PD-20](decisions.md#pd-20) decides branch identity and merge behavior.

| Client action | Contract |
| --- | --- |
| Start work independently | Create a branch from an immutable model version. Keep its branch ID and current head. |
| Load a model | Read the branch head, then get that version's manifest and TriG. The manifest identifies its logical graph IRIs, pinned asset bundle and RDF SHA-256. |
| Submit an edit | Send the base version and separate added and removed TriG parts to the branch's change-set endpoint. Each part keeps the graph IRIs of the quads it changes. |
| Merge independent work | Submit the source branch and exact source version with the expected target head. The server finds the common ancestor and records a review. |
| Publish reviewed RDF | Read the exact candidate TriG from the review, then send its digest and expected target head. Publication advances that head atomically. A merge records the target and source versions as parents. |

Hosted version IDs are opaque and distinct from Git object IDs. Git ingress checks the repository and ref
binding and records the originating Git commit. It submits a review before the hosted head advances.
The loopback service also delivers published versions to protected Git refs using the
[Git publication control](#publish-reviewed-versions-to-git).

The manifest includes the `model`, `semantic`, `views` and `provenance` graph roles. A restricted reader
receives a scoped manifest and digest for its filtered RDF, with `complete: false`. An edit that
touches any forbidden graph fails in full. Model provenance travels in RDF. Review attribution
and publication audit come from authenticated platform activity.

## Select a review

`GET /api/v1/tenants/{tenantId}/models/{modelId}/branches/{branchId}/reviews` returns the branch’s
selectable proposals and history. Each entry gives the proposal ID, origin, author, pinned target version,
and current state. New proposals include their submission time and any message supplied with the change set.
Older reviews remain selectable. A published entry identifies a version recorded in branch history.
An unpublished entry becomes stale when the target head advances.

Use the selected ID with `GET …/reviews/{reviewId}` and `GET …/reviews/{reviewId}/rdf` to inspect its
immutable details and candidate. The collection uses the same visibility rules as inspection. In a hosted
workspace a proposer can see their own submissions, and a curator with full-model read access can inspect
all proposals for the selected branch. The list excludes RDF, findings and conflict details.

## Read what a version changed

`GET /api/v1/tenants/{tenantId}/models/{modelId}/branches/{branchId}/versions` lists the branch's versions
newest first along their first parents, with the concepts each one added, changed and removed
([PD-24](decisions.md#pd-24)). A merge is one entry, with what it brought into the branch. Pass `element` to
list the changes of one element. [Read a branch's History](hosted-foundation.md#read-a-branchs-history)
describes the parameters and what each account sees.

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
Privileges are drawn from `provision`, `edit`, `publish`, `ingest` and `export`. A separate curator publishes
each review. The loopback service uses these principals for qualification. The
[hosted service](hosted-foundation.md) has sign-in, members and roles instead.

Optional Git ingress uses `gitInbox` and a relative `gitModelFile` ending in `.trig`. An operator
places a trusted source checkout under `{gitInbox}/{tenantId}/{modelId}`. Provisioning can tie the
exact `main` seed to a Git commit. Ingress checks the requested commit against the bound ref and
the current version's Git parent before staging the review. The parent can be the incoming commit
recorded on the version or the published Git commit for that same immutable version. The control endpoints under
`/api/v1/tenants/{tenantId}/editing` supply asset pin, model provisioning and Git ingestion for the
test driver. See `scripts/qualify-editing-backends.py` for the HTTP requests.

### Publish reviewed versions to Git

Set `gitOutbox` to an existing operator-managed directory outside the ingress and private Git store
directories. Set `gitModelFile` to the relative `.trig` path to serve, shared with ingress when enabled.
Keep filesystem write access to the outbox with the platform service. Git readers of an outbox repository
must be authorized to read the entire model, including its provenance and version history.

After the curator publishes the review, an `export` principal with all four graph read scopes can deliver
the current branch head using the loopback control endpoint.

```http
POST /api/v1/tenants/{tenantId}/editing/models/{modelId}/branches/{branchId}/git-publication
Content-Type: application/json

{"expectedHeadVersion":"version-…"}
```

The response contains the `versionId`, `gitRepository` (the bare repository name under `gitOutbox`),
`gitRef` and `gitCommit`. The platform derives the repository and ref from the model and branch. The commit
contains the exact UTF-8 bytes served by the full RDF version endpoint and `linked-archi-version.json`,
the corresponding complete version manifest. The manifest includes the RDF checksum, graph IRIs, asset
pin and version parents. The Git commit's ordered parents represent those same versions. Ingress origin
remains the `gitCommit` on the API version manifest. The outbound commit is recorded separately in the outbox.

Publishing the RDF version and delivering it to Git are separate operations. Retry delivery for the same
head after interruption. Delivery reuses the saved commit and advances the ref only by conditional
fast-forward. It backfills the published ancestry when a branch is first delivered. If the expected API head
is stale at the start of the request, the server returns `head_changed`. If the Git ref changes during delivery
or diverges from the published history, it returns `git_reference_changed`.
Git push to the outbox is refused by its receive hook. To send changes back for review, start a work
branch from the export and put its new commit in the operator-managed inbox under the hosted branch name.

The outbox and its receive hook qualify local delivery. Hosted forge credentials, repository access and
provider-specific branch protection are part of the hosted E2/B qualification.

### Run the browser round trip

Build the workspace checkout with its locked dependencies and browser installed. Point the browser
qualification at that checkout, the unpacked la-gram web release and the installed `@linked.archi/la-gram-git`
entry point, on the kernel the workspace takes, as the two-tool gates need ([PD-17](decisions.md#pd-17)).
Until la-gram releases them on kernel `0.1.17`, both are built from la-gram's `main` with that kernel
([PD-22](decisions.md#pd-22)).

```sh
make qualify-git-browser \
  WORKSPACE_CHECKOUT=/path/to/built/linked-archi-workspace \
  LA_GRAM_DIST=/path/to/la-gram-web \
  LA_GRAM_GIT_CLI=/path/to/node_modules/@linked.archi/la-gram-git/dist/la-gram-git.js
```

The runner serves both applications locally. la-gram uses its browser Git workflow through a test
Git provider endpoint backed by real disposable repositories. Both runs use the same editing API
and real stores as the HTTP qualification. The test provider gives the working ref write access
and serves the publication ref read-only.

### Run the hosted browser round trip

Use the exact Workspace npm archive and SHA-256 from the release handoff, the Workspace checkout
with its locked packages installed, the unpacked la-gram web release, and the released la-gram-git
entry point, the two on the workspace's kernel as above. A package candidate can be tested using the same
inputs.

```sh
make qualify-hosted-two-tool \
  WORKSPACE_CHECKOUT=/path/to/linked-archi-workspace \
  WORKSPACE_PACKAGE=/path/to/linked.archi-workspace-<version>.tgz \
  WORKSPACE_SHA256=<workspace-archive-sha256> \
  LA_GRAM_DIST=/path/to/la-gram-web \
  LA_GRAM_GIT_CLI=/path/to/node_modules/@linked.archi/la-gram-git/dist/la-gram-git.js
```

Chromium loads Workspace from the hosted service and signs in through a signed test OIDC issuer.
la-gram uses the Git controls in its released browser build. A test adapter translates its GitHub-format
requests into native SSH Git fetches and pushes against the disposable OpenSSH provider. It uses only
the editor key. Platform's service identity writes the protected publication refs.

The scenario merges a Workspace fact-sheet edit and a diagram created in Workspace with a la-gram
diagram edit from an independent branch, on both backends. The editor saves twice in la-gram, and
submits the two commits as one change. The scenario checks the reviewed TriG against the
Workspace refresh and protected Git blob, and compares the RDF loaded in la-gram after pulling.
la-gram then opens the diagram made in Workspace, and each shape has to be where the Workspace preview
draws it. It also checks the graph and asset pins, ordered parents, and the persisted review and audit
records after restart. Run the live forge qualification
with its configured identities and the published package to establish deployment readiness.

Add `STUDIO_ENGINE=/path/to/node_modules/@linked.archi/metamodel-engine/index.cjs`, the released engine
`0.3.4`, to end the scenario on a
[published metamodel set](hosted-foundation.md#put-a-model-on-a-published-set). An administrator then
publishes a generated set under **Administration → Metamodel sets** and puts the model of each backend
on it. The curator publishes that change and delivers it to Git: the delivered file declares the set's
metamodel, and `linked-archi-version.json` pins the set. la-gram opens the file in a new page and asks
for each document of the set at its address, under the installation's public origin. The run answers
those requests from the service under test, with the status, headers and bytes the platform gives, and
fails a request whose answer does not admit the page, as a browser does. la-gram then has both metamodels
the model declares, names the type the set adds, and writes the model byte for byte as it was delivered.

Both tools then work on a field the set adds. In Workspace, an administrator makes an element of the
set's type and gives it the field the set requires. The curator publishes the review and delivers the
version. la-gram opens the branch's working ref at that commit, reads the set again, and shows the field
in its Properties panel under the set's name, with the value Workspace gave. It changes the value and
saves to Git. Workspace submits that commit, the review names the field as the set does, and the version
published from it is la-gram's file on the same pin. A viewer's Workspace, and la-gram on the
publication, then show la-gram's value. After the restart, the three versions made on the set are over
the merged one, in the platform and in Git, each with the set as its pin.

The run gives `la-gram-git` no metamodels besides its bundled ones. It validates the delivered file
without the set and says so. It writes names in the set's namespaces in full, where a tool that has the
set writes them with the prefixes the set declares, so `la-gram-git check` reports the file as not
written by la-gram, with the set it lacks as the likely reason. The run checks that this is the one
finding, and that the file `la-gram-git fix` writes differs in those prefixes alone.

### Run the two-tool scenario against forge test repositories

Provision separate private test repositories for working and published refs on each backend. Both
SSH identities need to read both repositories. Grant the editor write access to working refs and the
service identity write access to publication refs. Protect `published/*` from deletion and
non-fast-forward updates. Confirm the forge host keys through the operator's trusted source.

The scenario creates and advances the fixture refs. It also attempts ordinary fast-forward writes
with the wrong identities. Use repositories reserved for this run because an incorrectly configured
forge can accept a probe commit. The runner checks that `work/*` and `published/*` are unused first.

Keep the configuration file and key files outside version control. Relative key paths are resolved
from the configuration file's directory.

```json
{
  "knownHosts": "forge-known-hosts",
  "editorKey": "editor-ed25519",
  "publisherKey": "service-ed25519",
  "repositories": {
    "git": {
      "work": "ssh://git@git.example.org/qualification/shop-git-work.git",
      "published": "ssh://git@git.example.org/qualification/shop-git-published.git"
    },
    "rdf4j": {
      "work": "ssh://git@git.example.org/qualification/shop-rdf4j-work.git",
      "published": "ssh://git@git.example.org/qualification/shop-rdf4j-published.git"
    }
  }
}
```

Use the [registry archive verified against the release checksum](npm-releases.md#workspace-first-release)
and the same editor builds as the local run.

```sh
make qualify-forge-two-tool \
  FORGE_CONFIG=/path/to/forge-fixtures.json \
  WORKSPACE_CHECKOUT=/path/to/linked-archi-workspace \
  WORKSPACE_PACKAGE=/path/to/linked.archi-workspace-<version>.tgz \
  WORKSPACE_SHA256=<workspace-archive-sha256> \
  LA_GRAM_DIST=/path/to/la-gram-web \
  LA_GRAM_GIT_CLI=/path/to/node_modules/@linked.archi/la-gram-git/dist/la-gram-git.js
```

This command exercises real SSH transport and the forge's write permissions. Chromium still uses
the signed test issuer and la-gram's GitHub-format browser calls still use the test adapter. For
staging deployment evidence, repeat the scenario with the deployed sign-in and la-gram's native
forge connection, from the tools' own screens. Set `start-working-refs` on the binding, as
[Connect a hosted Git repository](hosted-foundation.md#connect-a-hosted-git-repository) describes.

1. In Workspace, start the branch `diagram-work` with *New branch* and choose *Publish to Git* on the
   Review screen. The panel then names the repository and the working branch `work/diagram-work`.
2. In la-gram, open `model.trig` from `work/diagram-work` with the editor's forge credentials, change
   the diagram and save it to Git.
3. In Workspace, choose *Submit Git changes for review* on `diagram-work`. Publish the review, make
   the fact-sheet change on `main`, merge `diagram-work` into `main` and publish the merge under the
   workspace's review policy. Choose *Publish to Git* on `main`.
4. Pull `published/main` in la-gram and refresh Workspace. Check the same merged diagram and RDF in
   both tools.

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

The loopback HTTP and browser suites pass on Git and RDF4J with la-gram `0.6.0` and la-gram-git `0.1.2`.
The HTTP suite verifies exact reviewed TriG, protected-ref delivery, retry after restart, return edits and
merge conflicts. The browser suite verifies that la-gram pulls the merged RDF and the workspace refreshes to
the same model and diagram. Phase B still needs the two-tool journey on a hosted identity and Git provider
and the remaining E2 exit checks. The hosted scenario can also evaluate
Flexo and other backend candidates against the same contract.
