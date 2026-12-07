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
    rdf4j:
      server: http://127.0.0.1:18080/rdf4j-server
      repository: linked-archi
```

After provisioning a model through the [editing service](branch-interoperability.md#start-a-local-editing-instance),
an operator associates that model with a workspace. Use its existing tenant, model ID and IRI. The binding
chooses the backend for future reads of that model. Bind models whose four graph roles may be read by every
member of the workspace.

```sql
INSERT INTO hosted_model_bindings (tenant_id, model_id, workspace_id, model_iri, backend)
VALUES ('example', 'shop', 'architecture', 'https://example.org/acme/shop/model', 'git');
```

The hosted service checks membership and the model binding before accessing storage. Workspace members can
list models at `GET /api/v1/tenants/{tenantId}/workspaces/{workspaceId}/models`, then use the branch and
version GET routes in the [Editing API](../contracts/openapi-editing.json). Each backend owns its branch
history and publishes an immutable version with its asset pin. The RDF response uses the exact stored UTF-8
TriG. The existing editor manifest describes logical graph IRIs.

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

This increment provides workspace-level reads of published TriG. The remaining E2/B work covers canonical
Turtle and extension import/export, graph-specific grants and provenance rules, and connecting the Workspace
host and Git service principals to the authorization boundary.
