# Changelog

What changes for those who run the platform, work in it or build on it.
[Releases and compatibility](docs/releases.md) says what the version numbers mean and how to take a release.

## Unreleased

The first release is the hosted service, the platform that people sign in to: one image, which also holds the
Workspace, and a starter that runs the image on one computer. The [upload prototype](docs/local-development.md) stays
in the repository and is not part of a release.

### Added

- **Sign-in through your identity provider**, with OpenID Connect. Signing out ends the session at the provider too.
  See [Run with your issuer and database](docs/hosted-foundation.md#run-with-your-issuer-and-database).
- **Workspaces, members and roles.** A member is a viewer, analyst, editor, curator or administrator. Administrators
  invite people with a link, and decide which models and which parts of a model each member reads and changes. See
  [Manage members and model access](docs/hosted-foundation.md#manage-members-and-model-access).
- **Changes with a review.** The platform validates a change with the rules of the metamodel, and a curator sees what
  it changes before publishing it. See [Enable hosted editing](docs/hosted-foundation.md#enable-hosted-editing).
- **Versions, branches and History.** A published version never changes. A merge asks for a choice where both sides
  changed the same thing. History shows what each version changed, who proposed it and who published it. See
  [Read a branch's History](docs/hosted-foundation.md#read-a-branchs-history).
- **Metamodels of your own.** ArchiMate 4.0 and 3.2 are built in. An administrator extends one in the
  [Metamodel Studio](https://github.com/linked-archi/metamodel-studio), which the Workspace opens, and puts models on
  the extension. See
  [Publish a metamodel set for a workspace](docs/hosted-foundation.md#publish-a-metamodel-set-for-a-workspace).
- **Work through a Git host.** The platform delivers the published versions of a model to a repository, and takes a
  commit made with [la-gram](https://github.com/linked-archi/la-gram) as a change to review. See
  [Connect a hosted Git repository](docs/hosted-foundation.md#connect-a-hosted-git-repository).
- **Keys for programs.** A program reads models and proposes changes through the
  [Editing API](contracts/openapi-editing.json). It never publishes them. See
  [Give a program a key](docs/hosted-foundation.md#give-a-program-a-key).
- **Your name, colours and screens** in the Workspace, or the Workspace in a page of your own. See the
  [Integrator's guide](docs/integrators-guide.md).
- **A choice of store.** The platform keeps the models in Git repositories of its own or in an
  [RDF4J](https://rdf4j.org) server. See
  [Back up and restore](docs/hosted-foundation.md#back-up-and-restore) for where all of an installation's data is.

### Good to know

- **The Editing API can still change.** Its description is a draft until version 1.0.0.
  [Version numbers](docs/releases.md#version-numbers) says how a release tells you that it changed.
- **Work through a Git host needs a la-gram with the platform's kernel**, 0.1.14. The first la-gram release with it
  will be 0.7.0, which is not there yet. la-gram 0.6.0 has an earlier kernel. Until 0.7.0, use la-gram's
  [alpha](https://app.linked.archi/la-gram-alpha/), which is built from its `main` branch.
- **What the release was tested with:** PostgreSQL 18.7, RDF4J 6.1.0, Keycloak 26.8.3 as the starter's identity
  provider, la-gram's `main` branch at
  [`53047b4`](https://github.com/linked-archi/la-gram/commit/53047b41fdbd6c32fde6d091a3bd6de300047583), and
  Metamodel Studio 0.3.4.
