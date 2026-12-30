# Releases and compatibility

A release is a version of the [hosted service](hosted-foundation.md): the platform's image, and a starter that runs it.
This page says what is in a release, how to take one, and what can change from one to the next. The
[changelog](../CHANGELOG.md) lists the changes.

The [documentation site](https://linked-archi.github.io/platform/) describes the branch `main`, so it can describe
something that the latest release does not have yet. To read a page as it was in a release, open the
[repository](https://github.com/linked-archi/platform) at the tag of the release, such as `v0.1.0`.

## What is in a release

The releases are on [GitHub](https://github.com/linked-archi/platform/releases). Each has four parts:

| Part | What it is |
| --- | --- |
| The image `ghcr.io/linked-archi/platform` | The service, the Workspace it serves, and the program that reads and validates models. It runs on amd64 and on arm64 |
| `linked-archi-starter-<version>.tar.gz` | The [starter](../examples/starter/README.md) of that version. Its `compose.yaml` names the image of the release, so it runs without a checkout of the repository |
| `SHA256SUMS` | The checksum of the starter's archive |
| The text of the release | What changed, what you have to do when upgrading, and the image's digest. It also says which kernel and which Workspace build the image holds, and what the release was tested with |

The image has two tags. One is the version, such as `0.1.0`. The other is its first two numbers, such as `0.1`, and it
moves to each fix of that version. There is no tag `latest`, because the service keeps your data and an upgrade can
change the tables of the database. So you choose the version yourself, after a backup.

The text of the release gives the version together with the digest, as `0.1.0@sha256:…`. An installation that names the
image in this way always runs the image that was tested, also when a tag is moved.

The [upload prototype](local-development.md) is not part of a release. The packages that draw its views have
[versions of their own on npm](npm-releases.md).

## Take a release

### Start a new installation

You need Docker with Compose v2, and the ports 8080 and 8081 free. These commands download the starter of a release,
check it and run it on your computer. `version` is the release that you take:

```sh
version=0.1.3
release="https://github.com/linked-archi/platform/releases/download/v$version"
curl -fL -O "$release/linked-archi-starter-$version.tar.gz"
curl -fL -O "$release/SHA256SUMS"
sha256sum --check SHA256SUMS
tar -xzf "linked-archi-starter-$version.tar.gz"
cd "linked-archi-starter-$version"
docker compose up --wait
docker compose run --rm registry
```

On a computer without `sha256sum`, `shasum -a 256 --check SHA256SUMS` does the same.

Then open <http://localhost:8080/workspace/> and sign in as `alex` with the password `alex`. The
[starter's guide](../examples/starter/README.md) says what is in the folder. It is an example to copy, with development
passwords. [Make it yours](../examples/starter/README.md#make-it-yours) says how to give it your model, your accounts
and your identity provider. [Run the service's image](hosted-foundation.md#run-the-services-image) describes an
installation that people use.

### Upgrade an installation

1. Read the text of the release, and of every release between yours and this one. What you have to do yourself is under
   *To do when upgrading*.
2. Make a [backup](hosted-foundation.md#back-up-and-restore).
3. Name the new image where your installation names the old one. In a copy of the starter, that is the line
   `x-platform-image` at the top of `compose.yaml`. The image's name with its digest is in the text of the release.
4. Run `docker compose up --wait`. The service brings its tables up to date when it starts.
5. Look at your screens and pages, and run your programs once. After a release with a newer kernel, an administrator
   also [checks the published metamodel sets](hosted-foundation.md#check-a-set-with-the-installed-kernel).

The service names its version when it starts:

```sh
docker compose logs platform | grep "Starting HostedPlatformAppKt"
```

An installation whose image you built from the repository takes a release with the same steps, if the release is newer
than the commit that you built.

### Go back to the release before

Name the image of the earlier release again and run `docker compose up --wait`. This is safe only while both of these
are true:

- The newer release did not change the tables of the database.
- The kernel of the newer release has the same metamodel files, or nobody has published a version of a model with it.
  The earlier release refuses to read a version that is pinned to newer metamodel files.

Otherwise, [restore](hosted-foundation.md#back-up-and-restore) the backup that you made before the upgrade. What people
did after that backup is lost. The text of a release says whether it changes the tables, and whether you can go back
without a backup.

## Version numbers

Until 1.0.0, the number that moves tells you whether you have to do something:

| The number that moves | What it means for you |
| --- | --- |
| The third, as from 0.1.0 to 0.1.1 | You take the release with the steps above, and what you have built keeps working. The release has fixes, and it can have additions |
| The second, as from 0.1.1 to 0.2.0 | You may have to do something. Either [what you build on](#what-you-build-on) changed so that something of yours can stop working, or the upgrade has a step by hand. The text of the release says which, and what to do |

Version 1.0.0 will declare the API under `/api/v1/` stable. From then on, a change that can break a program moves the
first number, and the changed API gets an address of its own, `/api/v2/`.

## What you build on

The version numbers speak about these parts:

| What | Described in |
| --- | --- |
| The API under `/api/v1/` | [Editing API](../contracts/openapi-editing.json) |
| `GET /workspace/delivery.json`, which says where the Workspace build is | [Its schema](../contracts/schemas/workspace-delivery.schema.json) |
| The addresses for signing in and out: `/oauth2/authorization/platform`, `/login?error`, `POST /logout` with its answer, and `/signed-out` | [Run with your issuer and database](hosted-foundation.md#run-with-your-issuer-and-database), [Sign-out](hosted-foundation.md#sign-out) |
| The folder that extends the Workspace page: `extension.css`, and `extension.js` with `configure` and `mounted` | [Extend the Workspace page](hosted-foundation.md#extend-the-workspace-page) |
| The Workspace's configuration, events and theme properties | The Workspace's [guide to embedding](https://github.com/linked-archi/workspace/blob/main/docs/embedding.md) |
| The service's settings and environment variables | [Hosted foundation](hosted-foundation.md) |
| The image: its port, its volume, the place of your settings, the user it runs as, and the command that imports a model | [Run the service's image](hosted-foundation.md#run-the-services-image) |

An addition does not count as a change that can break something. A new route, a new field in an answer or a new setting
with a default can come with any release. So a program should ignore the fields that it does not know.

Everything else can change in any release: the tables of the database, the folders of the model store, the markup and
the scripts of the Workspace page, and the wording of pages and of the log. A new installation writes its first
workspace into the tables, as the starter does with `seed/registry.sql`. Take that file from the release that you
install.

## Your data from one release to the next

- A release starts on the data of every earlier release. The service brings the tables of the database up to date. It
  never rewrites a stored version of a model.
- A release can have a newer kernel, which is the part that reads and validates models.
  [Take a newer kernel](hosted-foundation.md#take-a-newer-kernel) says what that means for stored versions, for open
  reviews and for your metamodel sets.

## How you learn about a change

The [changelog](../CHANGELOG.md) and the text of each release list what was added, changed, removed and fixed. When you
have something to do, it is under *To do when upgrading*.

Until 1.0.0, a release that moves the second number can remove something that you build on, and the text of that release
is the first to say so. From 1.0.0 on, a route, a field or a setting is marked as deprecated for at least one release
before it is removed. The mark is in the changelog, and for the API also in its description.

## Fixes

Fixes go into the latest release only. This includes security fixes, and the updates that Ubuntu publishes for the
system in the image. To get them, take the latest release.

To report a vulnerability, follow the [security policy](https://github.com/linked-archi/platform/security/policy).
Please do not open a public issue for it.
