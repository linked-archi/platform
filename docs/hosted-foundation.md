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

Hosted writes, graph-specific grants, model-provenance rules and managed asset publication remain part of
the editing track.
