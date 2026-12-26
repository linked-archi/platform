# Maintaining the documentation

The site is built with MkDocs Material. Edit Markdown in `docs/`; the changelog and the READMEs of the starter, the Vue workspace, the backend and the integration harness are also published directly from their canonical locations. There is no second hand-maintained copy of them.

## Run and build

From the root of the repository:

```sh
make docs-setup    # Create .local/docs-venv and install pinned documentation tools
make docs          # Start at port 8000; try the next port if busy
make docs-build    # Strict build into .local/docs-site/
```

`make docs` and `make docs-build` also set up the environment if missing. Stop the preview with Ctrl+C. The documentation does not need the API, RDF4J or Node. The preview binds to loopback and is separate from the Vue development server on 5174 and backend on 18082. The launcher checks up to 20 consecutive ports, starting at 8000, and prints the selected URL. To choose a different starting port:

```sh
make docs DOCS_PORT=8100
# Or specify both host and starting port (takes precedence over DOCS_HOST/DOCS_PORT):
make docs DOCS_ADDR=127.0.0.1:8100
```

Versions are pinned in `requirements-docs.txt`. Theme colours use the same navy and teal as the workspace. Fonts use the system defaults; no remote font request is required.

## Publishing

The site is published on GitHub Pages at <https://linked-archi.github.io/platform/>. The [Documentation workflow](../.github/workflows/docs.yml) builds it from `main` after every push and deploys it, and it can also be started by hand from the repository's Actions tab. CI builds the documentation in strict mode on every pull request, so a change that breaks the build cannot be merged.

The workflow sets `DOCS_SITE_URL` to the address that GitHub Pages reports, and `mkdocs.yml` uses it as `site_url`. With that address, the published pages get canonical links, the sitemap lists their full addresses, and the 404 page finds its styles and links under `/platform/`. Without the variable, as in `make docs` and `make docs-build`, the site is built to be served from the root of its host.

If GitHub Pages is not enabled for the repository, with GitHub Actions as its source, the workflow builds the site and a notice in the run says that it was not published.

## Troubleshooting startup

If port 8000 is occupied, `make docs` automatically tries 8001, then 8002, and so on. Existing processes are left running. Open the URL printed by MkDocs, which may differ from the default URL in these guides. If all 20 ports are occupied, choose a different starting port. To identify the listener on macOS:

```sh
lsof -nP -iTCP:8000 -sTCP:LISTEN
```

If another process claims the selected port between the launcher's check and MkDocs starting, rerun `make docs` to select another available port.

The Material theme may print a red notice about future MkDocs 2.0 changes. That notice does not indicate a build failure: this project pins MkDocs 1.6.1. Check the final error or serving URL to determine whether startup succeeded.

## Diagrams

Write Mermaid fences in the page that owns the explanation:

````markdown
```mermaid
flowchart LR
    UI[Vue workspace] --> API[Kotlin API]
    API --> RDF[(RDF4J)]
```
````

`mkdocs.yml` configures the [Material Mermaid integration](https://squidfunk.github.io/mkdocs-material/reference/diagrams/). Diagrams render in the browser; the default Material renderer downloads Mermaid from a CDN, so first-time diagram rendering needs network access. A self-contained offline documentation bundle is not configured. Static site builds validate Markdown/navigation; check rendered diagrams in a browser after changing their syntax.

## Content boundaries

- **Running today** describes what is built and can be run, in three groups: the hosted service, the upload prototype, and development and qualification.
- **Planned platform** contains requirements and proposals, including connectors, catalogs, cloud deployment and MCP integration.
- **Decisions** holds the [decision register](decisions.md), with each decision's status and reasons, and preserves superseded evaluations without presenting them as the selected runtime.

Update [repository and runtime](repository.md), the relevant module guide and the API table when changing ownership, routes, ports, storage or user-visible behaviour. Keep diagrams alongside those pages. Do not present a proposed component as deployed or infer that passing synthetic tests proves every production requirement.

## Build inputs and links

`scripts/docs_hooks.py` adds only `CHANGELOG.md`, `examples/starter/README.md`, `ui/README.md`, `app/README.md` and `integration/README.md` as virtual MkDocs pages. It rewrites links between published Markdown pages while preserving their original repository paths in source. Source-code and sibling-workspace references are displayed as paths in the generated site; they are not broken website links or copied source files.

Only `docs/`, those five files and the contract files listed in `scripts/docs_hooks.py` are published. The contract files are the API descriptions, schemas, a synthetic example manifest and synthetic converter and rule qualification evidence. A link to a contract file that is not in the list is shown as a path. `.local/`, model uploads, Docker volumes, snapshots and sibling/private reference repositories are not build inputs. Keep model data, credentials and proprietary notes out of these public-facing documentation sources. A local build publishes nothing. Only the Documentation workflow publishes the site ([Publishing](#publishing)).

The build uses strict mode. It also refuses a page where a code block, a table or a second paragraph of a numbered step is indented by fewer than four spaces, because the site would number the next step 1 again. Before committing documentation, run `make docs-build`, inspect the changed diagrams, and check that navigation and local links work. Generated HTML remains ignored under `.local/docs-site/`.
