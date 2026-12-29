# Releasing the platform

A release is the image of the hosted service and the starter that runs it. The
[Release workflow](.github/workflows/release.yml) makes it from a tag such as `v0.1.0`.
[Releases and compatibility](docs/releases.md) says what a release promises to those who take it, and
[PD-26](docs/decisions.md#pd-26) gives the reasons. The npm packages are released on their own:
[Publishing npm packages](docs/npm-releases.md).

## What the workflow does

1. **build** checks that the commit can be released. The commit is on `main` and CI passed on it, `CHANGELOG.md` has a
   dated entry for the version, the commands in `README.md` and `docs/releases.md` download the version, the version is
   not released yet, and the publication will wait for a reviewer. Then the job builds the image for amd64 and arm64
   into one archive, and makes the starter, its checksum and the text of the release.
2. **starter** pushes the archive to a registry on the runner and runs the release's starter on it, on a runner of each
   architecture. The checks are those of `make verify-starter`.
3. **publish** waits for the approval of a reviewer. Then it pushes the same archive to `ghcr.io/linked-archi/platform`
   and makes the release on GitHub.
4. **published** downloads the release without signing in, checks its checksum and runs its starter.

A pull request that changes the workflow, the `Makefile`, the image's Dockerfile, the pins in `config/runtime.env`,
`scripts/release.py` or `scripts/verify-starter.py` runs the first two jobs. So does a run that you start by hand in the
*Actions* tab. Neither publishes anything.

## Before the first release

These settings of the repository on GitHub are made once:

1. **An environment `release`** (*Settings › Environments*). Give it a required reviewer. Leave *Prevent self-review*
   off as long as one person both tags and approves. Under *Deployment branches and tags*, allow only the tags `v*`.
2. **A ruleset for the tags `v*`** (*Settings › Rules › Rulesets*). Only those who maintain or administer the
   repository can then create, move or delete such a tag.

The image's package appears with the first release, and it has to be public. The job **published** fails while it is
not. In that case, open the package `platform` among the packages of the organization, choose *Package settings*, and
change its visibility to public. A public package cannot be made private again. Then run the failed job again.

## Make a release

1. **Choose the version.** [Version numbers](docs/releases.md#version-numbers) says which number moves.
2. **Try the commit.** Run the qualifications that the changes since the last release need, and run the commit on a test
   installation. `make hosted-image VERSION=0.1.0` builds the image as this version. A build of the same sources gives
   the same JARs, so you can later compare their checksums with those that the workflow shows.
3. **Open a pull request for the release.** It puts the version into the commands that download the starter, in
   `README.md` and in `docs/releases.md`. In `CHANGELOG.md`, it turns `## Unreleased` into `## 0.1.0 — 2026-12-31`,
   with the version and the day, and leaves an empty `## Unreleased` above it. The entry says:
   - what changed, under *Added*, *Changed*, *Removed* and *Fixed*, and what to do under *To do when upgrading*;
   - whether the release changes the tables of the database, and whether it has a kernel with other metamodel files.
     Either one means that going back needs a backup;
   - which versions of la-gram and Metamodel Studio the release was tested with.
4. **Merge it**, and wait until CI has passed on `main`. From then on, the commands in `README.md` ask for the new
   version, so take the next steps on the same day.
5. **Tag the commit.** The check needs the [GitHub CLI](https://cli.github.com). It says what stands against the release
   before there is a tag:

   ```sh
   git switch main
   git pull --ff-only origin main
   python3 scripts/release.py check 0.1.0
   git tag -a v0.1.0 -m "Linked.Archi Platform 0.1.0"
   git push origin v0.1.0
   ```

6. **Read the summary of the run and approve it.** Once both **starter** jobs have passed, the run waits for you, for 30
   days at most. Its summary shows the text of the release, the digest of the image and the checksums. The artifact
   `release` has the files themselves.
7. **Look at the result**: the job **published** has passed, and the release is on GitHub with its two files.
8. **Build [tools.linked.archi](https://tools.linked.archi/) again.** Its page about the platform shows the latest
   release and the commands that start it. The site looks for new releases only when it is built, which happens every
   Monday and after each change to the site. This command builds it now:

   ```sh
   gh workflow run pages.yml -R linked-archi/tools
   ```

## When a run stops

- **Before the approval**, nothing is published. If a download or a runner failed, run the failed jobs again. If the
  commit needs a change, delete the tag, merge the change and tag the new commit.
- **After the approval**, run only the failed jobs again. A new run of all jobs would build another image, and the push
  refuses to replace a version that is there.
- **A published version is never used again**, also when something is wrong with it. Release the correction as the next
  version, and say in the text of the wrong one which version replaces it.

## Make the files on your computer

`make release-files VERSION=0.0.0-SNAPSHOT` makes the same files in `.local/release/` and publishes nothing. The text of
the release then comes from *Unreleased*. To run that starter, push the image to a registry on your computer:

```sh
docker run --detach --rm --name release-registry --publish 127.0.0.1:5055:5000 registry:3
image=$(python3 scripts/release.py push 0.0.0-SNAPSHOT localhost:5055/linked-archi/platform)
tar -xzf .local/release/linked-archi-starter-0.0.0-SNAPSHOT.tar.gz -C .local/release
python3 scripts/verify-starter.py --starter .local/release/linked-archi-starter-0.0.0-SNAPSHOT --image "$image"
docker stop release-registry
```
