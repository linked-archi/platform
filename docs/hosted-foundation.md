# Hosted foundation

The hosted service is the platform that people sign in to. It keeps workspaces with their members and models, takes
changes through a review, publishes versions, and serves the Linked.Archi Workspace. This page describes how to run
the service, and each of its parts with its settings and requests.

- To try it on one computer, use the [starter](../examples/starter/README.md).
- To run it for an organisation, begin with [Run the service's image](#run-the-services-image).
- To add your own look, screens, page or program, read the [integrator's guide](integrators-guide.md).

The service is a Spring Boot application in `hosted/`. PostgreSQL holds the workspaces, their members and access, the
published metamodel sets and the audit trail. The models are in Git repositories of the service's own, or in RDF4J. The
code that stores, changes and reviews models is in `app/`, which also holds the upload prototype.

## Run the qualification

With Java 25 and Docker running, execute `make qualify-hosted-foundation`. It builds
`hosted/build/libs/linked-archi-hosted.jar` and runs sign-in, sign-out and authorization against disposable
PostgreSQL and a signed, loopback-only OIDC test issuer. The test reconnects to the same database after an
application restart. The sign-out tests run against an issuer that keeps a session for a browser, with and
without an address that ends it (TEN-02).

A boundary suite gives two tenants two workspaces each, with a workspace and a model of the same name in both
tenants, and sends a request of every hosted route family (TEN-01, TEN-07). Each account lists the workspaces
it belongs to and their resources only. A request that names another workspace's resources, in the account's
own tenant or the other one, is answered as for identifiers that do not exist, and changes no table and no
stored file; forwarded headers and caller-supplied tenant claims change nothing. One session serves an
account's workspaces in both tenants, with the role it holds in each, and a session left idle for its timeout
ends (TEN-02). Each workspace also has a service principal, and the suite repeats its requests with each one's
key: a key reaches its own workspace's resources only, and a forged one is refused (TEN-04). GitHub CI runs the
same target.

## Run with your issuer and database

Create an empty PostgreSQL database and user that owns its schema. The service applies its Flyway migration
at startup. Register a confidential OIDC client using authorization code with `client_secret_basic` and
the callback `/login/oauth2/code/platform` on the HTTPS origin that serves the application. Register
`/signed-out` on that origin too, as an address the provider returns to after sign-out
([Sign-out](#sign-out)).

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
`/oauth2/authorization/platform` to sign in. A browser that opens a page without a session is sent there, and
sign-in brings it back to that page. Every other request without a session is answered with HTTP 401, and so is
every request under `/api/`, so that a page's own requests and a program get a status. The application session
uses an HttpOnly, Secure, SameSite=Lax cookie, with a 30-minute idle timeout. Sign in again after an application
restart.

The application requests the `openid`, `email` and `profile` scopes. The identity provider releases the account's
`email` and `email_verified` claims for `email`: an invitation is accepted with a verified address, and
administrators see that address in the member list. It releases the claim `name` for `profile`: the other members
see that name beside the account's changes ([Names and personal settings](#names-and-personal-settings)). Without
`profile`, sign-in works, and members have no name until they choose one. A configuration that sets
`spring.security.oauth2.client.registration.platform.scope` keeps `email` in it.

Sign-in lands on the landing page, `linked-archi.web.after-sign-in`: a fixed path on the application origin, by
default `/api/v1/session`. To land in Workspace, [install its pinned package](#serve-a-pinned-workspace-build).
Sign-in lands elsewhere in two cases:

- **The browser asked for a page while it was signed out.** Sign-in lands on that page, with the query of its
  address, so a link to a model opens that model for a person who has to sign in first. The fragment of the
  address, which names the Workspace's screen, does not reach the service. The browser keeps it through a sign-in
  that the identity provider completes without showing a page of its own, and drops it otherwise. The service
  keeps the page's address for the browser's session and for one sign-in. It keeps no address of more than 2,000
  characters.
- **The browser opened an invitation link.** Sign-in lands on the invitation.

A sign-in that does not succeed ends on `/login?error`: *Sign-in did not succeed*, a page of the platform's own
with a link to try again. A sign-in does not succeed when the person cancels it, when it takes longer than the
session lasts, or when the identity provider's answer is refused.

`/login` itself, opened by its address or from a bookmark, starts sign-in. A browser that is signed in goes to the
landing page instead.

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

### Sign-out

`POST /logout` with the session's CSRF header ends the session. The answer names the address the browser goes to
next, and the page that signed out sends the browser there:

```json
{"next": "/signed-out"}
```

The answer is not a redirect, because a page's `fetch` cannot follow a redirect to the identity provider. The
Workspace page signs out this way for **Sign out** in the Workspace's top bar.

| Setting | Default | What it says |
| --- | --- | --- |
| `linked-archi.web.after-sign-out` | `/signed-out` | The page a browser lands on after sign-out: a fixed path on the application origin, as `after-sign-in` is |
| `linked-archi.web.provider-sign-out` | `true` | Whether signing out also ends the identity provider's session |

- **The identity provider's session ends too** when the provider's discovery document names an
  `end_session_endpoint` and `provider-sign-out` is on. `next` is then the provider's address, with the account's
  ID token as `id_token_hint` and the page after sign-out as `post_logout_redirect_uri`. The provider ends its
  session and sends the browser back, so the next sign-in asks for an account again. A page sends the browser to
  `next` and does not log or keep the address, because it carries the ID token.
- **Register the page after sign-out with the provider**, as the callback is registered. Its address is
  `after-sign-out` on the origin of the callback, for example `https://platform.example.org/signed-out`. A
  provider refuses an address it does not know and leaves the browser on a page of its own. The provider's session
  can stay open then, so the next page signs in again without asking, as if nobody had signed out. The
  [starter](../examples/starter/README.md)'s `identity/realm.json` registers the address for Keycloak, in the
  client's `post.logout.redirect.uris`.
- **An identity provider that signs people in through another one** ends its own session only. A provider that
  offers sign-in with an account of another provider is such a one. The other provider's session stays, so the
  next sign-in asks for an account again and can then pass without a password.
- **The identity provider's session stays** when the provider names no such endpoint, or when
  `provider-sign-out` is `false`. `next` is then the page after sign-out, and the next sign-in passes without a
  password for as long as the provider's session lasts. Turn the setting off for an installation behind a single
  sign-on that the platform must not end.
- **The signed-out page**, `/signed-out`, is the platform's own: *You are signed out*, with a link to sign in. It
  needs no session and has no script. When the identity provider's session stays, the page says so. A browser
  that is signed in is sent from it to the landing page.
- **A session that has already ended** has nothing to end: `POST /logout` answers 401. The identity provider's
  session stays then, because the ID token that names it went with the platform's session.
- **A request that is still under way** when the session ends can be answered 401. A page that signs out while it
  is loading can receive such answers before the browser leaves it.

## Run the service's image

The image of a [release](releases.md) is `ghcr.io/linked-archi/platform`, for amd64 and arm64. The text of the
release gives its full name, with the digest.

The image holds the service's JAR, the operator's JAR with the [import](#import-a-canonical-model), the model codec
with the packages it runs with, and a Workspace build made from `WORKSPACE_COMMIT` of the Workspace's repository. That
build's version names the commit, as a pre-release of the version after the Workspace's latest release, such as
`0.1.1-commit.d992e719f08f`. `NOTICE`, in `/opt/linked-archi`, says where the licences of everything in the image are.

In a checkout of the repository, `make hosted-image` builds the image as `linked-archi-hosted:local`, from
`containers/hosted.Dockerfile` with the pins of `config/runtime.env`. The last stage installs the updates that Ubuntu
published after the base image was made.

`make hosted-image VERSION=0.1.0` builds the image as a version, as the release workflow does. The two JARs, the
service's first log line and the image's label `org.opencontainers.image.version` then name it. Without `VERSION`, the
JARs are `0.0.0-SNAPSHOT` and the label is empty.

The image brings its own settings: the Git model store and the bundle directory under `/var/lib/linked-archi`,
the codec, and the [Workspace delivery](#serve-a-pinned-workspace-build) of that build with the codec's kernel
assets, both pinned by the SHA-256 of this build. An installation gives it the rest.

| What | How |
| --- | --- |
| The database and the OIDC client | The environment variables of [the table above](#run-with-your-issuer-and-database) |
| Its settings | `/etc/linked-archi/application.yml`, read after the image's own, which it overrides. It names the model the Workspace opens (`linked-archi.workspace-delivery.tenant-id` and `model-id`) and the landing page (`linked-archi.web.after-sign-in: /workspace/`), and adds RDF4J, Git bindings or a public origin as this page describes them |
| Its data | A volume at `/var/lib/linked-archi`: the Git store in `editing-git`, the metamodel bundles in `metamodel-bundles`. The service makes both folders when it starts |
| Its address | Port `8080` of the container, on every address of the container. Publish it behind an HTTPS reverse proxy, as above |

The service runs as user 10001. The operator's tool runs in the same image, with the codec at
`/opt/linked-archi/model-codec/dist/model-codec.cjs` and the Git store at `/var/lib/linked-archi/editing-git`:

```sh
java -cp /opt/linked-archi/linked-archi-app.jar \
  org.linkedarchi.platform.editing.CanonicalModelImportApp import-shop.json shop.trig
```

The [starter](../examples/starter/README.md) runs the image on one computer, with PostgreSQL, an identity
provider for development and a sample model. `make verify-starter` builds the image and runs the starter as
its README says, alone and with its `own-ui/`, in a Compose project of its own that it removes at the end.
It checks that the image names the platform and holds the licence files, and with `VERSION` that the image
and the service's log name that version. It checks over HTTP what needs no browser: the seed, written once;
`/workspace/delivery.json`, a 401 for the rest without a session, and the way to sign-in for a browser that
opens a page; alex's sign-in through the identity provider, the page with the shell's files, the sample
model read through the API, and signing out, which ends the identity provider's session too; sam's sign-in
in the same browser through a link to the model, which sign-in comes back to; and with `own-ui/`, the page
at `/portal/` with its content security policy, the return to it after signing in and after signing out, and
the return to `/workspace/` for a browser that asked for it signed out. GitHub CI runs it on pull requests
and on pushes to `main`.

## Back up and restore

The data of an installation is in two places ([PD-28](decisions.md#pd-28)), and each names what the other holds. The
database has the workspaces with their members and access, and an audit trail that names versions and reviews. The model
store has those versions and reviews. So a backup is a copy of both, made while the service is stopped.

| What | Where it is | What it holds |
| --- | --- | --- |
| The database | PostgreSQL | Workspaces, members, invitations and access to models; service principals with the hashes of their keys; report definitions; searches; the published metamodel sets; the audit trail |
| The model store | The folder `editing-git` in the volume at `/var/lib/linked-archi`, or the data folder of the RDF4J server | The models, with their branches, versions and reviews |
| The deliveries to a Git host | The folder that `linked-archi.git.outbox-root` names, for an installation with a [Git binding](#connect-a-hosted-git-repository) | The commit that each version was delivered as |
| The bundle directory | The folder `metamodel-bundles` in the volume | A copy of the published sets, which the service [writes again](#where-the-sets-are-kept) when it is missing, and the [bundles that an operator supplied](#supply-a-studio-extension), which are nowhere else |

Copy the whole volume, and the folder of the deliveries if it is outside the volume. These commands back up the
[starter](../examples/starter/README.md), or an installation made from it. Run them in the folder of its
`compose.yaml`:

```sh
docker compose stop platform
docker compose exec -T db \
  pg_dump --username=linked_archi --format=custom linked_archi > registry.dump
docker compose run --rm --no-deps -T --entrypoint tar platform \
  -C /var/lib/linked-archi -cz . > stores.tar.gz
docker compose up --wait
```

Keep the two files together, on another computer than the installation's. They hold every model and the members'
names and e-mail addresses, so protect them as you protect the installation. You can also copy the data in
another way, for example with a snapshot of a managed database and one of the volume's disk. Stop the service
for that too.

A restore starts with an empty database and an empty volume. The first command below makes them empty: it deletes the
data that is there now.

```sh
docker compose down --volumes
docker compose up --wait db identity
docker compose exec -T db \
  pg_restore --username=linked_archi --dbname=linked_archi --single-transaction < registry.dump
docker compose run --rm --no-deps -T --entrypoint tar platform \
  -C /var/lib/linked-archi -xz < stores.tar.gz
docker compose up --wait
```

The database is restored before the platform starts, because the platform makes its tables in an empty database.
`identity` is started with it, because the starter's platform uses the network of its identity provider.

- **Back up before every upgrade, and regularly between upgrades.** A restore brings back the installation as it was at
  the time of the backup. What people did after that is lost.
- **Restore with the release that made the backup, or with a later one.** The service brings the tables of an earlier
  release up to date when it starts. It also starts on the tables of a later release, with no more than a warning in
  its log, so check the release yourself.
- **Restore on Linux 5.6 or later, with the image for the computer's own architecture.** The `tar` in the image uses a
  system call that an older kernel does not have, and an emulator of another architecture does not either. It then
  stops with *Function not implemented*. Docker Desktop brings a kernel that is new enough.
- **Stop an RDF4J server too**, and copy its complete data folder. Restore that folder before the server starts.
- **Keep the settings with the rest of your configuration.** A backup does not hold them: the files in
  `/etc/linked-archi`, the folder that extends the Workspace page, the SSH keys for a Git host, and the environment
  variables with the secrets. It does not hold the accounts either, which are in the identity provider.
- **Move the refs of a Git host back by hand.** A restore does not reach the Git host, which keeps what was delivered
  after the backup. With a [Git binding](#connect-a-hosted-git-repository), record its refs with the backup:
  `git ls-remote <publication-url> 'refs/heads/published/*'`, and `git ls-remote <work-url> 'refs/heads/work/*'` where
  the binding sets `start-working-refs`. After a restore, move each ref that a later delivery moved back to its
  recorded commit. This needs the Git host's protection of publication refs against non-fast-forward updates lifted for
  that change. Until its publication ref is moved back, a branch's next delivery is refused with 409
  `git_reference_changed`, because the ref diverges from the version history that the restored model store holds.

`make verify-starter` runs these commands on the starter. Before the backup it renames the workspace and adds a branch
to the model, and after the backup it does both again. After the restore it checks that the workspace's name and the
model's branches are those of the backup.

## Workspace API

| Request | Behaviour |
| --- | --- |
| `GET /health` | Process health |
| `GET /api/v1/session` | Signed-in issuer and subject, the `actorId` that the account's own reviews carry as `authorId`, the `name` that other members see, the verified `email` when the identity provider reported one, and `csrfToken` and `csrfHeader` for writes |
| `GET /api/v1/tenants/{tenantId}/account` | The account's own [name and settings](#names-and-personal-settings) in the tenant, with their revision |
| `PATCH /api/v1/tenants/{tenantId}/account` | Change the account's own name or settings |
| `GET /api/v1/tenants/{tenantId}/workspaces` | Workspace list restricted to current memberships |
| `GET /api/v1/tenants/{tenantId}/workspaces/{workspaceId}` | Workspace metadata and the caller's role, or 404 |
| `PATCH /api/v1/tenants/{tenantId}/workspaces/{workspaceId}` | Rename with `{"name":"Architecture"}` as a workspace administrator |
| `GET /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/models` | The workspace's models that the caller can read, each with its identifier, its IRI and [its names](#bind-published-models-to-workspaces). `add` says whether the caller can add one, and `manage` whether the caller can turn editing on and remove one |
| `POST /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/models` | As a workspace administrator: [add a model](#add-a-model-to-a-workspace), with the access to it |
| `PATCH /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/models/{modelId}` | As a workspace administrator: [turn editing on](#turn-editing-on-or-remove-a-model) with `{"editingEnabled":true}` |
| `DELETE /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/models/{modelId}` | As a workspace administrator: [remove a model](#turn-editing-on-or-remove-a-model), and keep its data |
| `GET /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/members` | As a workspace administrator: the members, their names, roles, model grants, verified addresses and last sign-in, and pending invitations, with the list's revision |
| `POST /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/members` | Add an account of the administrator's issuer, with its role and grants |
| `PUT /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/members/{memberId}` | Replace a member's role and grants |
| `DELETE /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/members/{memberId}` | Remove a member and their grants on the workspace's models |
| `POST /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/members/invitations` | Invite an e-mail address with a role and grants; the response carries the link's token once |
| `DELETE /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/members/invitations/{invitationId}` | Revoke a pending invitation |
| `GET /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/service-principals` | As a workspace administrator: the service principals, their roles, model grants and keys, with the list's revision |
| `POST /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/service-principals` | Create a service principal with its role, grants and first key; the response carries the key once |
| `PUT /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/service-principals/{servicePrincipalId}` | Replace a service principal's name, role and grants |
| `DELETE /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/service-principals/{servicePrincipalId}` | Remove a service principal: revoke its keys, remove its membership and grants |
| `POST /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/service-principals/{servicePrincipalId}/keys` | Issue another key; the response carries it once |
| `DELETE /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/service-principals/{servicePrincipalId}/keys/{keyId}` | Revoke a key |
| `GET /invitations/{token}` | The invitation link: leads through sign-in to the invitation page |
| `GET /invitations/current` and `POST /invitations/current` | The signed-in invitee's invitation page, and accepting it |
| `POST /logout` | End the session. The answer's `next` is the address the browser goes to ([Sign-out](#sign-out)) |
| `GET /signed-out` | The page after sign-out, read without a session |
| `GET /login` | Start sign-in, or go to the landing page when signed in |
| `GET /login?error` | The page of a sign-in that did not succeed, read without a session |

Protected reads require an authenticated session, and writes require the session's CSRF header and token. A
program sends a service principal's key instead, on the routes under `/api/v1/tenants`
([Give a program a key](#give-a-program-a-key)). Memberships are checked on each workspace request using the verified `(issuer, subject)` pair. Workspace
roles are `viewer`, `analyst`, `editor`, `curator` and `administrator`. A successful rename and its audit
event commit together. The audit event records actor, tenant, workspace, operation, outcome and time.
An operator provisions a workspace's first administrator. From then on its administrators
[manage the members](#manage-members-and-model-access) themselves.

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
list models at `GET /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/models`. Each model in the list has the
`names` that it gives itself in the head version of `main`, one for each language that it is named in
([PD-27](decisions.md#pd-27)). The names are statements of the model graph, so a member who does not read that graph
gets the model without them. A version that was stored by release 0.1.1 or an earlier one does not record names. They
appear when the next change to the model is published.

The branch and version GET routes are in the [Editing API](../contracts/openapi-editing.json). Each backend owns its
branch history and publishes an immutable version with its asset pin. Request either representation of an immutable
version under `/api/v1/tenants/{tenantId}/models/{modelId}/versions/{versionId}`. Both reads use the same
workspace membership check.

| Suffix | Accept | Representation |
| --- | --- | --- |
| `/rdf` | `application/trig` | Exact stored UTF-8 bytes with the original logical graph IRIs |
| `/turtle` | `text/turtle` | Canonical la-gram Turtle, serialized using the version's stored asset pin, or the installed bundled assets for a version pinned to [those of an earlier kernel](#take-a-newer-kernel) |

The codec setting enables Turtle export. The bundle directory is needed for sealed extensions. `/turtle` returns 503
when the codec or stored bundle pin is unavailable, when two exports are already running on the service instance, and
when the model is beyond [the codec's limits](#limits-of-a-model). TriG remains available from its store. Reimport
Turtle with the original sealed extension bundle if the model uses one.

A version that pins a sealed extension bundle also answers that bundle, so that a client can load the
metamodel the version was validated with. The accounts that read the version read it, including an account
that reads only some of its graphs.

| Suffix | Content type | Representation |
| --- | --- | --- |
| `/asset-bundle` | `application/json` | The bundle's index as stored: the IRI, path and SHA-256 of each document |
| `/asset-bundle/documents/{sha256}` | The document's RDF type, `text/turtle` for `.ttl` | The document the index lists with that SHA-256 |

The service reads the bundle directory under the codec's rules: plain files inside the directory, no links,
the same size limits. It answers the index only when the codec would read it, and a document only while its
bytes have the SHA-256 the index gives. Both routes answer 404 for a version on the default bundle, and the
second for a digest the index does not list. A bundle that is missing, or that differs from its index,
answers 503 `unavailable`. The version's pin covers the bundle's identifier, the index and each entry. A
client recomputes it from the index with the formula given for `AssetBundleIndex` in the
[Editing API](../contracts/openapi-editing.json) and refuses a bundle that is not the pin. The pin does not
cover the bundled assets the bundle is loaded beside: the version names those as `bundledAssetsSha256`.

A workspace administrator can inspect `GET /api/v1/tenants/{tenantId}/models/{modelId}/versions/{versionId}/storage-manifest`.
The [versioned storage manifest](../contracts/schemas/model-version-manifest.schema.json) identifies the model,
version, RDF checksum and asset pin, with `bundledAssetsSha256` for a version on a bundle of its own. It
includes a SHA-256 of sorted logical N-Quads for each of the four graph
roles. RDF4J entries also carry the recorded version-specific physical contexts. Git reads the named graphs in
its immutable TriG blob.

Qualify these routes against both stores with disposable databases and a `la-gram-git` on the kernel the codec
pins, since the run checks the asset pin of the versions the CLI stores. That is the published CLI once la-gram
releases it on kernel `0.1.17`, and until then a build of la-gram's `main` with that kernel
([PD-22](decisions.md#pd-22)).

```sh
make qualify-hosted-models \
  LA_GRAM_GIT_CLI=/path/to/node_modules/@linked.archi/la-gram-git/dist/la-gram-git.js
```

## Add a model to a workspace

An administrator of a workspace adds a model in the Workspace, without an operator and without SQL
([PD-29](decisions.md#pd-29)). The installation needs the codec and a model store in its
[settings](#bind-published-models-to-workspaces).

Open **Administration → Models** and choose **Add model**. The model comes from a file, in one of the RDF formats that
the Workspace reads, or starts empty, in a bundled language or in the language of a
[metamodel set](#publish-a-metamodel-set-for-a-workspace) that the workspace has published. For a file, the form first
shows the model's name, its language and what it contains. It says why a file cannot be added, for example because it
has blank nodes. The administrator then chooses the model's identifier and who can open it. The Workspace's
[guide to embedding](https://github.com/linked-archi/workspace/blob/main/docs/embedding.md) describes the form.

### Add a model with a request

The Workspace adds the model with one request, which a page of your own can send too. It needs the session of an
administrator, because a service principal cannot add models. The list of the workspace's models has `add: true` for
those who can.

```http
POST /api/v1/tenants/example/workspaces/architecture/models

{"id": "shop", "rdf": "<the model as TriG>", "access": "members"}
```

- **`id`** is the model's identifier, which is part of its address. It has up to 128 letters, digits, hyphens and
  underscores, is unique in the tenant, and stays as it is.
- **`rdf`** is the complete model as TriG, with its four named graphs, as a version's `/rdf` gives it. Each resource
  needs an IRI: a model with blank nodes is refused.
- **`access`** says who can open the model. With `members`, every member and every pending invitation gets access. All
  of them read the whole model, and editors, curators and administrators also change it. With `self`, only the
  administrator who adds it gets access. A service principal gets none in either case. The access is changed later
  under [Manage members and model access](#manage-members-and-model-access), and someone who joins later is given
  theirs there.
- **`assetBundle`** names a [metamodel set](#publish-a-metamodel-set-for-a-workspace) that this workspace has published,
  by its `id` and `sha256`, for a model in the language of that set. Leave it out for a model in a bundled language.

The platform checks the model before it stores anything. A model that breaks a rule of its language is refused with
HTTP 422 and the `findings`, because every later change would be refused until all of them are corrected. Warnings do
not stop it. An added model can be edited at once.

You can send the same request again when an answer was lost. The platform answers 200 if the model is there and nobody
has changed it since, and it completes an addition that was interrupted. If another model has the identifier, the answer
is 409 `model_exists`. The audit log records each addition of a model that passed the check as `workspace.model.add`.

An installation with one model store keeps new models there. With both, they go to Git, unless
`linked-archi.models.new-models` is set to `rdf4j`.

### Turn editing on, or remove a model

An administrator of a workspace does both in the Workspace, under **Administration → Models**
([PD-30](decisions.md#pd-30)). A model whose editing is off has the button **Turn on editing**, and each model except
the open one has the button **Remove**. Both first say what will happen, and wait for the administrator to confirm it.

The Workspace sends one request for each, which a page of your own can send too. The requests work for each of the
workspace's models, also for one that the administrator cannot open. The list of the workspace's models has
`manage: true` for those who can send them. A service principal cannot.

```http
PATCH /api/v1/tenants/example/workspaces/architecture/models/shop

{"editingEnabled": true}
```

**Turning editing on** is needed for a model that an operator has imported. An added model can be edited from the start.
The installation needs the codec. A model that can be edited is open only to those who have a grant for it, so the
request also writes grants:

- If the model was open to every member until now, each member and each pending invitation gets access. All of them read
  the whole model, and editors, curators and administrators also change it.
- A member or an invitation that has a grant for the model keeps it as it is, also one that denies the model.
- If the model already required grants, nobody's access changes. Give the editors write access under
  [Manage members and model access](#manage-members-and-model-access).
- A service principal gets no access.

```http
DELETE /api/v1/tenants/example/workspaces/architecture/models/shop
```

**Removing a model** hides it from everybody at once, also from the administrators. The platform keeps its versions, the
access to it, its report definitions and its searches, and its identifier stays taken. The request is refused with
409:

- `model_connected_to_git`, if the settings connect the model to a [Git repository](#connect-a-hosted-git-repository). Take
  the model out of `linked-archi.git.repositories` and restart the service first.
- `last_model`, if the administrator cannot open another model of the workspace. The Workspace opens Administration from
  a model, so nobody could add a model there again.

An operator brings a removed model back in the database:

```sql
SELECT workspace_id, model_id, removed_at FROM hosted_model_bindings
WHERE tenant_id = 'example' AND removed_at IS NOT NULL;

UPDATE hosted_model_bindings
SET removed_at = NULL, removed_by_issuer = NULL, removed_by_subject = NULL
WHERE tenant_id = 'example' AND model_id = 'shop';
```

Everybody who had access and is still a member has it again. Someone who joined meanwhile gets access under
[Manage members and model access](#manage-members-and-model-access). The audit log records the two requests as
`workspace.model.update` and `workspace.model.remove`.

### Rename a model

Everybody who can change a model can rename it, with **Rename** beside its name on Home in the Workspace. The name is a
statement in the model ([PD-27](decisions.md#pd-27)), so there is no request of its own for it. The new name goes
through the draft and the review like any other change, and the list of models shows it after it has been published.
The model's identifier stays the same.

### Limits of a model

| Limit | Value |
| --- | --- |
| Size of a model that is added | 32 MiB as TriG |
| Statements in a model | 500,000 |
| Time for one run of the codec | 45 seconds |
| Memory for one run of the codec | 1,024 MB, or what `linked-archi.models.codec-memory` says, 256 or more |
| Runs of the codec at the same time | 2. A third one waits for 10 seconds, and is then refused with 503 |
| Models that are added at the same time | 1 |

The codec runs each time a model is added, changed or merged, when it is exported as Turtle, and when a metamodel set is
published or checked. The time is the limit that a growing model reaches first. In a Linux container on a laptop, the
check of a model of 51,000 statements took 4 seconds, and one of 204,000 statements took 28 seconds, with two of them
running at once. A model that needs more time or more memory is refused with 422 `model_too_large`, and the message says
which of the two it was.

The memory limit is for the objects that the codec holds, and it keeps a large model from taking the memory of the whole
computer. A run on the model of 204,000 statements took 1 GB in all. Leave room for two such runs beside the service. A
reverse proxy has to wait for the answer: give it 120 seconds for this request and for the requests of the
[Editing API](../contracts/openapi-editing.json). It also has to let the request through, which has up to 48 MiB. nginx
waits for 60 seconds and takes 1 MB unless `proxy_read_timeout` and `client_max_body_size` say otherwise.

## Import a canonical model

An operator imports a model on the server for an installation without the codec in its settings, for a model as Turtle,
and to place a model in a store before anyone signs in. In the other cases, an administrator
[adds the model](#add-a-model-to-a-workspace) in the Workspace.

Build the codec from the platform checkout with Node.js 22 or later. Keep its `node_modules` beside `dist`
when placing it on the operator or hosted service machine. The package lock pins `@linked.archi/kernel@0.1.17`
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
The codec uses those files together with the bundled base and records a digest that identifies the bundle:
its identifier, its index and its documents. `expectedBundleSha256` can enforce a previously recorded pin at
import. Give each new asset set a new bundle ID and retain the prior index and document bytes for stored
versions that use them.

### Take a newer kernel

The bundled assets are those of the kernel the codec is installed with, identified by the SHA-256 of the list
of their files. A kernel release that changes one of those files gives them another digest. The codec holds
the digests of the kernel releases in order and refuses to run on assets that are none of them.

- **A version pinned to earlier bundled assets is read with the installed ones.** That holds for an export,
  a comparison, a merge and the validation of a change. No stored version is rewritten, and none is made
  that nobody asked for: the version's manifest keeps the pin it has.
- **The next version pins the installed assets.** A pin on `la-gram-bundled` records what validated the
  version. A change validated after the upgrade is published with the installed digest, and a review that
  was validated before it is published with the earlier one.
- **A bundle of its own keeps its pin.** The pin covers the bundle alone, so a published set and a supplied
  extension are the same bundle beside the newer kernel, and are loaded again through it when a version on
  them is read. A version on a bundle carries the digest of the bundled assets that validated it as
  `bundledAssetsSha256`.
- **The audit says when the assets moved.** The record of a publication whose version is on other bundled
  assets than the version before it names both, as `bundledAssetsSha256` and
  `previousBundledAssetsSha256`.
- **A merge with conflicts may have to start again.** A newer kernel can find other conflicts between the same
  versions than a review from before the upgrade shows. The platform then refuses the choices with the reason,
  and a new preview of the merge shows the conflicts as they are now.
- **An installation does not read a version of a later one.** A version pinned to bundled assets of a
  later kernel than the installed one is refused with the reason. If the newer kernel has other bundled
  assets, going back to the release before means [restoring](#back-up-and-restore) the backup made before
  the upgrade, as soon as the first version is published on that kernel. The digest beside a bundle's pin
  is a record and is not checked when the version is read.
- **The Workspace page names the earlier digests.** Where the page's assets are those the codec has
  installed, the page gives Workspace the earlier digests the codec reads with them, and Workspace opens
  a version pinned to one of them on the page's assets.
- **An administrator checks the published sets.** A newer kernel may not load a set an earlier one
  loaded, and a version pinned to such a set fails when it is read. The
  [check](#check-a-set-with-the-installed-kernel) says which sets load before anyone reads one. Run it
  right after the upgrade: until a change is published on the newer kernel, the release before can be
  installed again as it was.

The codec and the Workspace archive of one release are built on the same kernel. Make a
[backup](#back-up-and-restore) before the upgrade, as before any other.

Qualify the change from the installed kernel to a later release, on Git and RDF4J. The run stores models,
a published set, a model on that set and an open review with the checkout's codec. It then serves the same
registry and stores with a codec built from the same sources on the later kernel, and checks the stored
set, the stored history, changes, merges in both directions, the audit and the refusal by the earlier codec.

```sh
make qualify-kernel-upgrade NEXT_KERNEL=<later kernel version> STUDIO_ENGINE=/path/to/metamodel-engine/index.cjs
```

Run the hosted canonical qualification against Git and RDF4J with the released la-gram Git CLI and Studio engine.

```sh
make qualify-canonical-models \
  LA_GRAM_GIT_CLI=/path/to/node_modules/@linked.archi/la-gram-git/dist/la-gram-git.js \
  STUDIO_ENGINE=/path/to/node_modules/@linked.archi/metamodel-engine/index.cjs
```

## Publish a metamodel set for a workspace

A workspace administrator publishes the documents of a metamodel set that an authoring tool generated:
an extension of a bundled metamodel, with its manifest, ontology, shapes, taxonomy and notation. The
platform stores the set, answers each document at its IRI, and keeps the set as a sealed bundle that a
model version can pin, like a bundle an operator [supplies](#supply-a-studio-extension). Publishing a set
changes no model.

In Workspace, the administrator does this under **Administration → Metamodel sets**. The section lists
the workspace's sets. It reads the chosen Turtle files as the kernel reads a metamodel loaded from files,
shows the metamodels they declare and the address each document is answered at, and sends them once the
administrator has confirmed that anyone may read them. Each document goes under the IRI the kernel names
it by, the IRI of the file's ontology header: for a generated manifest that is the manifest's namespace.
The requests below are the ones it makes.

Give the installation its public address, beside the codec and the bundle directory of the
[model stores](#bind-published-models-to-workspaces):

```yaml
linked-archi:
  web:
    public-origin: https://platform.example.org
```

The value is a scheme and a host, with a port where one is needed, and no path. The sets of a workspace
are under `<public origin>/meta/<tenant>/<workspace>/`, and every document of one set is under one
address of this form:

```text
https://platform.example.org/meta/example/architecture/<extension>/<version>/<document>
```

`<extension>` is 1 to 63 lower-case letters, digits and hyphens. `<version>` and `<document>` are
letters, digits, dots, underscores and hyphens. The author generates the set with that address as its
base, for example `https://platform.example.org/meta/example/architecture/operations/1.0.0/`, which
makes its ontology `…/operations/1.0.0/onto#`. `<version>` is the extension's language version: the
[revisions](#publish-a-revision-of-a-set) of one extension share its address.

`GET …/workspaces/{workspaceId}/asset-bundles` lists the workspace's sets for any of its members, with
the workspace's `namespace` and with `publish`, which says whether the account can publish there. A
model's `editing-access` response says the same as `assetBundles.publish`, and says as
`assetBundles.adopt` whether the account can [put that model on a set](#put-a-model-on-a-published-set).
An administrator publishes a set with the session CSRF header:

```http
POST /api/v1/tenants/example/workspaces/architecture/asset-bundles

{"public": true, "documents": [
  {"iri": "https://platform.example.org/meta/example/architecture/operations/1.0.0/onto#",
   "name": "service-operations-onto.ttl", "content": "@prefix owl: …"},
  {"iri": "https://platform.example.org/meta/example/architecture/operations/1.0.0/metamodel#ServiceOperations",
   "name": "service-operations-metamodel.ttl", "content": "@prefix arch: …"}]}
```

Each document has the IRI the kernel asks for it at, the file name its tool gave it and its Turtle.
A document is found by its address, the IRI without its fragment: `…/metamodel#` and
`…/metamodel#ServiceOperations` name the same document. The set's identifier covers the IRI as it was
sent, so the same files under another spelling are another set.
`"public": true` states that the documents will be answered to anyone who has their address; a request
without it is refused with HTTP 400. Before anything is stored, the platform loads the set through the
kernel, with the bundled assets and without the network:

- every document is Turtle, and a metamodel it describes is under the document's own address;
- the set has a metamodel manifest, and at most 16;
- each document a manifest names is in the set or among the bundled assets;
- a manifest of the set names every other document of the set.

A set that fails one of these, or the limits below, is refused with HTTP 422 `invalid_asset_bundle` and
the reason. The answer to a stored set is HTTP 201 with its record:

| Field | Holds |
| --- | --- |
| `id` | The bundle identifier: the SHA-256 of the set's entries, each as IRI, file name and SHA-256 |
| `sha256` | The pin a model version carries for the bundle, as the codec computes it |
| `namespace` | The address every document of the set is under |
| `revision` | The set's number among the revisions published under its address, from 1 |
| `documents` | The entries of the bundle's index: `iri`, `path` and `sha256` |
| `metamodels` | The `iri`, `name` and language `version` of each metamodel the kernel loaded from the set |
| `publishedAt` | When the set was stored |

- A set has 1 to 64 documents of at most 4 MiB each and 8 MiB together. A file name ends in `.ttl`, has
  no folder, and is used once in a set whatever its letter case.
- The same set is the same bundle: sending it again answers HTTP 200 with the stored record.
- A published set is not changed and not removed. Another set under its address is its
  [next revision](#publish-a-revision-of-a-set).
- One set is published or [checked](#check-a-set-with-the-installed-kernel) at a time. Another request
  in that time is refused with HTTP 503 and can be sent again.

Each publication is recorded as a `workspace.asset-bundle.publish` audit event with the bundle, its pin,
its address, its revision and the digest of the bundled assets the kernel loaded it beside, in the same
transaction. To store a model on a published set, name the set's `id` as
`bundleId` and its `sha256` as `expectedBundleSha256` in the [import](#import-a-canonical-model)
configuration, with the hosted service's bundle directory as `bundleDirectory`. A model that is stored
already takes a set [by a change](#put-a-model-on-a-published-set).

### Publish a revision of a set

A set published under an address that has a set already is the next revision of that set: the revisions
of an address are numbered from 1 in the order they were published, and the list gives them in that
order. A revision may change labels, forms and notation, and add types, fields, viewpoints and concepts. It
keeps what the revision before it defines:

- the same metamodels, with the same language versions;
- every type, field, viewpoint and concept, as the same kind of term: each IRI under the address that a
  document types as a class, a property, a viewpoint or a SKOS concept (of a taxonomy or a viewpoint
  catalogue), or that a form names as a field's path;
- each version IRI on the bytes it names. A document declares its version IRI under its own address, as
  `<document address>/<version>`, and a changed document declares a new one.

A set that removes or renames a term, changes a language version, or changes a document under a version
IRI published before, is refused with HTTP 422 `invalid_asset_bundle` and the reason. Such a change is
another language version of the extension: publish it under another `<version>`. A set sent while
another set is stored under its address is refused with HTTP 503, and can be sent again.

Publishing a revision changes no model: a version keeps the revision it pins until a change
[moves it](#move-a-model-to-another-revision).

### Check a set with the installed kernel

A set is loaded through the kernel when it is published, and again each time a version pinned to it is
read. After the installation [takes a newer kernel](#take-a-newer-kernel), an administrator checks that
the kernel still loads each set. In Workspace, **Check with this platform's kernel** under
**Administration → Metamodel sets** checks the listed sets one after the other and shows which load.
The requests below are the ones it makes.

```http
POST /api/v1/tenants/example/workspaces/architecture/asset-bundles/{id}/check
```

The request has no body and carries the session CSRF header. The platform loads the set as the database
keeps it through the installed kernel, beside the kernel's bundled assets, as it does to read a version
pinned to the set, and answers HTTP 200:

| Field | Holds |
| --- | --- |
| `id` | The set's identifier |
| `loads` | `true` when the kernel loads every metamodel the set describes and computes the pin the set was stored with |
| `reason` | Why the set does not load: the kernel's reason, or that it computes another pin, which no version on the set can be read with. Absent when the set loads |
| `bundledAssetsSha256` | The digest of the bundled assets of the installed kernel, which the set was loaded beside |

- An administrator of the workspace checks its sets on an installation that has the codec: the list
  says so as `check`. Another member gets HTTP 403, and a set of another workspace HTTP 404.
- The check stores nothing and changes nothing, and writes no audit record. A set that does not load
  stays as it was stored, and so does every version pinned to it.
- One set is checked at a time, and not while a set is being published: a request in that time is
  refused with HTTP 503 and can be sent again.

### Read a published document

`GET /meta/<tenant>/<workspace>/<extension>/<version>/<document>` is the document's IRI without its
fragment. It answers the stored Turtle to anyone, without a session and to a page of any origin
(`Access-Control-Allow-Origin: *`), which is how a modelling tool loads the metamodel a model declares.
The answer carries the document's SHA-256 as its `ETag` and `Cache-Control: no-cache`, so a reader that
sends the tag in `If-None-Match` gets HTTP 304. `HEAD` answers the headers alone. A request that accepts
no `text/turtle` gets HTTP 406, and an address without a published document HTTP 404.

The address answers the latest revision of its set. A document's version IRI without its fragment,
`/meta/<tenant>/<workspace>/<extension>/<version>/<document>/<document version>`, answers the bytes
published under it in the same way, whichever revision is the latest: the version a model was made on,
and a later document's `owl:priorVersion`, stay readable. A document that declares no version IRI, such
as a generated taxonomy, is answered at its address alone. Nothing else under `/meta/` is open. A proxy
in front of the application passes `/meta/` to it on the public origin.

### Put a model on a published set

A model takes one of its workspace's sets by a change set that names the set. Nothing else changes
which metamodels a model declares: publishing a set changes no model, and a change set that names no set
keeps the declarations of the version it changes.

In Workspace, an administrator finds **Adopt** beside each set under **Administration → Metamodel
sets**, while the open model is on the bundled assets. It opens the current version of the branch as a
draft on the set, with the set's metamodels declared. The draft is submitted under **Review changes** like
any other, and discarding it ends the adoption. The requests below are the ones Workspace makes. The
platform takes them from any account that drafts and writes every graph of the model.

A member reads a set of the workspace before any version pins it:

| Request | Answers |
| --- | --- |
| `GET …/workspaces/{workspaceId}/asset-bundles/{id}` | The set's index as stored, as `application/json` |
| `GET …/workspaces/{workspaceId}/asset-bundles/{id}/documents/{sha256}` | The document the index lists with that SHA-256, as `text/turtle` |

Both answer any member of the workspace. Anyone else, another workspace's set and a document the set
does not list get HTTP 404. The tool computes the pin from what it read, as it does for the
[bundle of a version](#bind-published-models-to-workspaces), and opens the model on the set only when
that is the pin the workspace's list gives.

The change set carries the set's `id` and `sha256` as `assetBundle`:

```http
POST /api/v1/tenants/example/models/shop/branches/main/change-sets

{"baseVersion": "version-initial", "origin": "workspace",
 "removed": {"trig": "", "sha256": "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"},
 "added": {"trig": "<https://models.example.org/shop/graph/model> { … }", "sha256": "…"},
 "assetBundle": {"id": "<the set's id>", "sha256": "<the set's sha256>"}}
```

- The set is one the model's own workspace published, named with the pin the platform recorded for it.
  Any other is refused with HTTP 422 `invalid_change_set`.
- The candidate declares the metamodels the base version declares and every metamodel of the set, and
  no other. It is validated against the set, so the same change may use the set's types and fields. A
  candidate that declares anything else is refused with HTTP 422 `validation_failed` and the reason.
- The base version is on the bundled assets, and a model takes a set once. The set the version is on
  already is refused with HTTP 409 `already_integrated`, and another set with HTTP 422
  `invalid_change_set`. A version on a set names another revision of it instead, to
  [move](#move-a-model-to-another-revision).
- A set decides how every graph of the model is read and checked, so whoever submits or publishes an
  adoption writes every graph. An account that writes some of them is refused with HTTP 403
  `forbidden_graph`.

The review carries the set as `assetBundle`, and the workspace's review policy applies to it as to any
change. The version published from it pins the set, and so does every later version of the branch until
one moves to another revision: the set's shapes hold for the changes that follow. The submission, the publication and a publication the
service [recovers](#recover-interrupted-review-publications) are recorded in the audit log with the set
as `assetBundle` in their details. The record of the publication also names the bundled assets that
validated the version, as `bundledAssetsSha256`.

A branch that adopted a set merges a branch from before the adoption. A branch whose source is on a set
it has not adopted is refused with HTTP 409 `merge_conflict`: the set is adopted on that branch first.
A reviewer's tool has the published version's metamodels loaded, so it shows the terms of the set by
their IRIs until the adoption is published.

### Move a model to another revision

A version on a set moves to another revision of the same set, later or earlier, by a change set that
names that revision as `assetBundle`, as an adoption names a set. Only the pin changes: the change may
be empty, the candidate declares what the base version declares, and no statement is rewritten for the
move. It is validated against the revision it names, and reviewed, published and recorded in the audit
log as an adoption is, by an account that writes every graph.

A version uses the terms of the revision it pins and no later one's. A statement that names an IRI under
the address of one of the set's documents, which none of the revision's documents names, blocks the
change with a finding that gives the IRI. So a model moves back to an earlier revision once it no longer
uses what the later one added, and the change that stops using it may be the move itself.

A branch merges a branch on an earlier revision of its set, and the merge keeps the target's revision. A
source on a later revision than the target's is refused with HTTP 409 `merge_conflict`: the target moves
to that revision first.

A version on a set is [delivered to Git](#connect-a-hosted-git-repository) like any other:
`linked-archi-version.json` pins the set, and the model file declares the set's metamodels. The platform
writes a model with its set loaded, so names in the set's namespaces have the prefixes the set declares.
A tool that opens the file reads the set at the addresses of its documents, as
[anyone can](#read-a-published-document), and writes the same file. A commit submitted from the working
ref is validated against the set the branch's version pins, and the version published from it keeps the
pin. A tool without the set writes those names in full. The released `la-gram-git` has the bundled
metamodels alone: its `check` validates such a file without the set, says so, and reports the file as not
written by la-gram.

### Where the sets are kept

The database is the record of a published set: its documents by SHA-256, the bytes of its index, its
entries and the version IRIs its documents declare. The database backup covers them. A set published
before the platform had revisions is revision 1 of its address, and answers at its version IRIs once its
next revision is published. The bundle directory holds a copy for the codec, the index
`<id>.json` and the documents in a folder `<id>/`. The service writes the copy when a set is published,
and writes it again when a version's `asset-bundle` requests or a codec run find that the directory lacks
a file of it. A new or emptied bundle directory needs no restore.

A file that differs from the record is neither sent nor replaced: the codec and the `asset-bundle`
requests refuse the bundle as they refuse any sealed bundle that differs from its index. Remove the file,
or the bundle's folder and index, and the next read writes the stored bytes. The import tool reads the
directory alone, so import a model on a published set while the directory has its copy. An operator's own
bundle takes a name that is not 64 lower-case hexadecimal digits.

`make qualify-canonical-models` publishes a set generated by the released Studio engine and checks who
may publish and list, each refusal, the stored record and its audit event, a later revision and the
revisions refused for a renamed field, another language version and a document changed under its version
IRI, the open documents at their addresses and version IRIs, a model stored on the set in Git and RDF4J,
and the directory written again from the database. It then puts a model on a published set in Git and
RDF4J: who reads a set and who adopts, each refusal, the reviewed and published version with its pin,
the set's shapes on the changes that follow, merges in both directions, the audit records and a recovered
publication. Last, the model moves to the later revision and back, with the field only the later
revision defines, and merges between branches on either revision.

## Enable hosted editing

Configure the same model codec used for import and export. Hosted bindings are read-only by default.
A workspace administrator [turns editing on](#turn-editing-on-or-remove-a-model) with a request, which gives every
member the access that the role allows. An operator can do it in the database instead, for example to give access to
some of the members only. Assign explicit graph grants to the members who should use the model first. For
example, grant an existing editor read access to all four roles and write access to the three roles they
maintain. The member's workspace role still determines permitted operations.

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
`manageMembers` reports whether the account [manages the members](#manage-members-and-model-access), and
`manageServicePrincipals` whether it [gives programs keys](#give-a-program-a-key).
`reportDefinitions` is present for an account that reads the model's
[report definitions](#keep-and-share-report-definitions), and `searches` for one that reads its
[searches](#keep-and-share-searches).
Read `GET /api/v1/tenants/{tenantId}/workspaces/{workspaceId}`. An administrator updates it with
`PATCH`, the session CSRF header, and, for example,
`{"expectedReviewPolicy":"four-eyes","reviewPolicy":"optional"}`. A stale policy returns HTTP 409.
Every model in that workspace follows the setting. The policy and publication mode are recorded in
successful publication audit events, including recovered outcomes.

Publication uses the exact candidate digest and reviewed branch head. A stale head is reported as a
conflict. A repeated successful publication returns the same immutable version.

Clients may submit and remove model provenance quads within their grants. Those quads remain RDF claims
made by the submitting client. The reviewer, author and audit actor come from the verified OIDC session, or
from the service principal of a [key](#give-a-program-a-key).
The audit log is stored separately in PostgreSQL and includes the actor, model and applicable branch,
review and version IDs. It records an attempt before a backend mutation and appends its outcome. A repeat
publication has its own `repeated` outcome.

```sh
make qualify-hosted-editing \
  LA_GRAM_GIT_CLI=/path/to/node_modules/@linked.archi/la-gram-git/dist/la-gram-git.js \
  STUDIO_ENGINE=/path/to/node_modules/@linked.archi/metamodel-engine/index.cjs
```

### Read a branch's History

`GET /api/v1/tenants/{tenantId}/models/{modelId}/branches/{branchId}/versions` lists the branch's versions,
newest first, with the concepts each one added, changed and removed ([PD-24](decisions.md#pd-24)). Every
account that reads the model can read it, and the model's editing-access answer reports `history: true`. The
model codec records a version's changes when it validates the change, so reading History runs no codec.

- Without parameters, each entry gives the number of concepts added, changed and removed in `counts`. A version
  whose changes were not recorded, for example one published before the platform recorded them, has
  `recorded: false` instead, and the answer's `unrecorded` is true when the page passed such a version.
- `element=<IRI>` lists only the versions that changed that element or a relationship with an end at it, each
  with those `changes`, back to the version that added the element.
- `limit` sets the number of versions on a page: 20 by default, at most 100. To read the next page, pass the
  answer's `next` as `before`. One request reads at most 500 versions, so a page can be shorter than `limit`
  and still have a `next`.

An entry gives who published the version and when, and from its review the author, the origin, the message and
when the change was proposed. A change with a line in a graph that the account does not read is left out, and
so is a version left with no change to show. An entry names its review in `review` only for an account that
may open the review: its author, and a curator or administrator who reads every graph.

### Manage members and model access

A workspace administrator manages the workspace's members without an operator: in Workspace under
**Administration → Members and access**, or through the members requests of the
[Editing API](../contracts/openapi-editing.json). The model's `editing-access` response reports
`manageMembers` to the accounts that can.

`GET …/workspaces/{workspaceId}/members` returns every member with the issuer and subject, the
workspace role and one grant for each model the member has a grant on. It also lists the workspace's
models with `editingEnabled` and `requireGraphGrants`, so that the effect of a missing grant can be
read from the response: a member without a grant reads all graphs of a model that does not require
grants, and cannot open one that does. A grant with no read roles denies the model in either case.

The response carries a `revision`, also sent as the entity tag. Each change sends it in `If-Match`,
with the session CSRF header:

```http
PUT /api/v1/tenants/example/workspaces/architecture/members/oidc-…
If-Match: "<revision>"

{"role": "curator", "grants": [{"modelId": "shop",
  "readRoles": ["model", "semantic", "views", "provenance"],
  "writeRoles": ["model", "semantic", "views"]}]}
```

`POST` takes the same body with `subject`, the subject the identity provider issues for the account.
The new member has the administrator's issuer and needs no earlier sign-in. `PUT` replaces the role
and all of the member's grants on the workspace's models together. `DELETE` removes the membership
and those grants. Each change answers with the list as it is afterwards.

A change against an earlier revision is refused with HTTP 412 and changes nothing; a change without
`If-Match` with HTTP 428. A workspace keeps at least one administrator: removing or demoting the last
one is refused with HTTP 409. A change waits for a write in progress on the workspace's models and
applies to the member's next request. Each change and its member, previous role, new role and grants are
recorded as a `workspace.member.add`, `workspace.member.update` or `workspace.member.remove` audit
event in the same transaction.

#### Invite by e-mail address

An administrator can invite an address instead of naming a subject. `POST …/members/invitations` takes
`email` with the role and grants, sent with `If-Match` and the CSRF header like the other changes. It
answers HTTP 201 with the list and, this once, the invitation's token:

```http
POST /api/v1/tenants/example/workspaces/architecture/members/invitations
If-Match: "<revision>"

{"email": "ada@example.org", "role": "editor", "grants": [{"modelId": "shop",
  "readRoles": ["model", "semantic", "views", "provenance"],
  "writeRoles": ["model", "semantic", "views", "provenance"]}]}
```

The administrator sends the link `/invitations/{token}` on the application's origin. Workspace shows it
ready to copy. The platform sends no e-mail and keeps only the token's SHA-256. An invitation is valid
once, for seven days. `DELETE …/members/invitations/{invitationId}` revokes it. The list's `invitations`
holds the pending ones. An address has at most one; an address a member signs in with is refused with
HTTP 409.

The link opens without a session and leads to the identity provider's sign-in, then to a page that names
the workspace and the role, with *Accept the invitation*. Accepting makes the signed-in account a member
when the provider reports the invited address as verified for it, ignoring letter case. The member gets
the invitation's role and its grants on the models still bound to the workspace. Where the platform serves
Workspace, the member lands there on the first model it can open; otherwise, or when no model is open to
it yet, the page confirms the membership. An account with another address, or with an address the
provider has not verified, is refused, and the page names neither the workspace nor the role. That browser
stays signed in with the refused account and the details of its sign-in, so the page asks the invitee to
open the link in a new private window and sign in there. The platform serves these pages without script,
under a policy that allows its own stylesheet and form only. An account that is already a member is told
so, and the invitation stays pending until revoked.

At each sign-in of a member, the platform records the address the provider verified, or none, the name that
the provider gave, and the time. The list shows them as `email`, `name` and `lastSignInAt`; a sign-in does not
change the list's revision. Removing a member from its last workspace clears the address and the time, and an
account that belongs to no workspace is not recorded. [The name stays](#names-and-personal-settings).
Invitations are recorded as `workspace.invitation.create`, `workspace.invitation.revoke` and
`workspace.invitation.accept` audit events, which name the invitation and not its address.

An operator enables editing on an [imported model](#import-a-canonical-model), requires grants on it and binds it to a
workspace. A model that an administrator [adds](#add-a-model-to-a-workspace) needs none of that.

### Names and personal settings

Members see each other by name: a review, a version in History, a shared report definition and a shared search carry
the name of their author as `authorName` ([PD-31](decisions.md#pd-31)). Only administrators see addresses.

The name comes from the identity provider's claim `name` at each sign-in. An account can choose another name,
which then goes first. A name has 1 to 80 characters on one line, with a letter or a digit in it, and no `@`. The
platform does not take a name from the provider that breaks this rule. Some providers give the address as the name,
and members must not see each other's address. An account without a name is known by its `authorId` only.

`GET /api/v1/tenants/{tenantId}/account` answers with the account's own name and settings. No request reads or
changes those of another account. `PATCH` changes the fields that it names. It sends the `revision` of the answer in
`If-Match`, with the session CSRF header:

```http
PATCH /api/v1/tenants/example/account
If-Match: "<revision>"

{"chosenName": "Ada Example", "settings": {"firstModel": "shop", "formats": "en-GB"}}
```

| Field | What it is |
|---|---|
| `chosenName` | The name that other members see in place of the provider's. It is the same in every tenant of the installation |
| `settings.firstModel` | The model that `/workspace/` opens when its address names none. It has to be a model that the account can open. If the account loses its access to the model later, `/workspace/` opens the installation's model again |
| `settings.formats` | A language tag, such as `en-GB`, for the way in which a page writes dates and numbers |

A field with the value `null` is cleared: the provider's name is then shown again, and the installation or the
browser decides the setting. A setting that the platform does not know is refused with HTTP 400, and a change against
an earlier revision with HTTP 412. An account that belongs to no workspace of the tenant gets HTTP 404. A service
principal has a name that its administrators give it and no settings, so a key gets HTTP 403. The audit log records
nothing of this, because it changes nobody's access.

**When a member is removed.** The platform deletes the [searches](#keep-and-share-searches) and the
[report definitions](#keep-and-share-report-definitions) that the member kept for the models of that workspace and did
not share. Once an account belongs to no workspace, the platform deletes its address and the time of its last sign-in.
It deletes the settings for a tenant once the account belongs to no workspace of that tenant. The name stays, because
the reviews and versions that the account wrote still show it. An operator can delete it with SQL. `actorId` is the
account's `authorId` in those reviews:

```sql
UPDATE principals SET provider_name = NULL, chosen_name = NULL WHERE actor_id = '<actorId>';
```

Do this after the account was removed from its last workspace. A member's next sign-in brings the provider's name
back. The name is in the database alone, not in a model or its Git repository, and also in the backups that you made
before.

### Give a program a key

A program, such as a scheduled import or an agent, acts in a workspace as a service principal: an identity of
that workspace with a role and model grants, as a member has, and keys that the workspace's administrators
issue ([PD-23](decisions.md#pd-23)). The administrators manage them in Workspace under **Administration →
Service principals**, or through the service-principal requests of the
[Editing API](../contracts/openapi-editing.json). The model's `editing-access` response reports
`manageServicePrincipals` to the accounts that can.

`GET …/workspaces/{workspaceId}/service-principals` lists the workspace's models, as the member list does,
and its service principals in name order. Each has its `id`, `name`, `role`, `grants`, `createdAt`,
`createdBy`, and `actorId`, the author id its changes carry. Each also lists its keys that are not revoked,
with `id`, `hint`, `createdAt`, `createdBy`, `expiresAt` and, once used, `lastUsedAt`. The hint is the
key's last four characters, shown as `lask_…AbCd`; the list never holds a key or its hash. The list carries
a `revision`, also sent as the entity tag, and each change sends it in `If-Match` with the session CSRF
header:

```http
POST /api/v1/tenants/example/workspaces/architecture/service-principals
If-Match: "<revision>"

{"name": "Nightly import", "role": "editor", "keyLifetimeDays": 90,
  "grants": [{"modelId": "shop",
    "readRoles": ["model", "semantic", "views", "provenance"],
    "writeRoles": ["model", "semantic", "views"]}]}
```

The role is `viewer`, `analyst` or `editor`; a program never reviews, publishes or administers. A name has
1 to 120 characters, no surrounding space and no control character, and is used once among the workspace's
service principals, whatever its letter case. A second one is refused with HTTP 409
`service_principal_exists`. The answer is HTTP 201 with the list and, this once, the new key under
`created`, with `servicePrincipalId`, `keyId`, `key` and `expiresAt`, sent with `Cache-Control: no-store`.
The platform keeps the key's SHA-256 and its hint only: a lost key is revoked and replaced.

- `PUT …/service-principals/{servicePrincipalId}` replaces the name, role and grants together. A key's
  lifetime is not among them: it is chosen when the key is issued.
- `POST …/service-principals/{servicePrincipalId}/keys` issues another key, for `{"lifetimeDays": 30}`,
  `90` or `365`, or for 90 days without a body. Every key expires.
- `DELETE …/service-principals/{servicePrincipalId}/keys/{keyId}` revokes a key. An expired key stays in
  the list until it is revoked.
- `DELETE …/service-principals/{servicePrincipalId}` removes the service principal: it revokes its keys and
  removes its membership and grants. Its record stays, so that the audit trail still names it.

A service principal has at most two keys in force, neither revoked nor expired, and a third is refused with
HTTP 409 `key_limit`. To rotate a key, issue a second one, move the program to it, and revoke the first
once its `lastUsedAt` no longer changes. A key's last use is recorded to the minute; it does not change the
list's revision.

A change against an earlier revision is refused with HTTP 412 and changes nothing; a change without
`If-Match` with HTTP 428. An account that is not an administrator of the workspace gets HTTP 403. A change
waits for a write in progress on the workspace's models and applies from the key's next request: a request
already authenticated completes as it began. Each change is recorded in the same transaction as a
`workspace.service-principal.create`, `.update` or `.remove`, or a `workspace.service-key.issue` or
`.revoke` audit event. The events name the service principal with its role and grants, and the key with its
expiry, by their ids; none holds a key or its hash. Service principals are not in the member list, and the
member requests do not reach them.

#### Send a key

The program sends the key in the `Authorization` header of each request, with no cookie and no CSRF token:

```sh
curl -H "Authorization: Bearer $LINKED_ARCHI_KEY" \
  https://platform.example.org/api/v1/tenants/example/workspaces/architecture/models
```

A key is accepted on the routes under `/api/v1/tenants/{tenantId}` of its own tenant. With it, the program
does what a member with the service principal's role and grants does, except:

- It reads only the models it has a grant on, also a model that requires no grants. A model bound to the
  workspace later is not open to it until it is granted.
- Its change sets are proposals for a curator. Publishing with `mode: "direct"` is refused with HTTP 403
  `review_policy`, also where the review policy is `optional`, and `editing-access` reports `directSave`
  as false.
- It never administers, whatever its role. The workspace's settings, members, invitations, service
  principals and keys answer it with HTTP 403.
- It shares [report definitions](#keep-and-share-report-definitions) with its role, and keeps none of its own. A
  request to keep one answers it with HTTP 403.
- It lists the shared [searches](#keep-and-share-searches) of a model, and it keeps, changes and marks none. Those
  requests answer it with HTTP 403.
- What it writes carries the service principal's `actorId`, `svc-` and a digest, where a person's is
  `oidc-` and a digest. Its reviews also carry the service principal's name as `authorName`, also after the
  service principal is removed. Its audit events name
  the service principal as the actor, and the key by its id in their `details`.

A key that is unknown, revoked or expired, or whose service principal was removed, is refused with HTTP 401
and `WWW-Authenticate: Bearer error="invalid_token"`, also when the request carries a valid session cookie.
A key is read from the header only: a key in the address or a form is ignored, and the request is
unauthenticated. On any other route under `/api/`, such as `/api/v1/session`, a key gets HTTP 403 with
`error="insufficient_scope"`; outside `/api/`, the header is not read. A request that names another
tenant's or workspace's resources gets HTTP 404, as for identifiers that do not exist.

### Keep and share report definitions

An account keeps report definitions for a model, and shares them with everybody who reads that model
([PD-33](decisions.md#pd-33)). A definition is a name, the SHA-256 digest of the metamodel asset set it was made with,
and a JSON object with the `kind` of report and its settings. The platform keeps the object as it is and stores no
result: a run is reproducible from the definition, the version and the asset pin. The requests are in the [Editing
API](../contracts/openapi-editing.json). The Workspace shares definitions with them under **Reports → Shared reports**.
Its pages do not keep an account's own definitions with them yet.

| Account | May |
|---|---|
| Reads all four graphs of the model | list the shared definitions |
| Also a member, whatever the role | keep definitions of its own |
| Also an analyst, editor, curator or administrator of the workspace | add a shared definition and share one of its own, and remove a definition that it shared or stop its sharing |
| Also a curator or administrator | remove any shared definition, or stop its sharing |

The model's `editing-access` response says the last three as `reportDefinitions.keep`, `reportDefinitions.add` and
`reportDefinitions.manage`. It has no `reportDefinitions` for an account limited to some of the model's graphs, which
gets HTTP 403 from these requests. A member who becomes a viewer keeps the definitions of their own, and no longer
removes the definitions that they shared or stops their sharing. A curator or an administrator still can. A [service
principal](#give-a-program-a-key) shares with the role of its key and keeps no definitions of its own.

`GET …/models/{modelId}/report-definitions` returns the shared definitions as `definitions` and the account's own as
`own`, each in name order. No other account reads a definition that its author did not share, an administrator neither.
A request that names such a definition gets HTTP 404, as for a definition that does not exist. Each definition lists its
`id`, `name`, `assets`, `definition`, `createdAt`, an opaque `authorId`, the author's name as `authorName` and `own`,
which is true if the account is the author.

The list has a `revision`, which is also sent as the entity tag. It is the revision of the list as the account sees it,
so it stays the same when another account keeps a definition for itself. Each change sends the revision in `If-Match`,
with the session CSRF header, and answers with the list as it is afterwards:

```http
POST /api/v1/tenants/example/models/shop/report-definitions
If-Match: "<revision>"

{"name": "Elements in no view", "assets": "<sha256>", "shared": false,
  "definition": {"kind": "question", "iri": "https://example.org/questions#unviewed",
    "bindings": {}, "tableOnly": false}}
```

`POST` adds a definition and answers HTTP 201 with the new definition's id as `created`. Everybody who reads the model
reads the definition, unless the request says `"shared": false`: then the definition is the account's own.
`PUT …/report-definitions/{id}/shared` shares one of the account's own definitions, and
`DELETE …/report-definitions/{id}/shared` stops the sharing, so the definition is its author's own again. The definition
keeps its `id` both times. Either request answers HTTP 200 also when the definition is as asked already.
`DELETE …/report-definitions/{id}` removes a definition. A definition is not changed in place: to change one, remove it
and add the settings again.

- A name has 1 to 120 characters, no surrounding space and no control character. A name is used once among the shared
  definitions of a model, and once among an account's own, whatever its letter case. A second one is refused with HTTP
  409 `report_definition_exists`.
- A definition is an object of text, whole numbers, truth values and nested objects or arrays up to four levels, with a
  `kind` of lower-case letters, digits and hyphens, and at most 16 KiB.
- A model keeps at most 200 shared definitions, and an account at most 200 of its own for a model. One more is refused
  with HTTP 409 `report_definition_limit`.
- A definition whose sharing stops is its author's own again. So that request is refused with `report_definition_exists`
  if the author already has a definition of that name, and with `report_definition_limit` if the author has 200
  definitions. It is refused with HTTP 409 `author_not_member` if the author is no longer a member of the workspace, or
  is a service principal, because nobody would read the definition afterwards. Remove such a definition instead.
- A change against an earlier revision is refused with HTTP 412 and changes nothing. A change without `If-Match` is
  refused with HTTP 428.

Each change waits while the platform stores a change to the model, which can take some seconds.

The audit log records what changes for the other members, in the same transaction: `model.report-definition.add` for a
definition that is added as a shared one, `model.report-definition.share`, `model.report-definition.unshare` and
`model.report-definition.remove`. Each event has the definition's id and its name, and each but the first has the
author's id too. The log records nothing of an account's own definitions.

When a member is removed from a workspace, the platform deletes the definitions that the member kept as their own for
the models of that workspace. The definitions that the member shared stay, with the member's name. A [removed
model](#turn-editing-on-or-remove-a-model) keeps its definitions. Deleting the model's row in the database deletes them.

### Keep and share searches

An account keeps searches for a model, and shares them with everybody who reads that model
([PD-32](decisions.md#pd-32)). A search is a name, a description if it has one, and a JSON object with the `kind` of
search and its conditions. The platform keeps the object as it is and runs no search: the page that made the object
reads it. The requests are in the [Editing API](../contracts/openapi-editing.json). The pages of the Workspace do not
use them yet.

| Account | May |
|---|---|
| Reads all four graphs of the model | list the shared searches |
| Also a member, whatever the role | keep searches of its own, and mark the searches that it wants first |
| Also an analyst, editor, curator or administrator of the workspace | share a search of its own, and change, stop sharing or remove a search that it shared |
| Also a curator or administrator | change, stop sharing or remove any shared search |

The model's `editing-access` response says the last three as `searches.add`, `searches.share` and `searches.manage`. It
has no `searches` for an account limited to some of the model's graphs, which gets HTTP 403 from these requests. A
member who becomes a viewer no longer changes the searches that it shared. A curator or an administrator still can.

`GET …/models/{modelId}/searches` returns the shared searches and the account's own as `searches`, in name order. No
other account reads a search that its author did not share, an administrator neither. A request that names such a search
gets HTTP 404, as for a search that does not exist.

| Field | What it is |
|---|---|
| `id` | The identifier. It stays the same when the search changes, so an address that holds it stays valid |
| `revision` | The value that a change sends in `If-Match`. It changes with the name, the description, the definition and the sharing |
| `name`, `description` | The name, and a line about the search if it has one |
| `definition` | The JSON object |
| `shared` | True if everybody who reads the model sees the search, and false if only its author does |
| `own` | True if the account is the author |
| `authorId`, `authorName` | The author's opaque id, and the author's [name](#names-and-personal-settings) if there is one |
| `favourite`, `opensFirst` | The account's own marks |
| `createdAt`, `changedAt` | The time when the search was added, and the time of its last change |

`POST` adds a search. The search is the account's own, unless the request says `"shared": true`. The answer is HTTP 201
with the search, and its revision as the entity tag:

```http
POST /api/v1/tenants/example/models/shop/searches

{"name": "Applications without an owner", "description": "Looked at before each review",
  "definition": {"kind": "inventory", "version": 1, "types": ["https://example.org/metamodel#Application"]}}
```

`PATCH …/searches/{searchId}` changes the fields that it names and leaves the others as they are. It sends the search's
`revision` in `If-Match`:

```http
PATCH /api/v1/tenants/example/models/shop/searches/<searchId>
If-Match: "<revision>"

{"description": null, "shared": true}
```

A `description` with the value `null` is removed. The answer is HTTP 200 with the search as it is afterwards. It is HTTP
204 with no search when a curator or an administrator stops sharing another account's search, because only the author
sees that search from then on. `DELETE …/searches/{searchId}` removes a search. It sends `If-Match` as well, and answers
HTTP 204. Each of these requests has the session CSRF header.

- A name has 1 to 120 characters and a description 1 to 500, each on one line, with no surrounding space and no control
  character. A name is used once among the shared searches of a model, and once among an account's own, whatever its
  letter case. A second one is refused with HTTP 409 `search_exists`.
- A definition is an object of text, whole numbers, truth values and nested objects or arrays up to eight levels, with a
  `kind` of lower-case letters, digits and hyphens, and at most 16 KiB. The platform checks nothing else in it, so the
  definition in the example above only shows the form.
- An account keeps at most 200 searches of its own for a model, and a model at most 200 shared ones. One more is refused
  with HTTP 409 `search_limit`.
- A search whose sharing stops is its author's own again. So that request is refused with `search_exists` if the author
  already has a search of that name, and with `search_limit` if the author has 200 searches. It is refused with HTTP 409
  `author_not_member` if the author is no longer a member of the workspace, because nobody would read the search
  afterwards. Remove such a search instead.
- A change against an earlier revision is refused with HTTP 412 `search_changed` and changes nothing. The answer has the
  search as it is now, as `search`, so a page can show what the other person saved. A change without `If-Match` is
  refused with HTTP 428.
- A field that a search does not have is refused with HTTP 400, so a misspelt one is noticed.

**Marks.** `PUT …/searches/{searchId}/favourite` makes a search one of the account's favourites. With
`PUT …/searches/{searchId}/opens-first`, the account chooses the search that a page opens first for the model. An
account has one such search for a model, so the mark moves from the search that had it. `DELETE` on either address takes
the mark away. The four requests have the session CSRF header and answer HTTP 204, also when the mark is as asked
already. They send no `If-Match`, because a mark is the account's alone and does not change the search's revision. When
the sharing of a search stops, the platform deletes the marks that the other accounts had on it.

Adding a search waits while the platform stores a change to the model, which can take some seconds. The other requests
do not wait for it.

The audit log records what changes for the other members, in the same transaction: `model.search.share`,
`model.search.update`, `model.search.unshare` and `model.search.remove`. Each event has the search's id, its name and
its author's id, and an update that renames a search has the earlier name too. The log records nothing of an account's
own searches and marks.

When a member is removed from a workspace, the platform deletes the member's own searches for the models of that
workspace, and the member's marks. The searches that the member shared stay, with the member's name. A
[removed model](#turn-editing-on-or-remove-a-model) keeps its searches. Deleting the model's row in the database deletes
them.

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
and scheduling are not built yet.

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
        start-working-refs: true
```

Keep the outbox persistent and writable by the service account. It stores the immutable mapping from
platform versions to their delivery commits. Keep it separate from the authoritative model store and
include it in the [backup](#back-up-and-restore). Keep the private key readable by the service account.

A branch named `main` uses `refs/heads/work/main` for editor submissions and
`refs/heads/published/main` for reviewed delivery. Git access covers the complete RDF model and
its history. Admit only complete-model readers to the Git repositories. Grant editors write access
to the working refs and reserve publication writes for the service identity. Use separate private
repositories to enforce these permissions with repository ACLs. If a single repository holds both
roles, enforce distinct working and publication ref permissions on the forge. Protect publication
refs against deletion and non-fast-forward updates. Verify the configured permissions with the
intended service and editor identities before enabling a live binding.

`start-working-refs` is optional and off unless set. With it, each delivery also starts the branch's
working ref at the delivered commit, so an editor opens the working branch without preparing it in a
Git client. A later delivery moves the working ref forward when it holds an earlier delivery or a
submission the platform has reviewed. A working ref with a commit that is not reviewed yet stays as
it is. Grant the service identity write access to the working refs for this option. Without it,
the service identity reads the working repository and editors create the working ref themselves.

Workspace shows the binding on its Review screen for a model that has one. *Publish to Git* delivers
the open branch's current version, and *Submit Git changes for review* submits the commit on its
working branch. The panel names the repository, the working branch and the model file to open in a
modeller. *New branch*, in the bar above the screens, starts a branch at the open version. These
controls call the routes below.

Use the OIDC session and the CSRF header returned by `GET /api/v1/session` for both requests below.
The branch API supplies the opaque branch ID and its current `headVersion`.

1. A curator or administrator with full graph read grants calls
   `POST /api/v1/tenants/{tenantId}/models/{modelId}/branches/{branchId}/git-publication` with
   `{"expectedHeadVersion":"version-…"}`. The receipt gives the exact commit ID, publication
   repository and ref, plus the working ref to push to. The commit contains the exact stored TriG
   and `linked-archi-version.json`, with Git parents corresponding to the platform version's
   parents. Delivery can be retried for the same current head and reuses the same commit.
   `GET /api/v1/tenants/{tenantId}/models/{modelId}/branches/{branchId}/git` reports what the two
   refs hold: whether the current head is delivered, and whether the working ref is `absent`,
   `current` (at the delivery), `behind` (at an earlier delivery or a reviewed submission) or `ahead`
   (a commit to submit). A member who may deliver or submit, with full graph read grants, can read it.
2. The editor starts from that delivered commit and saves the model in la-gram, which makes a commit
   on the bound working ref with every save. There can be several commits before the next step. The
   [changelog](../CHANGELOG.md) says which la-gram fits a release of the platform. After a submission
   is published, the editor continues from the submitted commit or starts from the newly delivered
   one. Where the binding sets `start-working-refs`, the next delivery moves the working ref to the
   delivered commit, unless the ref holds a commit that is not reviewed yet. Otherwise its owner can
   recreate it from the delivered commit or replace it with an explicit lease against the reviewed
   working commit, as permitted by the forge.
3. An editor, curator or administrator with all four graph read and write grants calls
   `POST /api/v1/tenants/{tenantId}/models/{modelId}/branches/{branchId}/git` with
   `{"expectedHeadVersion":"version-…","gitCommit":"<full-working-tip-oid>"}`. Platform checks
   that the supplied commit is the current working tip. The commit has to come after the branch's
   protected delivery, or after the commit that the current head was submitted from. Platform looks
   for either one in the last 1,000 commits. The codec validates the candidate using the pinned
   metamodel and creates a review with origin `la-gram`. The review compares the supplied commit with
   the current head, so it shows several commits as one change. The OIDC principal identifies the
   submitter in the platform audit. The Git commit ID preserves its source lineage.
4. Publish the review through the existing review API and policy. Deliver the new branch head
   separately when it should be available on the protected Git ref.

If another change is published while an editor works, the editor's commits do not follow the new
platform head, and a submission is refused. Deliver the new head, merge the publication ref into the
working ref in Git, and submit the merge commit. The merge driver of
[la-gram-git](https://app.linked.archi/la-gram/docs/reference/la-gram-git/) merges the model by its
elements instead of its lines.

If the protected Git ref diverges, fix the binding or reconcile the remote ref before retrying. The
service uses a conditional fast-forward for delivery. It leaves the working ref in place unless the
binding sets `start-working-refs`, and then replaces only the commit it read. The API derives the
repository and ref from the operator binding and hosted branch.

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
    extension-directory: /etc/linked-archi/extension   # optional: see Extend the Workspace page
```

Proxy `/workspace/`, `/api/`, `/oauth2/`, `/login` with the OIDC callback under it, `/logout`, `/signed-out` and
`/invitations/` to the hosted service on the same HTTPS origin. Open `/workspace/` and sign in. Workspace opens
the model that the account [chose to open first](#names-and-personal-settings), and otherwise the configured model. An
account that can read neither gets the first model that it can read, by the identifiers of the workspace and the
model, or 404 when there is none.

The model's name in the top bar opens a list of the models that the account can read, under the names of their
workspaces. Choosing one opens its address, such as `/workspace/?tenant=example&model=another-model`. A model whose
latest version records no name is listed by its identifier, unless it is the open one
([the names](#bind-published-models-to-workspaces)).

The top bar ends with **Sign out** ([Sign-out](#sign-out)). Before it, the top bar
shows the signed-in account by the address in the session's `email`, when the identity provider verified one.
Home lists the reviews on the open branch: the account's own, the latest published, and, for an account that may
publish, those waiting for review. When the session has an `email` and a fact sheet's form in the model has a field
of subscription records, Home also lists under **Your subscriptions** the fact sheets that the account subscribes
to. The account is the subscriber in the model with that address. An element's fact sheet has **History**, which
lists the open branch's versions that changed the element or a relationship with an end at it, newest first. Each
entry says when the version was published and what it changed ([Read a branch's History](#read-a-branchs-history)).
Each Workspace screen has an address under the fragment, such as `/workspace/#/inventory`.
A link to another model opens it when the account has access and its model version uses the installed bundle,
or a sealed extension bundle of it that the service can read.

The service checks both pins at startup, and refuses a build without the two pages Workspace frames:
la-gram's editing session (`la-gram-session/index.html`) and the Metamodel Studio's page
(`metamodel-studio/index.html`). It serves the verified client modules, workers, WebAssembly and both
pages under `/workspace/build/<archive-sha256>/`. Each page has a content security policy of its own
and may be framed by the same origin only. The licences are served there too, as text:
`third-party-licences.txt` lists the npm packages in the build, and each of the two pages has its own
licence files beside it. The model's bundled public catalogue and its checksum manifest are under
`/workspace/metamodel/<bundle-sha256>/`. These checksummed static paths can be fetched without a session,
as can `/workspace/delivery.json`, which names them
([a page of your own](#embed-the-workspace-in-a-page-of-your-own)). The page and all model data use the
authenticated session and current grants. Workspace still checks the metamodel manifest against
each opened model version. An unavailable pin produces an opening error. The page serves one
bundled kernel asset set, and names the earlier ones a version may be pinned to and still open on it
([a newer kernel](#take-a-newer-kernel)). For a version that pins a sealed extension bundle, Workspace reads the
bundle's index and documents from the version's `asset-bundle` routes with the session, recomputes
the pin and opens the model only when it is the version's. An administrator publishes an
organisation's generated set under **Administration → Metamodel sets**
([the requests](#publish-a-metamodel-set-for-a-workspace)), and
[puts a model on a published set](#put-a-model-on-a-published-set) from the same section. There, a
Workspace build that has the Metamodel Studio's page opens it to make a new extension, or the next
revision of a set from the documents the workspace keeps. The documents the studio hands over are
published as chosen files are ([PD-21](decisions.md#pd-21)). The studio opens a revision only when it
can write the revision's documents again as they are, apart from the descriptions it writes in its own
words. The next revision takes the studio's current wording of those descriptions
([PD-25](decisions.md#pd-25)).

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

The run starts with the list that the model's name in the top bar opens. An editor who has models in two
workspaces finds all of them there by their own names, opens the one of the other workspace, and comes back the
same way. When the editor has unsaved work, the browser asks before it leaves the page.

The run ends with [sign-out](#sign-out) in the page. **Sign out** in the Workspace's bar ends the platform's
session and the test issuer's, and the browser lands on the signed-out page. A page opened after that leads to
the issuer, which asks for an account. A second account signs out after its session has already ended, and
lands on the same page.

Add `STUDIO_ENGINE=/path/to/node_modules/@linked.archi/metamodel-engine/index.cjs` to include a model
on a Studio-authored extension. The run then generates the extension with the released engine, seals
its documents in a bundle directory and imports a model that declares it into both stores. Workspace
opens that model from the same page: it reads the bundle from the version's `asset-bundle` routes,
shows the extension's type, field group and field on the fact sheet, reports the required field as a
violation when its value is removed, and submits another value. The platform validates the change
against the extension, a curator's Review names the field and both values, and the published version
keeps the pin. A viewer's refresh shows the new value.

With the engine, the run also generates the extension under the address the installation has for the
workspace's sets, and starts the server with that public origin. An administrator opens **Administration
→ Metamodel sets**. Files without a manifest are told as declaring no metamodel, and nothing is offered to
send. A set without its shapes is sent and refused, with the platform's reason on the screen. The complete
set is published after the administrator confirms that anyone may read it. The same files again answer the
stored set, and other documents for its address are refused. Each document is then read at its address
without a session. After a restart the set is listed for a viewer, with one audit record.

The run then puts a model of each store on the published set. The administrator opens a model that is on
the bundled assets and uses **Adopt**. Workspace reads the set from the workspace's routes, computes its
pin and opens a draft that declares the set's metamodel; the branch is unchanged until the draft is
submitted. The change set submitted under **Review changes** names the set, and the review says that the
change puts the model on it. A curator publishes it. The administrator's Workspace then opens the new
version on the set, and the section marks the set as the open version's and offers the model no other.
The model then has what the set adds. The administrator makes an element of the type the set adds, which
Inventory offers under the set's name for it; the draft has a violation until the element has the field
the set requires. That change names no set. The curator's review shows the element under the set's type
and field, and the version published from it keeps the pin. A viewer who opens the model then reads the
set for its head and sees the element as the set describes it. After a restart the adopting version pins
the set and declares its metamodel, the version before it keeps the bundled assets, and the head, on the
same pin, has the element. The submission and the publication of the adoption are each recorded once
with the set, and those of the change after it without one.

The administrator then makes sets in the Metamodel Studio's own page, which the service serves from the
Workspace build ([PD-21](decisions.md#pd-21)). **Edit next revision** opens the set's latest revision there,
read from the workspace's routes. Unchanged, the studio hands nothing over. With the documents' next version
it does, and the section says which revision they become before the administrator confirms and publishes
them. A new extension of ArchiMate 4.0 with one type is made in the studio and published at an address of
its own. Each set loads with the installed kernel, and anyone reads the studio's documents at their
addresses and version IRIs. An extension that is discarded sends nothing. The run checks the page's own
policy and its bytes. After a restart, the sets made in the studio are listed with their documents, and
each publication has one audit record.

The administrator then adds two models under **Administration → Models**
([Add a model to a workspace](#add-a-model-to-a-workspace)). A file with a blank node is refused before anything is
sent, and the same file without it is added. An empty model is added on the latest revision of the published set, for
the administrator's account only. The run drops the platform's answer to that request, and the form sent again finds
the model there. An editor then opens the model from the file and has no access to the other one.

Last, the administrator turns editing on for a model that was imported with editing off, and removes the model that was
added from the file ([Turn editing on, or remove a model](#turn-editing-on-or-remove-a-model)). An editor could only
read the imported model until then. The editor now renames it and submits the change, a curator publishes it, and the
list of models shows the new name. Nobody can open the removed model any more.

### Extend the Workspace page

The page at `/workspace/` is the Workspace with no margin around it. A status line is read out by a screen
reader as it changes and shown only when the Workspace or an extension failed. An installation extends the
page with a folder of its own, named by `linked-archi.workspace-delivery.extension-directory`. The service
refuses to start when the setting names no folder.

The folder's files are served under `/workspace/extension/` with the session, as the page is. They are read
at each request, so a change shows when the page is reloaded. A file is served when it is a regular file
inside the folder, of a type the Workspace build has (scripts, stylesheets, JSON, images, fonts, text), and
its name does not start with a dot; a link out of the folder is not followed. Two files have a part in the
page:

- **`extension.css`** is linked after the page's own stylesheet. It styles the page around the Workspace,
  sets the Workspace's theme properties on `#workspace`, the `la-workspace` element, and styles the markup
  the extension puts in the element.
- **`extension.js`** is a module the page imports beside the Workspace. Both of its exports are optional:

```js
// extension.js
export function configure(config) {   // the configuration the page made: return the one to use
  return {
    ...config,
    branding: { name: 'Acme Architecture', mark: '/workspace/extension/mark.svg' },
    screens: [{ id: 'costs', label: 'Costs' }],
  };
}

export function mounted(workspace) {  // the <la-workspace> element, in the page
  const costs = document.createElement('section');
  costs.slot = 'screen-costs';        // shown while Costs is chosen in the bar
  const heading = document.createElement('h1');
  heading.tabIndex = -1;
  heading.textContent = 'Running costs';
  costs.append(heading);
  workspace.append(costs);
  workspace.addEventListener('la-select', event => console.log(event.detail.iri));
}
```

`configure` may return a promise, or nothing to keep the configuration it was given. That configuration has
two functions of the page. `signOut` is the function behind **Sign out** in the Workspace's top bar
([Sign-out](#sign-out)). `modelAddress` returns the address of each model in the list that the model's name
opens. A configuration that `configure` returns without `signOut` has no such button, and without
`modelAddress` the model's name opens no list. The Workspace's
[guide to embedding](https://github.com/linked-archi/workspace/blob/main/docs/embedding.md) describes
`branding`, `screens`, `signOut`, `modelAddress`, the theme properties and the events. When the module does
not load or one of its functions throws, the Workspace opens with the page's own configuration and the status
line says that the extension failed. The page's content security policy holds for the extension: scripts,
styles and requests of this origin only.

The [starter](../examples/starter/README.md)'s `shell/` is such a folder, with a name, a mark, colours and a
screen of the installation's own, to copy.

### Embed the Workspace in a page of your own

`GET /workspace/delivery.json` says where this installation's Workspace build and bundled metamodel set
are. It needs no session, as the files it names, and is described by
[its schema](../contracts/schemas/workspace-delivery.schema.json):

```json
{
  "version": "0.1.1",
  "build": "/workspace/build/<archive-sha256>/",
  "metamodel": "/workspace/metamodel/<bundle-sha256>/",
  "earlierMetamodels": []
}
```

A page served from the service's origin, so that the session and its CSRF token apply, opens a model with
it as the Workspace page does:

```js
const delivery = await (await fetch('/workspace/delivery.json')).json();
await import(`${delivery.build}la-workspace.js`);
const workspace = document.createElement('la-workspace');
workspace.config = {
  assetBase: delivery.build,
  source: {
    kind: 'platform', authentication: 'session', url: '/api/v1/', tenantId: 'example', modelId: 'shop',
    assetBase: delivery.metamodel, assetManifestUrl: `${delivery.metamodel}files.json`,
    earlierAssetDigests: delivery.earlierMetamodels,
  },
};
document.body.append(workspace);
```

Serve such a page under a policy like the Workspace page's: `script-src 'self' 'wasm-unsafe-eval'` for the
Workspace's WebAssembly, and `connect-src 'self'`.

To let people sign out there, give the Workspace a function as `signOut`. The Workspace's top bar then ends
with **Sign out**, and the Workspace asks first when there is unsaved work. The function ends the session and
sends the browser to the address the platform answers ([Sign-out](#sign-out)):

```js
workspace.config = {
  // …as above, and:
  signOut: async () => {
    const { csrfHeader, csrfToken } = await (await fetch('/api/v1/session')).json();
    const answer = await fetch('/logout', { method: 'POST', headers: { [csrfHeader]: csrfToken } });
    if (!answer.ok) throw new Error(`The platform answered ${answer.status}.`);
    location.assign((await answer.json()).next);
  },
};
```

When the function throws, the Workspace says that signing out failed, and the person can try again. Set
`linked-archi.web.after-sign-out` to the page's path, so that the browser comes back to the page, and register
that address with the identity provider.

To let people open another model there, let the page read the model from its own address, and give the Workspace a
function as `modelAddress`, which returns the address for a model. The model's name in the Workspace's top bar then
opens a list of the models that the account can read:

```js
const modelId = new URLSearchParams(location.search).get('model') ?? 'shop';
workspace.config = {
  // …as above, with this modelId in the source, and:
  modelAddress: ({ id }) => `/architecture/?model=${encodeURIComponent(id)}`,
};
```

The [starter](../examples/starter/README.md#a-page-of-your-own)'s `own-ui/` is such a page, with a web server in
front of the platform that serves it, to copy. It has both functions, and its `signOut` also handles a session that
has already ended.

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
  WORKSPACE_PACKAGE="$preview_dir/workspace/linked.archi-workspace-<version>.tgz" \
  WORKSPACE_SHA256="$workspace_sha256" \
  HOSTED_JAR="$preview_dir/linked-archi-hosted.jar" \
  MODEL_CODEC="$preview_dir/model-codec/dist/model-codec.cjs"
```

The check launches the JAR as a child process with a loopback test issuer and disposable PostgreSQL,
Git and RDF4J. Chromium opens the pinned Workspace archive and publishes reviewed RDF: a renamed
element, a spreadsheet import, a diagram created from Inventory rows and a diagram edit from the
staged la-gram editor. The curator's Review shows the imported values, the new diagram and the moved
shape. A viewer's refresh shows the new names and the new diagram. An editor then shares a report
definition, the viewer runs it on the published version, and a curator removes it. An administrator gives
a program a key under **Administration → Service principals**: shown once, the key reads the version's
exact bytes and may not change the model, and once revoked it is refused; the service principal is then
removed. A new process reads the same versions and audit entries after restart. Run the deployed sign-in and native la-gram
checks on the [intended forge and staging origin](branch-interoperability.md#run-the-two-tool-scenario-against-forge-test-repositories).
