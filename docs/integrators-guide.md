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

You need Docker with Compose 2.24.4 or later, and the ports 8080 and 8081 free.

1. Download the starter of a release and unpack it.
    [Start a new installation](releases.md#start-a-new-installation) has the commands, up to the `cd` into the
    folder. The folder is yours to change. It names the platform's image and does not build it, so you need no
    checkout of this repository.
2. In the folder, start it and write the sample registry:

    ```sh
    docker compose up --wait
    docker compose run --rm registry
    ```

    The first command downloads the images, and returns once the platform answers, about twenty seconds after the
    images are there. The second writes the tenant, the workspace, the accounts' roles and the sample model's
    place; run again, it writes nothing.

3. Open <http://localhost:8080/workspace/> and sign in as `alex` (password `alex`), the workspace's
    administrator, or as `sam` (`sam`), an editor. **Sign out** at the end of the Workspace's bar also signs out
    of the identity provider, so the other account can sign in with the same browser.

The Workspace opens the sample model, *Acme online shop*, under the name *Acme Architecture*, with a screen
of the installation's own, **Guidelines**, in its bar. `docker compose down` stops everything and keeps the
data; `docker compose down --volumes` removes it, and the next start begins again with the sample model.

To try a change that no release has yet, [build the image](../examples/starter/README.md#run-it) in a checkout of
this repository, and work in a copy of `examples/starter/`.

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
export COMPOSE_FILE=compose.yaml:own-ui/compose.yaml
docker compose up --wait
docker compose run --rm registry
```

On Windows, a semicolon stands between the two file names.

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
- **More than one model.** The page opens the model that its address names, as in `/portal/?model=shop`, and the
  sample model without one. It gives the Workspace a function as `modelAddress`, which returns such an address. The
  model's name in the Workspace's bar then opens a list of the models that the account can read. A browser that has
  to sign in first comes back to `/portal/`, and so to the sample model.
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
account's `actorId`, which the account's own reviews carry as `authorId`. So that a page can say who is signed
in, it gives the `name` that other members see, and the address as `email` when the identity provider verified
one. An account can have neither. A page can also let people choose their name and the model that opens first
([Names and personal settings](hosted-foundation.md#names-and-personal-settings)). A key never goes into a browser.

## Make the installation yours

- **Your model**, **more accounts** and **your identity provider**: *Make it yours* in the
  [starter's README](../examples/starter/README.md#make-it-yours).
- **The service's settings**, its data and its address:
  [Run the service's image](hosted-foundation.md#run-the-services-image). An installation serves HTTPS, behind
  a reverse proxy, and leaves out the starter's `secure: false` for the session cookie.
- **Members, roles and access to models**:
  [Manage members and model access](hosted-foundation.md#manage-members-and-model-access).

## What you build on, and a newer platform

[Releases and compatibility](releases.md) lists [the parts of the platform](releases.md#what-you-build-on) that your
folder, your page and your programs use. It says how the version numbers tell you that one of them changed, and how to
take a newer platform. After that, `delivery.json` names the new Workspace version. Reload your pages and look at your
screens.

The Editing API's description is a draft until version 1.0.0. A route or a payload changes in the same commit as its
description in `contracts/`. So the description that fits your release is the one at the tag of that release.
