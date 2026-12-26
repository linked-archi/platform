# Working on linked-archi-platform

The Linked.Archi platform: the hosted service, which signs users in and keeps workspaces, their
members, models and metamodel sets; the model codec through which it reads and writes models; and
the local upload-and-explore prototype with its RDF4J backend. The EA workspace is a repository of
its own ([PD-13](docs/decisions.md#pd-13)); the hosted service serves a pinned build of it.

| Path | Holds |
|---|---|
| `README.md` | what the platform is, how to run it and its checks |
| `CHANGELOG.md`, `RELEASING.md` | what changed for those who run the platform, work in it or build on it; how a release is made |
| `docs/` | the published documentation (MkDocs): guides to what runs today, the requirements, the target architecture and the [decision register](docs/decisions.md) (PD-n) |
| `hosted/` | the hosted service: Spring Boot, OIDC sign-in, PostgreSQL with Flyway migrations |
| `app/` | the upload prototype's API and workers, and `editing/`: the Git and RDF4J model stores, change sets and review that the hosted service builds on |
| `model-codec/` | the Node program the server runs to read, validate, merge and serialize models with the kernel |
| `ui/` | the upload prototype's Vue app, the standalone graph explorer and the view packages |
| `contracts/`, `config/` | the OpenAPI descriptions, JSON Schemas and synthetic examples; the dependency, qualification and runtime pins |
| `containers/`, `examples/` | the container builds, among them the hosted service's image; the starter, which runs that image on one computer with a database, a development sign-in and a sample model |
| `scripts/`, `fixtures/`, `*/src/test/` | the verification and qualification scripts, synthetic fixtures, and the tests, which are its executable specification |

[Repository and runtime](docs/repository.md) has the full map, the processes and the ports.

## Principles and conventions

- **The kernel holds the model logic** ([PD-07](docs/decisions.md#pd-07),
  [PD-14](docs/decisions.md#pd-14)). Reading, validating, merging and serializing a model, and minting
  its IRIs, are done by `@linked.archi/kernel`, which `model-codec/` pins exactly. Don't write a model
  rule again in Kotlin or in a script: the two would drift. Fix model logic in the kernel, release it,
  and pin the new version here.
- **Every mutation is a change set** ([PD-08](docs/decisions.md#pd-08)): added and removed triples
  against a base version. The server never takes a whole model as an edit.
- **Graphs by manifest** ([PD-06](docs/decisions.md#pd-06)). Stored contexts are the platform's, and a
  manifest maps each to its role and logical IRI. Nothing guesses a graph IRI.
- **Access by workspace role** ([PD-11](docs/decisions.md#pd-11)). The server checks the account's role
  in the workspace before a route reads or writes.
- **Pinned and checked.** Versions are pinned exactly: the kernel in `model-codec/`, the converters'
  release and the adapters in `config/`, container images by digest in `config/runtime.env`, Gradle by
  its wrapper's checksum, the Python tools in `requirements-*.txt`. Moving one is a change of its own,
  with the qualification that covers it.
- **Contracts.** `contracts/` describes the HTTP APIs and the shared data structures. A route or a
  payload changes together with its description.
- **Synthetic data only.** Fixtures, examples, tests and documentation use synthetic models. Real
  model data, credentials and proprietary notes stay out of the repository; credentials belong in the
  deployment's secret storage.
- **Clean room** ([PD-03](docs/decisions.md#pd-03)). Nothing is taken from another product: no code, UI
  text, documentation, data, icons, screenshots or visual design.
- **The documentation says what runs.** *Running today* describes what is built and can be run;
  *Planned platform* holds requirements and proposals. A planned component is never presented as
  built, and passing synthetic tests is not presented as meeting a production requirement.
- **Decisions** are entries in the [decision register](docs/decisions.md). A new one takes the next
  PD number; a changed one is a new entry that supersedes the old, which stays.
- **Comments** say why, and name the decision (PD-n) or the requirement (`MOD-02`, `TEN-03`, …) behind
  a choice.
- **No working notes.** Don't add `.agents/`, `.kiro/`, `todo/`, plan or task-list files. `.local/` is
  ignored by Git and holds builds, staging and run evidence only.

## Running

JDK 25, Docker with Compose v2, Python 3, and Node 22.12 or later on the 22.x line, or Node 24 or later.

- `./gradlew :app:test`: the app's tests. `make qualify-hosted-foundation`: the hosted service's tests
  and its JAR, against a disposable PostgreSQL and a loopback OIDC test issuer.
- `make up`, then `npm run setup` and `npm run dev`: the upload prototype with RDF4J, at
  <http://127.0.0.1:5174/>. `make stop` stops it and keeps its data.
- `make build-model-codec` builds the model codec into `model-codec/dist/`.
- `make hosted-image` builds the hosted service's image, which `examples/starter/` runs with Compose: a
  change to the service's settings, its start or its packaging is tried there too. `make verify-starter`
  builds it, runs the starter as its README says, alone and with `own-ui/`, and checks it over HTTP. It also
  runs the commands of [Back up and restore](docs/hosted-foundation.md#back-up-and-restore) as they are written.
- `make release-files VERSION=0.0.0-SNAPSHOT` makes the files of a release in `.local/release/` and publishes nothing:
  the image for amd64 and arm64, and the starter that names it. [RELEASING.md](RELEASING.md) says how a release is made.
- `make qualify-…`: the hosted qualification runs. They exercise the la-gram, Metamodel Studio and
  Workspace builds named by environment variables; [Hosted foundation](docs/hosted-foundation.md) and
  [Branch interoperability](docs/branch-interoperability.md) say what each one covers and needs.
- `make docs`: the documentation site at <http://127.0.0.1:8000/>.

## Finishing a change

1. **Tests.** `./gradlew :app:test :app:shadowJar` and `make qualify-hosted-foundation`; for `ui/`,
   `npm run build`, `npm test`, `npm run check:boundaries` and `npm run test:browser`. A fixed bug gets
   a test that fails without the fix.
2. **Qualification**, when the change touches what a `make qualify-…` run covers: models and metamodel
   sets, editing and review, Git, the Workspace delivery, a kernel upgrade, converters or rules. A plain
   Gradle build is not rule qualification; `make qualify-rules` is.
3. **Contracts.** `make verify-contracts`.
4. **Documentation.** `README.md` when what the platform offers or how it is run changes; the guide in
   `docs/` that describes the feature; [Repository and runtime](docs/repository.md) when ownership,
   routes, ports or storage change; a decision in the register. Then `make docs-build`, which is
   strict: a warning fails it.
5. **Changelog.** A change that matters to those who run the platform, work in it or build on it adds a line under
   *Unreleased* in `CHANGELOG.md`, written for them. If they have something to do, the line goes under *To do when
   upgrading*. [Releases and compatibility](docs/releases.md#what-you-build-on) lists the parts that they build on
   ([PD-26](docs/decisions.md#pd-26)).

GitHub CI runs the app's tests and JAR, `make qualify-hosted-foundation`, `make verify-contracts` and
`make docs-build` on pull requests and on pushes to `main`, and beside them `make verify-starter` and
`make verify-app-image`, which builds the app inside its image, where there is no Node. A pull request that changes what
a release is made or tested with also runs the Release workflow, which then publishes nothing.
After every push to `main`, the Documentation workflow publishes the site on GitHub Pages at
<https://linked-archi.github.io/platform/>. When a push to `main` changes a Gradle build file, the
Dependency graph workflow tells GitHub which Java libraries the app's and the hosted service's JARs
hold, so that Dependabot alerts cover them: GitHub does not read Gradle builds.
