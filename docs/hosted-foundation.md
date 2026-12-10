# Hosted foundation

The `hosted/` Spring Boot service provides the F01 workspace registry. PostgreSQL stores tenants, workspace
roles and server-owned audit events. The existing `app/` still starts the upload prototype and the Editing
API qualification service.

## Run the qualification

With Java 25 and Docker running, execute `make qualify-hosted-foundation`. It builds
`hosted/build/libs/linked-archi-hosted.jar` and runs sign-in and authorization against disposable PostgreSQL
and a signed, loopback-only OIDC test issuer. The test reconnects to the same database after an application
restart. GitHub CI runs the same target.

## Run with your issuer and database

Create an empty PostgreSQL database and user that owns its schema. The service applies its Flyway migration
at startup. Register a confidential OIDC client using authorization code with `client_secret_basic` and
the callback `/login/oauth2/code/platform` on the HTTPS origin that serves the application.

| Environment variable | Value |
| --- | --- |
| `HOSTED_DATABASE_URL` | PostgreSQL JDBC URL |
| `HOSTED_DATABASE_USER` and `HOSTED_DATABASE_PASSWORD` | Database credentials |
| `OIDC_ISSUER_URI` | Trusted HTTPS issuer URI with OIDC discovery |
| `OIDC_CLIENT_ID` and `OIDC_CLIENT_SECRET` | Registered OIDC client credentials |
| `OIDC_REDIRECT_URI` | Full registered callback URL on the application origin |
| `HOSTED_PORT` | Local listener port, defaults to `18084` |

```sh
./gradlew :hosted:bootJar
java -jar hosted/build/libs/linked-archi-hosted.jar
```

The listener is on `127.0.0.1`. Serve it through an HTTPS reverse proxy for browser sign-in. Visit
`/oauth2/authorization/platform` to sign in. The application session uses an HttpOnly, Secure, SameSite=Lax
cookie, with a 30-minute idle timeout. Sign in again after an application restart.

The default landing path is `/api/v1/session`. To land in Workspace, [install its pinned package](#serve-a-pinned-workspace-build).

Provision each workspace and its memberships after the migration. For example, an operator can use `psql`
with `issuer` and `admin_subject` set to the exact issuer URI and the provider's subject for the account.

```sql
BEGIN;
INSERT INTO tenants (id, name) VALUES ('example', 'Example');
INSERT INTO workspaces (tenant_id, id, name) VALUES ('example', 'architecture', 'Architecture');
INSERT INTO principals (issuer, subject) VALUES (:'issuer', :'admin_subject');
INSERT INTO workspace_memberships (tenant_id, workspace_id, issuer, subject, role)
VALUES ('example', 'architecture', :'issuer', :'admin_subject', 'administrator');
COMMIT;
```

## Workspace API

| Request | Behaviour |
| --- | --- |
| `GET /health` | Process health |
| `GET /api/v1/session` | Signed-in issuer and subject, with `csrfToken` and `csrfHeader` for writes |
| `GET /api/v1/tenants/{tenantId}/workspaces` | Workspace list restricted to current memberships |
| `GET /api/v1/tenants/{tenantId}/workspaces/{workspaceId}` | Workspace metadata and the caller's role, or 404 |
| `PATCH /api/v1/tenants/{tenantId}/workspaces/{workspaceId}` | Rename with `{"name":"Architecture"}` as a workspace administrator |
| `POST /logout` | End the application session |

Protected reads require an authenticated session, and writes require the session's CSRF header and token.
Memberships are checked on each workspace request using the verified `(issuer, subject)` pair. Workspace
roles are `viewer`, `analyst`, `editor`, `curator` and `administrator`. A successful rename and its audit
event commit together. The audit event records actor, tenant, workspace, operation, outcome and time.

## Bind published models to workspaces

Configure the hosted service with the same trusted editing stores used to publish the models. Set either
backend or both in the hosted Spring configuration.

```yaml
linked-archi:
  models:
    git-root: /var/lib/linked-archi/editing-git
    codec: /opt/linked-archi/platform/model-codec/dist/model-codec.cjs
    bundle-directory: /var/lib/linked-archi/metamodel-bundles
    rdf4j:
      server: http://127.0.0.1:18080/rdf4j-server
      repository: linked-archi
```

After [importing a model](#import-a-canonical-model) or provisioning one through the
[editing service](branch-interoperability.md#start-a-local-editing-instance), an operator associates it with
a workspace. Use the tenant, model ID and IRI in its import receipt or existing manifest. The binding
chooses the backend for future reads of that model. Bind models whose four graph roles may be read by every
member of the workspace.

```sql
INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend)
VALUES ('example', 'shop', 'architecture', 'https://example.org/acme/shop/model', 'git');
```

The hosted service checks membership and the model binding before accessing storage. Workspace members can
list models at `GET /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/models`, then use the branch and
version GET routes in the [Editing API](../contracts/openapi-editing.json). Each backend owns its branch
history and publishes an immutable version with its asset pin. Request either representation of an immutable
version under `/api/v1/tenants/{tenantId}/models/{modelId}/versions/{versionId}`. Both reads use the same
workspace membership check.

| Suffix | Accept | Representation |
| --- | --- | --- |
| `/rdf` | `application/trig` | Exact stored UTF-8 bytes with the original logical graph IRIs |
| `/turtle` | `text/turtle` | Canonical la-gram Turtle, serialized using the version's stored asset pin |

The codec setting enables Turtle export. The bundle directory is needed for sealed extensions. `/turtle`
returns 503 when the codec or stored bundle pin is unavailable or two exports are already running on the
service instance. TriG remains available from its store. Reimport Turtle with the original sealed extension
bundle if the model uses one.

A workspace administrator can inspect `GET /api/v1/tenants/{tenantId}/models/{modelId}/versions/{versionId}/storage-manifest`.
The [versioned storage manifest](../contracts/schemas/model-version-manifest.schema.json) identifies the model,
version, RDF checksum and asset pin. It includes a SHA-256 of sorted logical N-Quads for each of the four graph
roles. RDF4J entries also carry the recorded version-specific physical contexts. Git reads the named graphs in
its immutable TriG blob.

Qualify these routes against both stores with the published CLI and disposable databases.

```sh
make qualify-hosted-models \
  LA_GRAM_GIT_CLI=/path/to/node_modules/@linked.archi/la-gram-git/dist/la-gram-git.js
```

## Import a canonical model

Build the codec from the platform checkout with Node.js 22 or later. Keep its `node_modules` beside `dist`
when placing it on the operator or hosted service machine. The package lock pins `@linked.archi/kernel@0.1.8`
and the RDF runtime. The service account needs Node on its `PATH`.

```sh
make build-model-codec
./gradlew :app:shadowJar
```

Save an operator configuration such as `import-shop.json`. Paths in this configuration resolve relative to
the configuration file. For RDF4J, use `"backend": "rdf4j"` and supply `rdf4jServer` and `rdf4jRepository`
in place of `gitRoot`.

```json
{
  "tenantId": "example",
  "modelId": "shop",
  "backend": "git",
  "gitRoot": "/var/lib/linked-archi/editing-git",
  "codec": "/opt/linked-archi/platform/model-codec/dist/model-codec.cjs"
}
```

```sh
java -cp app/build/libs/linked-archi-app.jar \
  org.linkedarchi.platform.editing.CanonicalModelImportApp import-shop.json shop.ttl
```

The importer accepts `.ttl` and `.trig`, resolves the metamodel declared in the file, and runs its model
validation using offline assets. It preserves the model IRI and verifies the four logical model, semantic,
views and provenance graph roles before creating `main`. The input file stays intact. The receipt includes
the input SHA-256, branch head, and storage manifest with the selected asset bundle and normalized RDF
checksum. Use the receipt to [bind](#bind-published-models-to-workspaces) the published model to a workspace.

### Supply a Studio extension

The default `la-gram-bundled` bundle resolves the released ArchiMate 4.0 and 3.2 metamodels by declared IRI.
For a Studio-authored extension, set `bundleId` and `bundleDirectory` in the operator configuration. Place
`<bundleId>.json` in that directory with a `documents` array. List each published extension document and
each extension dependency using its published `iri`, relative `path`, and lowercase `sha256` of the file.
The codec uses those files together with the bundled base and records a digest that identifies the full asset
set. `expectedBundleSha256` can enforce a previously recorded pin at import. Give each new asset set a new
bundle ID and retain the prior index and document bytes for stored versions that use them. Keep the codec
installation that contains a version's bundled pin available when upgrading the kernel package.

Run the hosted canonical qualification against Git and RDF4J with the released la-gram Git CLI and Studio engine.

```sh
make qualify-canonical-models \
  LA_GRAM_GIT_CLI=/path/to/node_modules/@linked.archi/la-gram-git/dist/la-gram-git.js \
  STUDIO_ENGINE=/path/to/node_modules/@linked.archi/metamodel-engine/index.cjs
```

## Enable hosted editing

Configure the same model codec used for import and export. Hosted bindings are read-only by default.
Enable writes for a platform-owned model after assigning explicit graph grants to the workspace members
who should use it. For example, grant an existing editor read access to all four roles and write access
to the three roles they maintain. The member's workspace role still determines permitted operations.

```sql
BEGIN;
INSERT INTO hosted_model_graph_grants (tenant_id, model_id, issuer, subject, read_roles, write_roles)
VALUES ('example', 'shop', :'issuer', :'editor_subject',
        ARRAY['model', 'semantic', 'views', 'provenance'], ARRAY['model', 'semantic', 'views']);
UPDATE hosted_model_bindings
SET require_graph_grants = true, editing_enabled = true
WHERE tenant_id = 'example' AND model_id = 'shop';
COMMIT;
```

Set up the curator's grant before publication. Viewers and analysts need only read grants. Removing an
explicit grant, or setting its read roles to an empty array, hides a scoped model on the next authorized
request. To pause writes while retaining scoped reads, clear `editing_enabled` and retain
`require_graph_grants`. An unscoped legacy read-only binding remains readable by its workspace members.

Use the [Editing API](../contracts/openapi-editing.json) with the hosted session cookie. For POST,
include the CSRF token and header name from `GET /api/v1/session`. Editors can create branches and submit
checksummed TriG changes against an exact base version. The model codec checks candidate RDF and merges
with the assets pinned to the target version. A write that touches any unauthorized graph is refused
in full. Scoped TriG reads include only permitted graphs and return a matching version digest. Turtle and
the administrator storage manifest require a complete graph read grant.

Workspace opens a scoped version for read-only inspection when its grant includes the model graph and
the pinned metamodel can be resolved. The model graph carries the RDF identity and metamodel declaration
needed to present the model. The TriG endpoint still exports the exact permitted graphs for narrower
grants. Diagram geometry in Workspace requires access to the views graph.

Workspace can use `authentication: 'session'` for a platform source. Its model-specific
`GET /api/v1/tenants/{tenantId}/models/{modelId}/editing-access` reads the current `propose` and `publish`
flags for the session. These flags drive the available controls. The service checks its live grants and
the workspace policy when an editing action is requested.

Curators and workspace administrators with full read access can review another editor's candidate. They
need write access to every graph changed by that candidate to publish it. Merge previews need all four
read and write grants. Workspaces default to `four-eyes`, which requires a separate publisher. A
`self-publish` workspace permits curators and administrators to publish their own reviewed changes.
A workspace administrator can also choose `optional` in Workspace settings. An editor can then inspect
their own draft and choose **Submit to branch** to publish it. The client stages the change set and
publishes it using `mode: "direct"` with the candidate digest and expected head. **Submit for review**
leaves the proposal pending for a curator. Merges, source refreshes and Git proposals still require curator review.
Full read access and write permission for each changed graph are required to publish.

Use `workspaceId` and `manageReviewPolicy` from the model's editing-access response to find the settings.
Read `GET /api/v1/tenants/{tenantId}/workspaces/{workspaceId}`. An administrator updates it with
`PATCH`, the session CSRF header, and, for example,
`{"expectedReviewPolicy":"four-eyes","reviewPolicy":"optional"}`. A stale policy returns HTTP 409.
Every model in that workspace follows the setting. The policy and publication mode are recorded in
successful publication audit events, including recovered outcomes.

Publication uses the exact candidate digest and reviewed branch head. A stale head is reported as a
conflict. A repeated successful publication returns the same immutable version.

Clients may submit and remove model provenance quads within their grants. Those quads remain RDF claims
made by the submitting client. The reviewer, author and audit actor come from the verified OIDC session.
The audit log is stored separately in PostgreSQL and includes the actor, model and applicable branch,
review and version IDs. It records an attempt before a backend mutation and appends its outcome. A repeat
publication has its own `repeated` outcome.

```sh
make qualify-hosted-editing \
  LA_GRAM_GIT_CLI=/path/to/node_modules/@linked.archi/la-gram-git/dist/la-gram-git.js \
  STUDIO_ENGINE=/path/to/node_modules/@linked.archi/metamodel-engine/index.cjs
```

### Recover interrupted review publications

Git and RDF4J persist the server-generated operation ID with each new hosted review version. If the
backend commits and PostgreSQL loses the outcome, Platform checks pending attempts automatically when
it starts and in periodic batches. Recovery appends one `recovered` audit event when the immutable
version matches the original attempt and reviewer. The event carries the original verified actor and
the published branch and version. This works after the branch has advanced again. Recovery only reads
model storage.

Attempts without matching evidence stay pending, including those from older versions that did not store
an operation ID. A recorded request failure can still get a `recovered` event if the backend later shows
that it committed. Clients can retry with the same review, digest and expected head to obtain the original
version if publication succeeded. SSH delivery has a separate [retry procedure](branch-interoperability.md#publish-reviewed-versions-to-git).

Run the interruption qualification against disposable PostgreSQL, Git and RDF4J with Java 25, Node.js
and Docker running.

```sh
make qualify-publication-recovery
```

### Resolve a hosted merge conflict

When a preview includes a `resolution` plan, its groups describe the kernel's target and source choices.
A hosted editor with full graph read and write grants can post one choice per group to
`POST /api/v1/tenants/{tenantId}/models/{modelId}/reviews/{reviewId}/resolve`. Send the expected target
and source heads from the reviewed merge. The platform recomputes the merge under the target's asset
pin, retains compatible changes and creates a fresh review with the resolver's identity. The candidate
still goes through validation and the workspace publication policy. A published resolution records both
parents and advances the target only. If either head has moved, preview the merge again. Conflicts that
require branch edits can be addressed on the branch before a new preview.
Run the [Workspace sign-in qualification](#qualify-workspace-sign-in) to exercise the resolution flow
through the hosted API and Review screen.

### Refresh an imported source through review

An editing-enabled model can use a dedicated branch for imported source versions. A model without a
source branch binding uses the existing platform-owned workflow. Read-only bindings stay read-only.

After enabling hosted editing, use `POST /api/v1/tenants/{tenantId}/models/{modelId}/branches` to
create a branch named `imported-source`. Set `fromVersion` to the immutable canonical seed that
represents the initial source snapshot. Keep the existing edited branch as your merge target. Set
`source_branch_id` to the returned branch `id` as the operator.

```sql
UPDATE hosted_model_bindings
SET source_branch_id = :'source_branch_id'
WHERE tenant_id = 'example' AND model_id = 'shop';
```

Give the workspace administrator who proposes source refreshes explicit read and write grants for
`model`, `semantic`, `views` and `provenance`. Use the administrator's OIDC session and the CSRF
header and token from `GET /api/v1/session`.

1. Read the bound source branch's current head. It must be the canonical seed or a previously
   published source refresh. Post to
   `/api/v1/tenants/{tenantId}/models/{modelId}/branches/{branchId}/source-refresh`.
   Set `expectedHeadVersion` to that head and `sourceRevision` to the source's revision label, such as a
   commit ID or run ID. Send `snapshot.trig` as the complete canonical TriG snapshot from that revision and
   `snapshot.sha256` as the checksum of its exact UTF-8 bytes.
2. The service derives the added and removed quads against the current source head and validates
   the candidate against the pinned metamodel. A quad absent from the submitted snapshot counts as
   a removal from the source branch. Check that the input is complete before submitting it. Staging
   creates an `import` review and leaves all branch heads in place. A stale head returns
   `head_changed`. Equivalent RDF at the current source head returns `already_integrated`.
3. Use the existing review and publish endpoints with the exact candidate digest and reviewed head.
   The workspace review policy applies. With the default four-eyes policy, a separate authorized
   curator or administrator publishes the review. Publication advances only the source branch.
   Its immutable version records the prior source version as parent. Readers with full model access
   can see `sourceRefresh.revision` and `sourceRefresh.sha256` on the source review and version. The
   submitted digest identifies the input file. Canonical serialization can give the published
   snapshot a different digest.
4. Preview a merge on the edited branch, using the bound source branch ID and its published version
   as the source, and the edited branch's current head as the expected target. Review that merge
   before publishing. Compatible source changes and approved edits are retained together. An
   overlapping change appears as a conflict in the review. The earlier approved source version
   remains in the history and serves as the base for a subsequent refresh.

Ordinary change-set submissions, Git ingress and merge reviews targeting the bound source branch
are refused. This also applies to publishing an ordinary edit review created before the binding
was set. The hosted route accepts snapshots supplied by an authorized operator. Connector acquisition
and scheduling are tracked in [P11](plan.md#first-implementation-backlog).

With Java 25, Node.js and Docker running, exercise source refresh and reviewed merge on both model
stores with `make qualify-source-refresh`.

## Connect a hosted Git repository

Bind a platform-owned model after [enabling hosted editing](#enable-hosted-editing). The hosted
service uses the same Git binding with either the Git or RDF4J model store. Configure one binding per
model and use explicit SSH URLs. Use repositories with the SHA-1 object format for this adapter.
Register the trusted forge host keys in the service's known-hosts file and grant the service's SSH
identity access to the bound repositories.

```yaml
linked-archi:
  git:
    outbox-root: /var/lib/linked-archi/git-delivery
    model-file: model.trig
    known-hosts: /etc/linked-archi/git-known-hosts
    repositories:
      - tenant-id: example
        model-id: shop
        work-url: ssh://git@git.example.org/architecture/shop-work.git
        publication-url: ssh://git@git.example.org/architecture/shop-published.git
        identity-file: /etc/linked-archi/keys/shop-git
```

Keep the outbox persistent and writable by the service account. It stores the immutable mapping from
platform versions to their delivery commits. Keep it separate from the authoritative model store and
include it in backup and restore. Keep the private key readable by the service account.

A branch named `main` uses `refs/heads/work/main` for editor submissions and
`refs/heads/published/main` for reviewed delivery. Git access covers the complete RDF model and
its history. Admit only complete-model readers to the Git repositories. Grant editors write access
to the working refs and reserve publication writes for the service identity. Use separate private
repositories to enforce these permissions with repository ACLs. If a single repository holds both
roles, enforce distinct working and publication ref permissions on the forge. Protect publication
refs against deletion and non-fast-forward updates. Verify the configured permissions with the
intended service and editor identities before enabling a live binding.

Use the OIDC session and the CSRF header returned by `GET /api/v1/session` for both requests below.
The branch API supplies the opaque branch ID and its current `headVersion`.

1. A curator or administrator with full graph read grants calls
   `POST /api/v1/tenants/{tenantId}/models/{modelId}/branches/{branchId}/git-publication` with
   `{"expectedHeadVersion":"version-…"}`. The receipt gives the exact commit ID, publication
   repository and ref, plus the working ref to push to. The commit contains the exact stored TriG
   and `linked-archi-version.json`, with Git parents corresponding to the platform version's
   parents. Delivery can be retried for the same current head and reuses the same commit.
2. The editor starts from that delivered commit, saves the model in la-gram, and pushes a single
   child commit containing the updated TriG to the bound working ref. For a later edit, start
   from its newly delivered base. If the working ref still points to a previously reviewed
   submission, its owner can recreate it from that base or replace it with an explicit lease
   against the reviewed working commit, as permitted by the forge.
3. An editor, curator or administrator with all four graph read and write grants calls
   `POST /api/v1/tenants/{tenantId}/models/{modelId}/branches/{branchId}/git` with
   `{"expectedHeadVersion":"version-…","gitCommit":"<full-working-tip-oid>"}`. Platform checks
   that the supplied commit is the current working tip and has exactly one parent, the current
   branch's protected delivery. The codec validates the candidate using the pinned metamodel and
   creates a review with origin `la-gram`. The OIDC principal identifies the submitter in the
   platform audit. The Git commit ID preserves its source lineage.
4. Publish the review through the existing review API and policy. Deliver the new branch head
   separately when it should be available on the protected Git ref.

If the platform head moves, open the current head and prepare the change against its protected
delivery. If the protected Git ref diverges, fix the binding or reconcile the remote ref before
retrying. The service uses a conditional fast-forward for delivery and leaves the working ref in
place. The API derives the repository and ref from the operator binding and hosted branch.

Run the hosted Git qualification with Java 25, Node.js, Docker and the released la-gram Git CLI.
The runner uses disposable Git repositories with separate SSH identities and exercises the binding
on both model stores.

```sh
make qualify-hosted-git \
  LA_GRAM_GIT_CLI=/path/to/node_modules/@linked.archi/la-gram-git/dist/la-gram-git.js
```

## Qualify Workspace sign-in

Run `npm ci` and `npm run build` in the Workspace checkout. With Java 25, Node.js, Docker and a Chromium
browser available, run the signed-in browser proof from the platform checkout.

```sh
make qualify-workspace-oidc WORKSPACE_CHECKOUT=../linked-archi-workspace
```

The proof uses the built Workspace, a signed loopback OIDC issuer, PostgreSQL and both editing stores.
An editor submits through the Workspace UI, a different curator reviews and publishes, and a viewer
refreshes to the same RDF. The assertions cover scoped action flags, CSRF, a stale draft, the metamodel
pin, exact publication bytes and audit attribution after a server restart.
It also checks that a user with fewer graphs sees the authorized projection after publication and
refresh, and that Workspace reports when the grant excludes the model graph. The conflict scenarios
exercise both choices for same-field and catalog delete-versus-edit conflicts, check that staging
keeps both heads intact, and verify that stale heads and the four-eyes policy block publication.

## Serve a pinned Workspace build

Obtain the exact `@linked.archi/workspace` npm archive and its independently recorded SHA-256 from
the release handoff. Keep the archive as a file readable by the hosted service. Configure the
matching kernel's complete `assets/` directory and the metamodel SHA-256 from the model's version
manifest. The Workspace archive and the model's metamodel bundle have separate digests.

```yaml
linked-archi:
  web:
    after-sign-in: /workspace/
  workspace-delivery:
    archive: /opt/linked-archi/releases/linked.archi-workspace-<version>.tgz
    sha256: <workspace-archive-sha256>
    metamodel-assets: /opt/linked-archi/releases/kernel-assets
    metamodel-sha256: <model-asset-bundle-sha256>
    tenant-id: example
    model-id: shop
```

Proxy `/workspace/`, `/api/`, `/oauth2/` and the OIDC callback to the hosted service on the same
HTTPS origin. Sign in at `/oauth2/authorization/platform`. Workspace opens the configured model.
An authenticated link such as `/workspace/?tenant=example&model=another-model` opens another model
when the account has access and its model version uses the installed bundle.

The service checks both pins at startup. It serves the verified client modules, workers, WebAssembly
and staged la-gram editor under `/workspace/build/<archive-sha256>/`. The model's bundled public
catalogue and its checksum manifest are under `/workspace/metamodel/<bundle-sha256>/`. These
checksummed static paths can be fetched without a session. The page and all model data use the
authenticated session and current grants. Workspace still checks the metamodel manifest against
each opened model version. An unavailable pin produces an opening error. This installation serves
one bundled kernel asset set and tracks versioned organisation extensions under F05.

To qualify the same bytes intended for deployment, pass the archive and its pin directly. The
Workspace checkout supplies the browser test dependencies and the installed kernel assets.

```sh
make qualify-workspace-delivery \
  WORKSPACE_CHECKOUT=../linked-archi-workspace \
  WORKSPACE_PACKAGE=/path/to/linked.archi-workspace-<version>.tgz \
  WORKSPACE_SHA256=<workspace-archive-sha256>
```

A pre-release candidate can be built in a clean Workspace checkout with `npm ci`, `npm run build`
and `npm pack --ignore-scripts`. Record the checkout commit and the archive SHA-256 for the
qualification. Repeat it with the published archive before promoting a release.

### Qualify the packaged hosted server

Build the hosted JAR with `./gradlew :hosted:bootJar` from the selected Platform commit. For a staging
bundle, include the operator import JAR from `:app:shadowJar`, the built model codec with its manifest
and lockfile, and the published Workspace archive. Record the Platform commit and the checksums of the
bundle and the files inside it.

Unpack the bundle, verify its checksums and install the codec dependencies with
`npm --prefix "$preview_dir/model-codec" ci --omit=dev`. Set `preview_dir` to the unpacked bundle
directory and `workspace_sha256` to the release archive's recorded SHA-256. Run the existing
Workspace browser qualification against the executable JAR and the codec from that installation.

```sh
make qualify-workspace-delivery \
  WORKSPACE_CHECKOUT=../linked-archi-workspace \
  WORKSPACE_PACKAGE="$preview_dir/workspace/linked.archi-workspace-0.1.0.tgz" \
  WORKSPACE_SHA256="$workspace_sha256" \
  HOSTED_JAR="$preview_dir/linked-archi-hosted.jar" \
  MODEL_CODEC="$preview_dir/model-codec/dist/model-codec.cjs"
```

The check launches the JAR as a child process with a loopback test issuer and disposable PostgreSQL,
Git and RDF4J. Chromium opens the pinned Workspace archive and publishes reviewed RDF. A new process
reads the same versions and audit entries after restart. Run the deployed sign-in and native la-gram
checks on the [intended forge and staging origin](branch-interoperability.md#run-the-two-tool-scenario-against-forge-test-repositories).
