# Integrator's guide

The platform keeps an organisation's architecture models: it signs people in, holds workspaces with their
members and models, takes changes as proposals that are reviewed and published, and answers an HTTP API. People
work in the Workspace, the app the platform serves. Three ways to build on it, all three in the
[starter](../examples/starter/README.md), which this guide uses throughout:

| You want | You write | In the starter |
| --- | --- | --- |
| the Workspace with your name, colours and screens of your own | a folder with a stylesheet and a script that the platform's Workspace page loads | `shell/` |
| the Workspace as one part of a page of your own | the page, served on the platform's origin | `own-ui/` |
| a program that reads models or proposes changes | requests to the API with a key of the workspace | the steps [below](#a-program-with-a-key) |

## Run the starter

You need Docker with Compose 2.24.4 or later, a checkout of this repository to build the platform's image, and
the ports 8080 and 8081 free.

1. Build the image, once, in the checkout: `make hosted-image`. The first build takes about a quarter of an hour.
2. Copy `examples/starter/` to a folder of your own. The copy names the image and does not build it, so it runs
    outside the checkout.
3. In the copy, start it and write the sample registry:

    ```sh
    docker compose up --wait
    docker compose run --rm registry
    ```

    The first command returns once the platform answers, about twenty seconds later. The second writes the
    tenant, the workspace, the accounts' roles and the sample model's place; run again, it writes nothing.

4. Open <http://localhost:8080/workspace/> and sign in as `alex` (password `alex`), the workspace's
    administrator, or as `sam` (`sam`), an editor. **Sign out** at the end of the Workspace's bar also signs out
    of the identity provider, so the other account can sign in with the same browser.

The Workspace opens the sample model, *Acme online shop*, under the name *Acme Architecture*, with a screen
of the installation's own, **Guidelines**, in its bar. `docker compose down` stops everything and keeps the
data; `docker compose down --volumes` removes it, and the next start begins again with the sample model.

## Your name, colours and screens

The platform's Workspace page, `/workspace/`, loads two files from a folder of the installation's, named by
`linked-archi.workspace-delivery.extension-directory`. In the starter that is `shell/`, which `compose.yaml`
mounts and `config/application.yml` names. The platform reads the folder at each request: edit a file and
reload the page.

- **`extension.css`** sets the Workspace's colours, as its theme properties on the element `#workspace`, and
  styles the markup of your own screens.
- **`extension.js`** is a module with two functions. `configure(config)` gets the configuration the page made
  and returns the one to use, with `branding` (your name and mark) and `screens` (entries of your own in the
  bar). `mounted(workspace)` gets the `<la-workspace>` element once it is in the page, to add your screens'
  markup and listen to its events.

The theme properties used most:

| Property | Colours |
| --- | --- |
| `--law-topbar-bg`, `--law-topbar-line` | the bar, and the chips in it |
| `--law-accent`, `--law-accent-soft` | the current screen's marker, highlights |
| `--law-accent-strong` | primary buttons, with white text on it; the name above Home's title, Home's counts |
| `--law-link`, `--law-focus` | links, the focus outline |

The Workspace's [guide to embedding](https://github.com/linked-archi/workspace/blob/main/docs/embedding.md)
lists them all, with `branding`, `screens` and the events.

### Add a screen

A screen of your own is an entry in the bar and markup that you write, shown while its entry is chosen at
`/workspace/#/x/<its id>`. To add **Costs** beside **Guidelines** in `shell/extension.js`, list it:

```js
const screens = [
  { id: 'guidelines', label: 'Guidelines' },
  { id: 'costs', label: 'Costs' },
];
```

and give its markup to the element in `mounted`, with `slot="screen-<its id>"`:

```js
  const costs = document.createElement('section');
  costs.slot = 'screen-costs';
  costs.className = 'acme-screen';
  costs.innerHTML = `
    <h1 tabindex="-1">Running costs</h1>
    <p>What the applications cost to run, by quarter.</p>`;
  workspace.append(costs);
```

Reload the page: **Costs** is in the bar, before **Administration**. The id is lower-case letters, digits and
hyphens; the `h1` with `tabindex="-1"` takes the focus when the screen opens. Your markup stays in your page,
so `extension.css` styles it and the Workspace's styles do not reach it.

The page's content security policy holds for your files: scripts, styles and requests of the platform's origin
only. A file is served when it is in the folder, of a type the Workspace build has (scripts, stylesheets, JSON,
images, fonts, text), and its name does not start with a dot. When `extension.js` fails to load or throws, the
Workspace opens without it and the page's status line says so.
[Extend the Workspace page](hosted-foundation.md#extend-the-workspace-page) has the details.

## A page of your own

The Workspace can be one part of a page of your own, beside your own header and navigation. The starter's
`own-ui/` is such a page, *Acme intranet*:

```sh
export COMPOSE_FILE=compose.yaml:own-ui/compose.yaml    # on Windows: compose.yaml;own-ui/compose.yaml
docker compose up --wait
docker compose run --rm registry
```

Open <http://localhost:8080/portal/> and sign in. What makes it work:

- **One origin.** The page is served on the platform's origin, so that the platform's session goes with its
  requests. In the starter a web server, nginx with `own-ui/nginx.conf`, takes `http://localhost:8080`, serves
  the page under `/portal/` and passes every other request to the platform. In your installation that is your
  own web server or application, in front of the platform on one HTTPS origin.
- **Sign-in.** Signed out, the platform answers `/api/v1/session` with 401, and the page links to
  `/oauth2/authorization/platform`. `linked-archi.web.after-sign-in: /portal/` brings the browser back. A browser
  that opened a page of the platform itself while it was signed out, such as `/workspace/`, comes back to that
  page instead.
- **Sign-out.** The page gives the Workspace a function as `signOut`, and the Workspace's bar then ends with
  **Sign out**. The function sends `POST /logout` with the session's CSRF header and sends the browser to the
  address in the answer, which is the identity provider's sign-out. `linked-archi.web.after-sign-out: /portal/`
  brings the browser back, and `identity/realm.json` registers that address with the identity provider.
  [Sign-out](hosted-foundation.md#sign-out) has the details.
- **The Workspace build.** `GET /workspace/delivery.json` says where this installation's Workspace build and
  metamodel files are. The page imports the build and makes the element with the model to open
  (`own-ui/portal/portal.js`).
- **The policy.** The page is served with `script-src 'self' 'wasm-unsafe-eval'` and `connect-src 'self'`,
  which the Workspace needs.

[Embed the Workspace in a page of your own](hosted-foundation.md#embed-the-workspace-in-a-page-of-your-own)
has the details.

## A program with a key

A program, such as a nightly import from another system, uses the API with a key of a service principal: an
identity of the workspace with a role and access to models, as a member has. It reads the models it has access
to and proposes changes, which a person reviews and publishes. It never publishes or administers.

1. As `alex`, open **Administration** in the Workspace. Under **Service principals**, choose **New service
    principal**, name it *Nightly import*, choose the role **Editor** and **Read and change** for shop, then
    **Create and issue a key**. Copy the key: it is shown once.
2. In a shell with `curl` and `jq`, give the key to the commands below. Each request sends it in the
    `Authorization` header, with no cookie and no CSRF token.

    ```sh
    export LINKED_ARCHI_KEY='<the key>'
    api=http://localhost:8080/api/v1/tenants/example
    auth="Authorization: Bearer $LINKED_ARCHI_KEY"

    curl -sf -H "$auth" "$api/workspaces/architecture/models" | jq '.models[] | {id, modelIri}'
    ```

3. A change is made against a version: the head of the branch `main`.

    ```sh
    branch=$(curl -sf -H "$auth" "$api/models/shop/branches" | jq '.branches[] | select(.name == "main")')
    branchId=$(jq -r .id <<<"$branch")
    base=$(jq -r .headVersion <<<"$branch")

    curl -sf -H "$auth" "$api/models/shop/versions/$base/turtle" | grep -A1 '^m:gift-wrapping a'
    ```

4. A change is the statements it removes and those it adds, in TriG with their graph, each with the SHA-256 of
    its text. This one renames *Gift wrapping*:

    ```sh
    cat > removed.trig <<'EOF'
    <https://example.org/acme/shop/graph/semantic> {
      <https://example.org/acme/shop/gift-wrapping> <http://www.w3.org/2004/02/skos/core#prefLabel> "Gift wrapping"@en .
    }
    EOF
    cat > added.trig <<'EOF'
    <https://example.org/acme/shop/graph/semantic> {
      <https://example.org/acme/shop/gift-wrapping> <http://www.w3.org/2004/02/skos/core#prefLabel> "Gift wrapping and cards"@en .
    }
    EOF
    jq -n --arg base "$base" \
      --rawfile removed removed.trig --arg removedSha "$(sha256sum removed.trig | cut -d' ' -f1)" \
      --rawfile added added.trig --arg addedSha "$(sha256sum added.trig | cut -d' ' -f1)" \
      '{baseVersion: $base, message: "Name the cards that come with gift wrapping",
        removed: {trig: $removed, sha256: $removedSha}, added: {trig: $added, sha256: $addedSha}}' > change.json

    curl -sf -H "$auth" -H 'Content-Type: application/json' --data @change.json \
      "$api/models/shop/branches/$branchId/change-sets" | jq '{id, state, authorId, authorName}'
    ```

    On a computer without `sha256sum`, `shasum -a 256` gives the same. The answer is a review, `ready` once
    the platform has validated the change; its `findings` are the validation's. Its `authorName` is
    *Nightly import*, the name that the service principal was given in step 1.

5. As `alex`, choose **Review changes** in the Workspace, pick *Name the cards that come with gift wrapping*
    under **Review to inspect**, and choose **Publish**. The program reads the new head as in step 3.

The [Editing API](../contracts/openapi-editing.json) describes every request, and
[Give a program a key](hosted-foundation.md#give-a-program-a-key) the key's role, access, lifetime and
rotation.

**From a page, with the session.** A page on the platform's origin calls the same API with the signed-in
person's session instead of a key. `GET /api/v1/session` gives `csrfHeader` and `csrfToken`; a request that
changes something sends that header, as `own-ui/portal/portal.js` does to sign out. It also gives the
account's `actorId`, which the account's own reviews carry as `authorId`. When the identity provider verified
an address for the account, the session gives it as `email`, so that a page can say who is signed in. A key
never goes into a browser.

## Make the installation yours

- **Your model**, **more accounts** and **your identity provider**: *Make it yours* in the
  [starter's README](../examples/starter/README.md#make-it-yours).
- **The service's settings**, its data and its address:
  [Run the service's image](hosted-foundation.md#run-the-services-image). An installation serves HTTPS, behind
  a reverse proxy, and leaves out the starter's `secure: false` for the session cookie.
- **Members, roles and access to models**:
  [Manage members and model access](hosted-foundation.md#manage-members-and-model-access).

## What you build on, and a newer platform

What your folder, page and programs use:

| What | Described in |
| --- | --- |
| The API under `/api/v1/` | [Editing API](../contracts/openapi-editing.json) |
| `GET /workspace/delivery.json` | [Its schema](../contracts/schemas/workspace-delivery.schema.json) |
| The extension folder: `extension.css`, `extension.js` with `configure` and `mounted` | [Extend the Workspace page](hosted-foundation.md#extend-the-workspace-page) |
| The Workspace's configuration, events and theme properties | the Workspace's [guide to embedding](https://github.com/linked-archi/workspace/blob/main/docs/embedding.md) |
| The service's settings | [Hosted foundation](hosted-foundation.md) |

The platform has no releases yet. Its image is built from a commit of this repository, with the Workspace of
the commit that `config/runtime.env` names, and the Editing API's description is a draft. A route or a payload
changes in the same commit as its description in `contracts/`.

To take a newer platform: make a [backup](hosted-foundation.md#back-up-and-restore), update the checkout, run
`make hosted-image`, and `docker compose up --wait` in your copy. The platform's container is made again from the
new image; the service brings the database's tables up to date when it starts, and the models and data stay in
their volumes. `delivery.json` then names the new Workspace version. Reload your pages and look at your screens.
