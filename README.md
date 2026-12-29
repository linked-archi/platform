# Linked.Archi Platform

The platform keeps an organisation's architecture models in one place, so that people and programs can work on them
together. It signs people in with the organisation's identity provider and checks every change against the model's
metamodel. A curator reviews the change and publishes it as a new version of the model. Programs use the same models
through an HTTP API.

People work in the [Linked.Archi Workspace](https://github.com/linked-archi/workspace), which the platform serves: an
app with an inventory, fact sheets, diagrams, reports and reviews. The models are RDF, on the
[Linked.Archi metamodels](https://meta.linked.archi/).

**[Documentation](https://linked-archi.github.io/platform/)** ·
[Releases](https://github.com/linked-archi/platform/releases) ·
[Starter](examples/starter/README.md) ·
[Integrator's guide](docs/integrators-guide.md) ·
[Editing API](contracts/openapi-editing.json) ·
[Issues](https://github.com/linked-archi/platform/issues)

**Status:** the platform is released, and still changes. Until version 1.0.0, you may have to do something when you take
a new release. [Releases and compatibility](docs/releases.md) says how the version number tells you, and the
[changelog](CHANGELOG.md) lists what changed.

## What it does

- **Sign-in with the accounts people have.** The platform uses your identity provider through OpenID Connect. Signing
  out ends the session at the provider too.
- **Workspaces, members and roles.** A workspace holds models and has members, each a viewer, analyst, editor, curator
  or administrator. Administrators invite people with a link, and decide which models and which parts of a model each
  member reads and changes.
- **Changes with a review.** An editor changes a draft in the Workspace and submits it. The platform validates the
  change with the rules of the metamodel, and a curator sees what it changes before publishing it. An administrator
  can also let editors publish their own changes.
- **Versions, branches and History.** A published version never changes. Work can go on in branches, and a merge asks
  for a choice where both sides changed the same thing. History shows what each version changed, who proposed it and
  who published it.
- **Metamodels of your own.** ArchiMate 4.0 and 3.2 are built in. An administrator extends one in the
  [Metamodel Studio](https://github.com/linked-archi/metamodel-studio), publishes the extension on the platform and
  puts models on it.
- **Work through Git.** A model can be connected to repositories on a Git host. The platform delivers the published
  versions there, and takes a commit made with [la-gram](https://github.com/linked-archi/la-gram) as a change to
  review.
- **Programs with a key.** An import or an agent gets an identity of its own in a workspace. It reads models and
  proposes changes, and it never publishes them.
- **Your name, colours and screens.** An installation gives the Workspace its own look and adds screens to it, or shows
  the Workspace in a page of its own.

## Try it

You need Docker with Compose v2, and the ports 8080 and 8081 free. These commands download the starter of a release and
run it:

```sh
version=0.1.2
curl -fL "https://github.com/linked-archi/platform/releases/download/v$version/linked-archi-starter-$version.tar.gz" | tar -xz
cd "linked-archi-starter-$version"
docker compose up --wait
docker compose run --rm registry
```

The last command writes the sample organisation. Then open <http://localhost:8080/workspace/> and sign in as `alex` with
the password `alex`. This is the [starter](examples/starter/README.md): the platform on one computer, with a database,
an identity provider with two accounts and a sample model. It is an example to copy, and its passwords are for
development only.

[Start a new installation](docs/releases.md#start-a-new-installation) also checks the download. In a checkout of this
repository, the starter runs an image that [you build there](examples/starter/README.md#run-it).

## Run an installation

An installation is the platform's image with a PostgreSQL database, your identity provider and a volume for the models,
behind an HTTPS reverse proxy. The models can also be kept in an [RDF4J](https://rdf4j.org) server.

| To | Read |
| --- | --- |
| run the image with your database, your identity provider and your address | [Run the service's image](docs/hosted-foundation.md#run-the-services-image) |
| bring in a model, and let members change it | [Add a model to a workspace](docs/hosted-foundation.md#add-a-model-to-a-workspace), [Import a canonical model](docs/hosted-foundation.md#import-a-canonical-model), [Enable hosted editing](docs/hosted-foundation.md#enable-hosted-editing) |
| manage members, and keys for programs | [Manage members and model access](docs/hosted-foundation.md#manage-members-and-model-access), [Give a program a key](docs/hosted-foundation.md#give-a-program-a-key) |
| connect a Git host | [Connect a hosted Git repository](docs/hosted-foundation.md#connect-a-hosted-git-repository) |
| back up the data, and restore it | [Back up and restore](docs/hosted-foundation.md#back-up-and-restore) |
| add your name, your screens, a page of your own or a program | [Integrator's guide](docs/integrators-guide.md) |
| take a newer platform | [Releases and compatibility](docs/releases.md) |

## The upload prototype

The repository also holds a prototype for trying out how models are converted and explored. It runs on one computer. It
converts ArchiMate Model Exchange, BPMN and PlantUML files to RDF, validates them, stores them in RDF4J, and shows them
as a relationship graph, capability maps and reports. It has no sign-in and is for test models only, and it shares no
models with the hosted service.

[Local development](docs/local-development.md) says what the prototype needs and how to start it. Its two parts have
guides of their own: the [app in the browser](ui/README.md) and the [API with its workers](app/README.md). The packages
that draw its graphs, capability maps and reports are [published on npm](docs/npm-releases.md).

## Work on the platform

You need JDK 25, Docker with Compose v2, Python 3, and Node 22.12 or later on the 22.x line, or Node 24 or later.
[Repository and runtime](docs/repository.md) maps the folders, the processes and the ports, and [AGENTS.md](AGENTS.md)
has the rules for a change. The main checks are:

| Command | What it checks |
| --- | --- |
| `./gradlew :app:test :app:shadowJar` | the model stores, editing and review, and the prototype's API |
| `make qualify-hosted-foundation` | the hosted service, against a disposable database and identity provider |
| `make verify-starter` | the starter, on the hosted service's image, which it builds first |
| `make verify-contracts` | the API descriptions and schemas |
| `make docs-build` | the documentation; a warning fails it |

[CI](.github/workflows/ci.yml) runs them on every pull request and on every push to `main`, together with
`make verify-app-image`, which tests the prototype's app inside its image. [RELEASING.md](RELEASING.md) says how a
release is made. The longer `make qualify-…` runs also need
builds of other Linked.Archi tools: [Hosted foundation](docs/hosted-foundation.md) and
[Branch interoperability](docs/branch-interoperability.md) say what each one covers.

## Documentation

The site is at <https://linked-archi.github.io/platform/>. It is built from `docs/` after every push to `main`, so it
can describe something that the latest release does not have yet. `make docs` serves it on your computer at
<http://127.0.0.1:8000/>.

It keeps what runs today apart from what is planned. The [requirements](docs/requirements.md) and the
[target architecture](docs/architecture.md) describe a larger platform: connectors that fetch models on a schedule,
catalogues of queries and visualizations, and a read-only MCP service for AI clients. The
[decision register](docs/decisions.md) gives the reasons for what was built.

## Security

[SECURITY.md](SECURITY.md) says how to report a vulnerability. Please do not open a public issue for it.

## Licence

The platform is under the [Apache License, Version 2.0](LICENSE). [NOTICE](NOTICE) says where a build lists the work of
others that it holds.
