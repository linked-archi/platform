# Linked.Archi Platform

The platform keeps an organisation's architecture models in one place, so that people and programs can work on them
together. It signs people in with the organisation's identity provider and checks every change against the model's
metamodel. A curator reviews the change and publishes it as a new version of the model. Programs use the same models
through an HTTP API.

People work in the [Linked.Archi Workspace](https://github.com/linked-archi/workspace), which the platform serves: an
app with an inventory, fact sheets, diagrams, reports and reviews.

A release of the platform is an image, and a starter that runs it. The releases and the source are on
[GitHub](https://github.com/linked-archi/platform). [Releases and compatibility](releases.md) says how to take a release
and what can change from one to the next.

## Where to start

| You want to | Read |
| --- | --- |
| try the platform on your computer | [Start a new installation](releases.md#start-a-new-installation), [Starter](../examples/starter/README.md) |
| run it for your organisation | [Run the service's image](hosted-foundation.md#run-the-services-image) |
| add your name, colours and screens, or show the Workspace in a page of your own | [Integrator's guide](integrators-guide.md) |
| write a program that reads models or proposes changes | [A program with a key](integrators-guide.md#a-program-with-a-key), [Editing API](../contracts/openapi-editing.json) |
| take a newer platform | [Releases and compatibility](releases.md) |
| change the platform itself | [Repository and runtime](repository.md) |
| know why it is built the way it is | [Decision register](decisions.md) |

## What runs today

### The hosted service

This is the platform that people sign in to. One image holds the service, the Workspace it serves and the program that
reads and validates models. The service needs a PostgreSQL database and an OpenID Connect identity provider, and it keeps
the models in Git repositories of its own or in RDF4J. [Hosted foundation](hosted-foundation.md) describes how to run it
and what each part does:

| Part | Described in |
| --- | --- |
| Signing in and out with your identity provider | [Run with your issuer and database](hosted-foundation.md#run-with-your-issuer-and-database), [Sign-out](hosted-foundation.md#sign-out) |
| Workspaces with members, roles, access to models, and invitations | [Manage members and model access](hosted-foundation.md#manage-members-and-model-access) |
| Models: adding and importing them, and reading any version as RDF | [Add a model to a workspace](hosted-foundation.md#add-a-model-to-a-workspace), [Import a canonical model](hosted-foundation.md#import-a-canonical-model), [Bind published models to workspaces](hosted-foundation.md#bind-published-models-to-workspaces) |
| Changes with validation, a review and publication | [Enable hosted editing](hosted-foundation.md#enable-hosted-editing), [Read a branch's History](hosted-foundation.md#read-a-branchs-history) |
| Branches and merges | [Branch interoperability](branch-interoperability.md), [Resolve a hosted merge conflict](hosted-foundation.md#resolve-a-hosted-merge-conflict) |
| Metamodels of your own | [Publish a metamodel set for a workspace](hosted-foundation.md#publish-a-metamodel-set-for-a-workspace) |
| Work through a Git host, with la-gram | [Connect a hosted Git repository](hosted-foundation.md#connect-a-hosted-git-repository) |
| Keys for programs | [Give a program a key](hosted-foundation.md#give-a-program-a-key) |
| The Workspace's page, and an extension of it | [Serve a pinned Workspace build](hosted-foundation.md#serve-a-pinned-workspace-build), [Extend the Workspace page](hosted-foundation.md#extend-the-workspace-page) |
| Backups | [Back up and restore](hosted-foundation.md#back-up-and-restore) |

### The upload prototype

This is a separate prototype for trying out how models are converted and explored. It runs on one computer. It converts
ArchiMate Model Exchange, BPMN and PlantUML files to RDF, validates them, stores them in RDF4J, and shows them as a
relationship graph, capability maps and reports. It has no sign-in and is for test models only, and it shares no models
with the hosted service.

[Local development](local-development.md) starts it. The [Vue workspace guide](../ui/README.md) describes its app in the
browser, and [Backend and API](../app/README.md) its API and workers.

## What is planned

The [requirements](requirements.md) and the [target architecture](architecture.md) describe a larger platform:
connectors that fetch models on a schedule, catalogues of queries, visualizations and rules, and a read-only MCP service
for AI clients. The pages under *Planned platform* are requirements and proposals, not a description of what runs.
