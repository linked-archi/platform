# Publishing Linked.Archi npm packages

The packages publish to public npm under `@linked.archi`. Each source repository owns the version,
build and tests for its packages.

## Package owners and release baseline, 6 December 2026

| Order | Package | Baseline version | Source repository and directory |
| --- | --- | --- | --- |
| 1 | `@linked.archi/kernel` | `0.1.14`, since 21 December 2026 | `linked-archi/kernel` on GitHub, repository root |
| 2 | `@linked.archi/view-contracts` | `0.1.0` | `linked-archi/platform` on GitHub, `ui/packages/view-contracts` |
| 3 | `@linked.archi/graph-core` | `0.1.0` | `linked-archi/platform` on GitHub, `ui/packages/graph-core` |
| 4 | `@linked.archi/graph-engine` | `0.1.0` | `linked-archi/platform` on GitHub, `ui/packages/graph-engine` |
| 5 | `@linked.archi/graph-view` | `0.1.0` | `linked-archi/platform` on GitHub, `ui/packages/graph-view` |
| 6 | `@linked.archi/capability-map` | `0.1.0` | `linked-archi/platform` on GitHub, `ui/packages/capability-map` |
| 7 | `@linked.archi/report-view` | `0.1.1` | `linked-archi/platform` on GitHub, `ui/packages/report-view` |
| 8 | `@linked.archi/metamodel-engine` | `0.3.4`, since 23 December 2026 | `metamodel-studio` on GitHub, `packages/engine` |
| 9 | `@linked.archi/metamodel-studio` | `0.3.4`, since 23 December 2026 | `metamodel-studio` on GitHub, repository root |
| CLI | `@linked.archi/la-gram-git` | `0.1.2` | `la-gram` on GitHub, `packages/la-gram-git` |
| with la-gram | `@linked.archi/la-gram-canvas` | `0.6.0` | `la-gram` on GitHub, built from the repository; manifest in `packages/la-gram-canvas` |
| with la-gram | `@linked.archi/la-gram-session` | `0.6.0` | `la-gram` on GitHub, built from the repository; manifest in `packages/la-gram-session` |
| own line | `@linked.archi/diagram-viewport` | `0.1.0` | `rdf2docs` on GitHub, `packages/diagram-viewport`, staged by Gradle |

All 13 versions in the table resolve on public npm. The workspace installs each one it uses from npm by exact
version: the kernel; la-gram's canvas and session, released with la-gram since 0.6.0
([PD-19](decisions.md#pd-19)); the view contracts, capability map and report view; Metamodel
Studio, which Administration frames to edit extensions ([PD-21](decisions.md#pd-21)); and
rdf2docs' diagram viewport. The Portal, static explorer and view adapters use the scope through
local workspace links. The workspace lockfile integrities
for all eight packages agree with the registry. Canvas and session both declare kernel `0.1.8` as
an exact peer. The workspace and the model codec take kernel `0.1.14` ahead of la-gram's release on
it: an npm override gives the canvas and the session the workspace's kernel, and the workspace makes
no npm release while it stands ([PD-22](decisions.md#pd-22)).

The move of the source repositories to GitHub covers the platform's package source URLs
and future publishing configuration. Keep each existing version's original source and digest in the release record.

The package owners document the pack commands in the kernel's `RELEASING.md`, the platform's
[UI guide](../ui/README.md#local-renderer-packages), Metamodel Studio's `README.md` and rdf2docs'
`README.md`. The CLI
maintainer guide is [Releasing la-gram](https://github.com/linked-archi/la-gram/blob/main/RELEASING.md).

## Shared release steps

1. Build from reviewed source with locked dependencies. Record the source revision, the package name
   and version, and the SHA-256 of the tarball.
2. Install the tarball in a clean consumer and run the owning repository's tests and relevant consumer
   checks. Review the archive contents and digest before authorizing publication.
3. Publish that exact tarball to npm. The kernel, la-gram and Metamodel Studio release workflows
   stage their packages for maintainer approval, the Studio engine among them. An authorized
   maintainer publishes the platform renderers and the diagram viewport with their owning repository's
   documented procedure.
4. Download the exact registry version and compare it against the reviewed archive. Install by name
   and version in clean consumers. For Phase C, run the workspace host and la-gram interoperability
   checks, the Portal and static explorer checks, and Studio's kernel checks with the published packages.
   Record the results before closing the Phase C release gate.

The first kernel release used the manual commands below. For future manual releases, substitute the
reviewed archive and its new version. Kernel releases now use the workflow described in
[the kernel release guide](https://github.com/linked-archi/kernel/blob/main/RELEASING.md).
[npm publish reference](https://docs.npmjs.com/cli/commands/npm-publish/)

```sh
npm login --scope=@linked.archi --registry=https://registry.npmjs.org/
npm whoami --registry=https://registry.npmjs.org/
shasum -a 256 -c SHA256SUMS

npm publish ./linked.archi-kernel-0.1.5.tgz --ignore-scripts --access public \
  --registry=https://registry.npmjs.org/

mkdir -p registry
npm pack @linked.archi/kernel@0.1.5 --ignore-scripts --pack-destination registry \
  --registry=https://registry.npmjs.org/
cmp linked.archi-kernel-0.1.5.tgz registry/linked.archi-kernel-0.1.5.tgz
```

## Workspace first release

Workspace release tags trigger GitHub Actions to build, test and pack the app. A reviewer approves
the `npm` environment so the workflow can stage the verified artifact through trusted publishing.
A maintainer approves publication on npm with 2FA.
[Workspace release guide](https://github.com/linked-archi/workspace/blob/main/RELEASING.md)

`@linked.archi/workspace@0.1.0` was published on 9 December 2026 from tag `v0.1.0`, commit
`ec42965`. The registry tarball matches the GitHub Actions artifact and has SHA-256
`88db77791df3de7523fb1695b85c1f1a4eaf635f1645889e8abecd67ccf66ada`.
[Workspace on npm](https://www.npmjs.com/package/@linked.archi/workspace/v/0.1.0)
[Release run](https://github.com/linked-archi/workspace/actions/runs/48227770180)

After publication, download the exact version and compare it with the reviewed archive.

```sh
npm pack "@linked.archi/workspace@$workspace_version" --ignore-scripts \
  --pack-destination "$registry_directory" --registry=https://registry.npmjs.org/
cmp "$reviewed_archive" "$registry_directory/linked.archi-workspace-$workspace_version.tgz"
```

Repeat pinned delivery with the registry archive and use those same bytes for the
[forge qualification](branch-interoperability.md#run-the-two-tool-scenario-against-forge-test-repositories).

## CLI and container release

The `la-gram-git-v<version>` tag must agree with the CLI manifest. GitHub Actions builds, packs,
installs and tests the CLI before the `npm` job stages it. That job requires approval in the
`la-gram-git` environment. The image jobs wait for the `npm` job, download the same CI artifact,
and install the tarball inside their Linux images before smoke-testing them. The npm package and
the container therefore use the same tested CLI archive.

The workflow stages each version with npm trusted publishing (`npm stage publish`, with
provenance), and a maintainer approves it on npm with 2FA; the first version, 0.1.0, was published
by hand. Configure the trusted publisher with *Allow npm publish* and *Allow npm dist-tag*
unchecked. Use the GitHub environment, tag rules and release reviewer described in the
[CLI maintainer guide](https://github.com/linked-archi/la-gram/blob/main/RELEASING.md#before-the-first-release).

## la-gram's preview and editing packages

`@linked.archi/la-gram-canvas` and `@linked.archi/la-gram-session` are released with la-gram, under
its version, from its `la-gram-v<version>` tag ([PD-19](decisions.md#pd-19)). la-gram's workflow
builds and packs both on every run, and installs them in a clean project beside the kernel version
they name as their peer. On a release tag it stages them on npm in its `production` environment, in
the review that approves la-gram's GitHub Release, and a maintainer approves each version on npm
with 2FA. The first pair, `0.6.0`, is published. The bootstrap and later release steps are in
[Releasing la-gram](https://github.com/linked-archi/la-gram/blob/main/RELEASING.md#the-packages-on-npm).

## Metamodel Studio's packages {#metamodel-studios-package}

`@linked.archi/metamodel-studio` carries the Metamodel Studio's page, its command line and engine,
and the contract for a page that frames it, as Administration does to edit an extension
([PD-21](decisions.md#pd-21)). The workspace installs it by exact version, `0.3.4` since
25 December 2026.

`@linked.archi/metamodel-engine` is the same engine without the page, with TypeScript types, for an
application with screens of its own ([PD-16](decisions.md#pd-16)). The platform's qualification runs
write their metamodel sets with it. Since `0.3.4` it is released with the Studio, under the Studio's
version, and writes the documents that the Studio of that version writes. Before that it had
versions of its own: `0.1.1` writes as Studio `0.3.2` and `0.3.3` do, and `0.1.0` as Studio `0.2.0`
to `0.3.1` do.

Studio release tags trigger GitHub Actions to test the Studio and both npm packages, and to attach
the Studio's npm package and a zip of its page to a GitHub release. A reviewer approves the `npm`
environment once so the workflow can stage both npm packages through trusted publishing, with
provenance. A maintainer approves each package on npm with 2FA.
[The studio's package on npm](https://github.com/linked-archi/metamodel-studio#the-studios-package-on-npm)

`@linked.archi/metamodel-studio@0.3.4` and `@linked.archi/metamodel-engine@0.3.4` were published on
23 December 2026 from tag `v0.3.4`, commit `b16bb84`, the first tag that released both. The Studio's
registry tarball is the file attached to the GitHub release byte for byte and has SHA-256
`c25ba9b878cfb122c7c33fd129d98a66219ce22cec1b3f72d686ef7a40f69f83`. The engine's is the archive that
the release run tested, byte for byte, and has SHA-256
`2dad5b1b6a18b9bda68919b519002d4d774e2806fd75fa6beddc03634348fb07`. The provenance of both names the
release workflow at that tag and commit, and `npm audit signatures` verifies it. Installed by name in
a clean project, each passes the Studio's kernel checks.
[Metamodel Studio on npm](https://www.npmjs.com/package/@linked.archi/metamodel-studio/v/0.3.4)
[Metamodel engine on npm](https://www.npmjs.com/package/@linked.archi/metamodel-engine/v/0.3.4)
[Release run](https://github.com/linked-archi/metamodel-studio/actions/runs/51453541180)

`0.3.4` writes the same documents as `0.3.3`. It changes the slug that the Studio takes from the file
names of an imported set, so a set published from files such as `Service_Operations-onto.ttl` can be
edited to its next revision.

`@linked.archi/metamodel-studio@0.3.3` was published on 23 December 2026 from tag `v0.3.3`, commit
`353f91d`. The registry tarball is the file attached to the GitHub release byte for byte and has
SHA-256 `95caecf84b6f9624043f19ac87bdc44dd02d47522607334ea0c8b290a2e4b455`. Its provenance names
the release workflow at that tag and commit, and `npm audit signatures` verifies it. Installed by
name in a clean project, it passes the Studio's kernel checks.
[Metamodel Studio on npm](https://www.npmjs.com/package/@linked.archi/metamodel-studio/v/0.3.3)
[Release run](https://github.com/linked-archi/metamodel-studio/actions/runs/51226747454)

`0.3.2`, published earlier the same day, refused to edit a revision with a shapes document that an
earlier release wrote ([PD-25](decisions.md#pd-25)), so the workspace went from `0.3.1` to `0.3.3`.

`@linked.archi/metamodel-studio@0.3.1` was published on 16 December 2026 from tag `v0.3.1`, commit
`61336b9`. The registry tarball is the file attached to the GitHub release byte for byte and has
SHA-256 `f83f8cf30f7df559148ab3f65dc2c091bbbe2a448705398725ae50092db134f7`. Its provenance names the
release workflow at that tag and commit, and `npm audit signatures` verifies it. Installed by name
in a clean project, it passes the Studio's kernel checks.
[Metamodel Studio on npm](https://www.npmjs.com/package/@linked.archi/metamodel-studio/v/0.3.1)
[Release run](https://github.com/linked-archi/metamodel-studio/actions/runs/49684453078)

`0.3.0`, the first version, was staged by hand on 16 December 2026 from the file attached to the
GitHub release `v0.3.0`, without provenance. The registry tarball is that file byte for byte, with
SHA-256 `e37414882fe1aa81ee98f81cd1b22ec4a3dfb37e653a767e525be5654dd0701f`.

## Common automation option

Use npm staged publishing as the shared approval step when the repositories adopt automated
npm releases. A CI job can submit the tested tarball with `npm stage publish`. A maintainer
downloads the staged archive, checks its digest and approves the version on npm with 2FA.
An authorized maintainer can also stage the first tarball from a signed-in npm session.
Staging a brand-new package creates a public `0.0.0-stage` placeholder. After approval, the
registry download and clean-install checks still apply. [npm staged publishing](https://docs.npmjs.com/staged-publishing/)

For existing packages, configure a package-specific trusted publisher with permission to stage.
GitHub Actions and GitLab.com shared runners both support this. The CI job gets a short-lived
OIDC credential and the maintainer controls promotion at npm.
[npm trusted publishing](https://docs.npmjs.com/trusted-publishers/)

The CLI already stages the tested archive used for the container build. A workflow that waits for
npm approval before publishing an image can verify the registry archive against the CI digest.
