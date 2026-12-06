# Publishing Linked.Archi npm packages

The packages publish to public npm under `@linked.archi`. Each source repository owns the version,
build and tests for its packages.

## Package owners and release baseline, 6 December 2026

| Order | Package | Baseline version | Source repository and directory |
| --- | --- | --- | --- |
| 1 | `@linked.archi/kernel` | `0.1.8` | `linked-archi/kernel` on GitHub, repository root |
| 2 | `@linked.archi/view-contracts` | `0.1.0` | `linked-archi-platform` on GitLab, `ui/packages/view-contracts` |
| 3 | `@linked.archi/graph-core` | `0.1.0` | `linked-archi-platform` on GitLab, `ui/packages/graph-core` |
| 4 | `@linked.archi/graph-engine` | `0.1.0` | `linked-archi-platform` on GitLab, `ui/packages/graph-engine` |
| 5 | `@linked.archi/graph-view` | `0.1.0` | `linked-archi-platform` on GitLab, `ui/packages/graph-view` |
| 6 | `@linked.archi/capability-map` | `0.1.0` | `linked-archi-platform` on GitLab, `ui/packages/capability-map` |
| 7 | `@linked.archi/report-view` | `0.1.1` | `linked-archi-platform` on GitLab, `ui/packages/report-view` |
| 8 | `@linked.archi/metamodel-engine` | `0.1.0` | `metamodel-studio` on GitHub, `packages/engine` |
| CLI | `@linked.archi/la-gram-git` | `0.1.2` | `la-gram` on GitHub, `packages/la-gram-git` |
| with la-gram | `@linked.archi/la-gram-canvas` | `0.6.0` | `la-gram` on GitHub, built from the repository; manifest in `packages/la-gram-canvas` |
| with la-gram | `@linked.archi/la-gram-session` | `0.6.0` | `la-gram` on GitHub, built from the repository; manifest in `packages/la-gram-session` |
| own line | `@linked.archi/diagram-viewport` | `0.1.0` | `rdf2docs` on GitHub, `packages/diagram-viewport`, staged by Gradle |

All 12 versions in the table resolve on public npm. The workspace installs each one it uses from npm by exact
version: the kernel; la-gram's canvas and session, released with la-gram since 0.6.0
([PD-19](decisions.md#pd-19)); the view contracts, capability map and report view; and rdf2docs'
diagram viewport. The workspace package itself is not published. The Portal, static explorer and
view adapters use the scope through local workspace links. The workspace lockfile integrities
for all seven packages agree with the registry. Canvas and session both declare kernel `0.1.8` as
an exact peer. [Release and consumer evidence](https://github.com/linked-archi/workspace/blob/main/.agents/tasks/phase-c-release/tasks.md#published-2026-12-06)

The [source repository move](plan.md#github-migration) covers the platform's package source URLs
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
3. Publish that exact tarball to npm. The kernel and la-gram release workflows stage their packages
   for maintainer approval. An authorized maintainer publishes the platform renderers, Studio engine
   and diagram viewport with their owning repository's documented procedure.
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
