# Changelog

What changes for those who run the platform, work in it or build on it.
[Releases and compatibility](docs/releases.md) says what the version numbers mean and how to take a release.

## Unreleased

### To do when upgrading

- **Allow the scope `profile` for the platform's client**, if your identity provider limits the scopes of a client. The
  platform now asks for it at sign-in, to learn people's names, and a provider can refuse a sign-in that asks for a
  scope that is not allowed. Most providers allow it from the start. To do without names, set
  `spring.security.oauth2.client.registration.platform.scope` to `openid,email`.

### Added

- **Names of people.** Reviews, versions and shared report definitions now carry the name of the person who made them,
  as `authorName`, and the list of members shows it beside the address. The name comes from your identity provider at
  the next sign-in, and an account can choose another one. Members never see each other's address. The pages of the
  Workspace do not show the names yet.
- **Personal settings.** Each account can choose the model that opens first and a format for dates and numbers, with one
  request to the Editing API. See [Names and personal settings](docs/hosted-foundation.md#names-and-personal-settings).
- **Searches.** An account keeps searches for a model and shares them with everybody who reads that model, with requests
  to the Editing API. A search keeps its identifier when it is changed, so an address that holds the identifier stays
  valid. The pages of the Workspace do not use the searches yet. See
  [Keep and share searches](docs/hosted-foundation.md#keep-and-share-searches).
- **Report definitions of your own.** An account keeps report definitions for a model that nobody else reads, whatever
  its role, and can share one of them with everybody who reads that model. The sharing can stop again, and then the
  definition is its author's own as before. All of this is done with requests to the Editing API. The pages of the
  Workspace still keep a person's own reports in the browser. See [Keep and share report
  definitions](docs/hosted-foundation.md#keep-and-share-report-definitions).

### Changed

- **An analyst can share a report.** Until now, only an editor, a curator or an administrator could add one under
  **Reports → Shared reports**. An analyst also removes the reports that they shared. The same holds for a service
  principal with the analyst role.

## 0.1.4 — 2026-12-30

An administrator can turn editing on for a model, or remove a model, on the screen, and a model can get another name.
There is nothing to change in your installation: take the release as an
[upgrade](docs/releases.md#upgrade-an-installation).

### Added

- **Turn editing on from the Workspace.** An administrator of a workspace can turn editing on under **Administration →
  Models** for a model that an operator has imported, without SQL. If the model was open to every member, each of them
  keeps access to it, and those whose role allows it can change it. A page of your own can do the same with one request.
- **Remove a model from the Workspace.** The same list has a button that removes a model, which hides it from everybody.
  The platform keeps its data, and an operator can bring it back. See [Turn editing on, or remove a
  model](docs/hosted-foundation.md#turn-editing-on-or-remove-a-model).
- **Rename a model.** Everybody who can change a model can give it another name, with **Rename** on Home. The new name
  is a change like any other, so other people see it once it has been published.

### Fixed

- **The form says when a reverse proxy refuses a model as too large.** Until now it said that the platform did not say
  whether it added the model, and that you can send it again, which did not help.

### Good to know

- **The release adds columns to the database.** You can go back to 0.1.3 without a backup. 0.1.3 does not know that a
  model was removed, so it shows the model again to those who had access. When it starts, it writes one warning to its
  log, because the database is newer than it expects.
- **Work through a Git host still needs a newer la-gram than its release 0.6.0**, which has an earlier kernel than the
  platform. Until la-gram 0.7.0 is released, use its [alpha](https://app.linked.archi/la-gram-alpha/), which is built
  from its `main` branch.
- **What the release was tested with:** PostgreSQL 18.7, RDF4J 6.1.0, Keycloak 26.8.3 as the starter's identity
  provider, Metamodel Studio 0.3.4, and la-gram's `main` branch at
  [`fa4586c`](https://github.com/linked-archi/la-gram/commit/fa4586c2cbf0cc478bdc78ecc06b9a7d834f3f53), which has the
  platform's kernel, 0.1.17.

## 0.1.3 — 2026-12-30

An administrator can add a model on the screen, from a file or as an empty model. Take the release as an
[upgrade](docs/releases.md#upgrade-an-installation). If a reverse proxy stands in front of your platform, check its
limits first: see *Good to know*.

### Added

- **Add a model from the Workspace.** An administrator of a workspace can now add a model under **Administration →
  Models**, from a file or as an empty model, without the import program and without SQL. The platform checks the
  model, and the form shows what breaks a rule if it refuses it. The administrator chooses who can open the model:
  every member, or only the administrator's own account. A page of your own can do the same with one request to the
  Editing API. A reverse proxy in front of the platform has to let requests of up to 48 MiB through and wait 120
  seconds for the answer. See [Add a model to a workspace](docs/hosted-foundation.md#add-a-model-to-a-workspace).
- **Access to all models at once.** In a workspace with more than one model, the form of a member or an invitation has
  one choice that gives access to every model that the workspace has at that time.
- **CSV files with semicolons.** The Workspace imports CSV files with semicolons or tabs between the cells, as Excel
  saves them in most of Europe.
- **Two settings for models.** `linked-archi.models.codec-memory` limits the memory of one run of the model codec, and
  `linked-archi.models.new-models` names the store for new models in an installation that has both.

### Changed

- **The model codec has limits for its memory.** One run can use 1,024 MB, unless you set another limit, and at most two
  runs work at the same time. Until now the platform set no limit, so a few large models could take the memory of the
  whole computer. See [Limits of a model](docs/hosted-foundation.md#limits-of-a-model).
- **A model that is too large says so.** When the check of a change runs out of time or memory, the answer is 422
  `model_too_large` with the reason. Until now it was 503, without one.
- **Exported CSV files open in Excel with the right letters.** They now start with a byte order mark, which Excel needs
  to read accented letters. A program that reads these files has to skip the mark.

### Good to know

- **A reverse proxy can refuse a model before the platform sees it.** nginx, for example, lets 1 MiB through unless you
  set `client_max_body_size`. Until you raise the limit, larger models cannot be added on the screen. The form then says
  that the platform did not say whether it added the model, and sending it again does not help. Everything else works
  as before.
- **You can go back to 0.1.2 without a backup.** The tables of the database and the kernel, 0.1.17, are the same. The
  models that you have added stay, and 0.1.2 reads and changes them like the others.
- **Work through a Git host still needs a newer la-gram than its release 0.6.0**, which has an earlier kernel than the
  platform. Until la-gram 0.7.0 is released, use its [alpha](https://app.linked.archi/la-gram-alpha/), which is built
  from its `main` branch.
- **What the release was tested with:** PostgreSQL 18.7, RDF4J 6.1.0, Keycloak 26.8.3 as the starter's identity
  provider, Metamodel Studio 0.3.4, and la-gram's `main` branch at
  [`f59049e`](https://github.com/linked-archi/la-gram/commit/f59049ef7a9da92627feca3e24b9c982e5c28481), which has the
  platform's kernel, 0.1.17.

## 0.1.2 — 2026-12-29

You can open another model from the top bar, and save several times in la-gram before you submit. There is nothing to
change in your installation: take the release as an [upgrade](docs/releases.md#upgrade-an-installation).

### Added

- **A list of your models, behind the model's name in the top bar.** It has all the models that you can read, under
  the names of their workspaces, and opens the one that you choose. If the Workspace is in a page of your own, give
  it the function `modelAddress` to have the list there too. See [Embed the Workspace in a page of your
  own](docs/hosted-foundation.md#embed-the-workspace-in-a-page-of-your-own).
- **The names of the models in the Editing API.** The list of a workspace's models has the `names` that each model
  gives itself.

### Changed

- **`/workspace/` opens a model that you can read.** If you cannot read the model that the settings name, you get
  the first one that you can read. Until now, the answer was that the page was not found.

### Fixed

- **You can save several times in la-gram before you submit.** la-gram makes a commit with every save, but the platform
  accepted only one new commit on a working branch. It now takes all commits after the published version as one change.
  You can also save again while your review waits, and submit that work once the reviewed version is published to Git.
  If another change is published while you work, the platform asks you to merge the published branch into the working
  branch in Git.
- **An element that you keep in a merge keeps its custom properties.** One side deletes an element and the other side
  changes it, for example its name. When you chose the changed element, it came back without its custom properties,
  and nothing said so. It now comes back with them.
- **When you delete an element in a diagram, the boxes inside its box stay there and are inside nothing.** Until now,
  they still said that they were inside the deleted box.

### Good to know

- **A model is listed by its identifier until its next change is published**, because earlier releases did not
  record the names. Only the model that you have open is listed by its name at once. A change that was proposed
  before the upgrade does not record the names either.
- **The kernel is newer: 0.1.17.** Its metamodel files are the same as those of 0.1.16, and so are the tables of the
  database. You can go back to 0.1.1 without a backup, even after someone has published a version of a model with this
  release. Going back to 0.1.0 needs a backup once someone has published, as it does from 0.1.1.
- **A merge with conflicts that is open during the upgrade may have to start again**, because the newer kernel can find
  other conflicts between the same versions.
- **Work through a Git host still needs a newer la-gram than its release 0.6.0**, which has an earlier kernel than the
  platform. Until la-gram 0.7.0 is released, use its [alpha](https://app.linked.archi/la-gram-alpha/), which is built
  from its `main` branch.
- **What the release was tested with:** PostgreSQL 18.7, RDF4J 6.1.0, Keycloak 26.8.3 as the starter's identity
  provider, Metamodel Studio 0.3.4, and la-gram's `main` branch at
  [`f59049e`](https://github.com/linked-archi/la-gram/commit/f59049ef7a9da92627feca3e24b9c982e5c28481), which has the
  platform's kernel, 0.1.17.

## 0.1.1 — 2026-12-29

Corrections to 0.1.0, and a newer kernel. There is nothing to change in your installation: take the release as an
[upgrade](docs/releases.md#upgrade-an-installation).

### Changed

- **Administration names its workspace in its title**, so you see whose members, keys and metamodels you manage.
- **An open form no longer hides the buttons in *Members and access*.** **Add member** and **Invite by e-mail** stay
  above the lists, and a form opens right below them. When you close it, you are back at the row that you came from.
  *Service principals* works in the same way.

### Fixed

- **Deleting one of two relationships between the same elements no longer hides the other from a report.** For example,
  an application has a read access and a write access to the same data object. When you delete one of them, the report
  *What is affected if this element changes?* still lists the application. The same is true for a merge in which one
  side deletes a relationship and the other side draws a second one. In a model that lost such a connection with 0.1.0,
  the Workspace shows it again. To put it back into the stored model, which programs read, delete the relationship that
  is left and draw it again.
- **A merge no longer gives a line in a diagram one end from each side.** When one side reconnects the start of a line
  and the other side its end, the merge asks for a choice.
- **The link of an invitation leaves the screen when you revoke the invitation.**

### Good to know

- **The kernel is newer: 0.1.16.** The tables of the database are the same. After someone has published a version of a
  model with this release, going back to 0.1.0 needs a backup, as
  [Go back to the release before](docs/releases.md#go-back-to-the-release-before) says.
- **A merge with conflicts that is open during the upgrade may have to start again**, because the newer kernel can find
  other conflicts between the same versions.
- **Submit your work after one save in la-gram.** As in 0.1.0, the platform accepts only one new commit on a working
  branch, and every **Save to Git** in la-gram makes a commit. After a second one, **Submit Git changes for review**
  ends with "The Git commit must follow the base version's Git commit." Your work is still on the branch and in
  la-gram. If another change was published on the branch since you opened the model, make your changes again on the
  published version, because the last step below would take that change back. Otherwise, you can submit your work in
  this way until the next release corrects the fault:
    1. Keep the model open in la-gram, and delete the working branch on the Git host.
    2. Start the working branch again at the published version's commit. If your installation sets
       `start-working-refs`, a curator or an administrator does this with **Publish to Git** on the *Review* screen.
    3. Click **Save to Git** in la-gram. It says that the file changed in the repository. Choose
       **Overwrite it on …**, which puts all your changes into one commit. Then submit that commit.
- **Work through a Git host needs a newer la-gram than its release 0.6.0**, which reads and writes models with an
  earlier kernel than the platform. Until la-gram 0.7.0 is released, use its
  [alpha](https://app.linked.archi/la-gram-alpha/), which is built from its `main` branch.
- **What the release was tested with:** PostgreSQL 18.7, RDF4J 6.1.0, Keycloak 26.8.3 as the starter's identity
  provider, Metamodel Studio 0.3.4, and la-gram's `main` branch at
  [`f7c2a9e`](https://github.com/linked-archi/la-gram/commit/f7c2a9e541079e55bf1eafc45b1cda338b388e57), which has the
  platform's kernel, 0.1.16.

## 0.1.0 — 2026-12-28

The first release. It is the hosted service, the platform that people sign in to: one image, which also holds the
Workspace, and a starter that runs the image on one computer. The [upload prototype](docs/local-development.md) stays
in the repository and is not part of a release.

[Start a new installation](docs/releases.md#start-a-new-installation) has the commands that run the release on your
computer. An installation whose image you built from the repository takes the release as an
[upgrade](docs/releases.md#upgrade-an-installation).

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
- **Work through a Git host needs a newer la-gram than its release 0.6.0**, which reads and writes models with an
  earlier kernel than the platform. Until la-gram 0.7.0 is released, use its
  [alpha](https://app.linked.archi/la-gram-alpha/), which is built from its `main` branch.
- **Deleting one of two relationships between the same elements can hide the other from a report.** For example, an
  application has a read access and a write access to the same data object. Both share one direct connection in the
  model, and deleting either access removes it. The report *What is affected if this element changes?* then leaves the
  application out, although it still has the other access. A merge can have the same effect. Until the next release
  corrects this, delete the relationship that is left and draw it again.
- **What the release was tested with:** PostgreSQL 18.7, RDF4J 6.1.0, Keycloak 26.8.3 as the starter's identity
  provider, Metamodel Studio 0.3.4, and la-gram's `main` branch at
  [`53047b4`](https://github.com/linked-archi/la-gram/commit/53047b41fdbd6c32fde6d091a3bd6de300047583), which has the
  platform's kernel, 0.1.14.
