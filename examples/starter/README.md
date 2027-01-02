# Starter: the platform on one computer

An example to copy. It runs the Linked.Archi platform with everything it needs on one computer: a PostgreSQL
database, an identity provider with two accounts, the platform with the Workspace it serves, and a sample
model. The [integrator's guide](../../docs/integrators-guide.md) walks through it. It is for development: every
address is on this computer, sign-in is over plain HTTP and the passwords are in the files.

## Run it

Docker with Compose v2 is all it needs, and the ports 8080 and 8081 free.

1. With the starter of a [release](../../docs/releases.md), there is nothing to do in this step: its `compose.yaml`
    names the release's image, which the next step downloads. In a checkout of the platform's repository, build the
    image once:

    ```sh
    make hosted-image
    ```

    The first build takes about a quarter of an hour; a later one reuses what has not changed.

2. In this folder:

    ```sh
    docker compose up --wait
    docker compose run --rm registry
    ```

    The first command returns once the platform answers, about twenty seconds after the images are there. The
    second writes the tenant, the workspace, the accounts' roles and the sample model's place; run again, it
    writes nothing.

3. Open <http://localhost:8080/workspace/> and sign in.

    | Account | Password | In the workspace |
    | --- | --- | --- |
    | `alex` | `alex` | administrator: reviews and publishes changes, manages members, keys and metamodel sets |
    | `sam` | `sam` | editor: changes the model and submits the changes for review |

The Workspace opens the sample model, *Acme online shop*, under the installation's name, *Acme Architecture*,
with a screen of its own in the bar, **Guidelines**. Change an element as `sam` and submit it. Then choose
**Sign out** at the end of the bar and sign in as `alex` to review and publish it.

`docker compose down` stops everything and keeps the data. `docker compose down --volumes` removes the data, so
that the next start begins again with the sample model. To keep a copy of the data first, see
[Back up and restore](../../docs/hosted-foundation.md#back-up-and-restore).

## What is in it

| Path | Holds |
| --- | --- |
| `compose.yaml` | the services; at its top, the platform's image and the development passwords |
| `config/application.yml` | this installation's settings: its address, the model the Workspace opens, and the folder that extends the Workspace page |
| `identity/realm.json` | the identity provider's realm: the platform's registration, with the addresses the provider returns to after sign-in and after sign-out, and the two accounts |
| `seed/` | the sample model, how it is imported, and `registry.sql`: the tenant, the workspace, the accounts' roles and the model's place |
| `shell/` | the Workspace page's extension: `extension.css` with the colours, `extension.js` with the name, the mark and the Guidelines screen, and `mark.svg` |
| `own-ui/` | a page of the installation's own with the Workspace in it, and the web server in front of the platform that serves it ([below](#a-page-of-your-own)) |

| Address | What answers |
| --- | --- |
| <http://localhost:8080/> | the platform: `/workspace/` for people, `/api/v1/` for programs |
| <http://localhost:8081/> | the identity provider; its console is at `/admin` (`console`, password in `compose.yaml`) |

A browser that opens a page without having signed in, such as `/workspace/`, is sent to the identity provider's
sign-in. **Sign out** also ends the identity provider's session, so the next sign-in asks for an account and a
password again.

## Make it yours

- **Your name, colours and screens.** Edit the files in `shell/` and reload the page: the platform reads them
  at each request. In `extension.js`, `configure` gives the name, the mark and the list of screens, and
  `mounted` adds each screen's markup to the Workspace, as the Guidelines screen is added; `extension.css` sets
  the Workspace's colours and styles that markup. A screen's address is `/workspace/#/x/<its id>`.
  [Extend the Workspace page](../../docs/hosted-foundation.md#extend-the-workspace-page) says what the page
  does with the folder, and the Workspace's
  [guide to embedding](https://github.com/linked-archi/workspace/blob/main/docs/embedding.md) lists its theme
  properties and events. Without `extension-directory` in `config/application.yml`, the Workspace shows as it
  is.
- **Your model.** As `alex`, open **Administration → Models** in the Workspace and choose **Add model**, for a
  file of yours or an empty model. The Workspace still opens the sample model first, and lists the others
  behind the model's name in its top bar. To start with your model in place of the sample, put a `.ttl` or
  `.trig` file in `seed/` and name it in `seed/import-model.sh`. Give it an identifier in
  `seed/import-shop.json`, and use that identifier in `seed/registry.sql` and as `model-id` in
  `config/application.yml`. The model's IRI in `registry.sql` is the one the import prints. Then start again
  from nothing (`down --volumes`).
- **More accounts.** Add a user with a verified e-mail address in the identity provider's console, or in
  `identity/realm.json`. As `alex`, invite that address under **Administration**; the invited user opens the
  invitation's link and signs in. A user added in the console lasts until `docker compose down` removes the
  provider's container; one written in `identity/realm.json` stays.
- **Your identity provider.** Register the platform there as `identity/realm.json` does: a confidential
  client with the authorization code flow, the callback `<the platform's address>/login/oauth2/code/platform`,
  the address to return to after sign-out, `<the platform's address>/signed-out`, the `email` scope with a
  verified address, and the `profile` scope with a name. [Sign-out](../../docs/hosted-foundation.md#sign-out) says what to set for a provider that
  cannot end its session, or must not. Give the platform the provider's address and the client's
  secret as `OIDC_ISSUER_URI`, `OIDC_CLIENT_ID` and `OIDC_CLIENT_SECRET`. In `seed/registry.sql`, `issuer` is
  that address and each subject is the provider's identifier of an account. Remove the `identity` service, the
  platform's dependency on it and its `network_mode` line, and publish port 8080 from the platform.

## A page of your own

The Workspace can also be a part of a page of your own, beside your own header, navigation and content.
`own-ui/` is such a page, *Acme intranet*, with the Workspace below its header. The page has to be served on
the platform's origin, so that the platform's session goes with its requests: `own-ui/compose.yaml` adds a web
server at <http://localhost:8080/>, which serves the page under `/portal/` and passes every other request to
the platform, which is then reached through it.

```sh
export COMPOSE_FILE=compose.yaml:own-ui/compose.yaml
docker compose up --wait
docker compose run --rm registry
```

On Windows, a semicolon stands between the two file names.

Open <http://localhost:8080/portal/> and sign in: the platform comes back to the page, as
`linked-archi.web.after-sign-in` says in `own-ui/compose.yaml`. **Sign out** in the Workspace's bar comes back to
the page too, as `linked-archi.web.after-sign-out` says there. Every `docker compose` command needs both
files, which `COMPOSE_FILE` gives it in that shell; `unset COMPOSE_FILE` and `docker compose up --wait` return
to the starter alone. Compose 2.24.4 or later is needed for this file.

| Path | Holds |
| --- | --- |
| `own-ui/portal/index.html`, `portal.css` | the page: its header, a sign-in link for a browser that has not signed in, and the place of the Workspace |
| `own-ui/portal/portal.js` | asks the platform whether the browser is signed in (`/api/v1/session`), where the Workspace build is (`/workspace/delivery.json`), and puts the Workspace in the page with the model that the page's address names, or the sample model. It gives the Workspace two functions: the one behind **Sign out**, which ends the session with the session's CSRF token and sends the browser to the address the platform answers, and the one that returns the page's address for another model, for the list that the model's name opens |
| `own-ui/nginx.conf` | the web server: the page with a content security policy that lets the Workspace run, and the platform behind it |

In your own installation the page is served by your own web server or application, in front of the platform
on one HTTPS origin. [Embed the Workspace in a page of your own](../../docs/hosted-foundation.md#embed-the-workspace-in-a-page-of-your-own)
describes the steps, and the Workspace's
[guide to embedding](https://github.com/linked-archi/workspace/blob/main/docs/embedding.md) its settings and
events.

## A program

A program uses the API with a key of its own instead of a session. As `alex`, create a service principal under
**Administration → Service principals** and copy its key, which is shown once. Then:

```sh
curl -H "Authorization: Bearer $LINKED_ARCHI_KEY" \
  http://localhost:8080/api/v1/tenants/example/workspaces/architecture/models
```

The [integrator's guide](../../docs/integrators-guide.md#a-program-with-a-key) has a program that proposes a
change with its key. The [Editing API](../../contracts/openapi-editing.json) describes every request, and
[Hosted foundation](../../docs/hosted-foundation.md) what each does, the service's settings and its image.
