#!/usr/bin/env python3
"""Make the files of a platform release, and push its image. RELEASING.md describes how a release is made.

  release.py check 0.1.0    stops unless the commit that is checked out can be released as the version
  release.py files 0.1.0    makes the release's files from the image's archive
  release.py push 0.1.0 ghcr.io/linked-archi/platform
                            pushes the image's archive to a registry, and prints the image's full name there

`make release-files` builds the image for amd64 and arm64 into one archive, image.tar, and then runs `files`. The
archive already holds the digest that the image has in every registry. So the starter can name the image by its
digest before the image is published, and the image that is published is the one that was tested.

A version such as 0.0.0-SNAPSHOT is a rehearsal. Its text comes from the changelog's entry "Unreleased".
"""

import argparse
import gzip
import hashlib
import io
import json
import re
import subprocess
import sys
import tarfile
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
REPOSITORY = "https://github.com/linked-archi/platform"
IMAGE = "ghcr.io/linked-archi/platform"
PLATFORMS = {"linux/amd64", "linux/arm64"}
STARTER = "examples/starter"
# How the starter of the repository names the image that `make hosted-image` builds.
LOCAL_IMAGE = "linked-archi-hosted:local"
# The pages whose commands download the starter of a release.
COMMAND_PAGES = ("README.md", "docs/releases.md")
RELEASE = re.compile(r"(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)")
REHEARSAL = re.compile(RELEASE.pattern + r"-SNAPSHOT")


def fail(message):
    raise ValueError(message)


def git(*arguments):
    return subprocess.run(["git", *arguments], cwd=ROOT, text=True, capture_output=True, check=True).stdout.strip()


def is_release(version):
    if RELEASE.fullmatch(version):
        return True
    if REHEARSAL.fullmatch(version):
        return False
    fail(f"{version} is not a version such as 0.1.0, without a leading v")


def tags(version):
    """The image's tags: the version, and for a release also its minor version, which moves to each of its fixes."""
    return [version, version.rpartition(".")[0]] if is_release(version) else [version]


def changelog_entry(version, changelog):
    """Return the text of the version's entry in the changelog, or of "Unreleased" for a rehearsal."""
    entries = re.split(r"^## ", changelog, flags=re.MULTILINE)[1:]
    texts = {heading.strip(): text.strip() for heading, _, text in (entry.partition("\n") for entry in entries)}
    if not is_release(version):
        return texts.get("Unreleased") or "Nothing is noted under Unreleased."
    dated = rf"{re.escape(version)} — \d{{4}}-\d{{2}}-\d{{2}}"
    heading = next((heading for heading in texts if re.fullmatch(dated, heading)), None)
    if heading is None:
        fail(f"CHANGELOG.md has no entry headed '## {version} — ' and a date such as 2026-12-31")
    return texts[heading] or fail(f"the entry of {version} in CHANGELOG.md is empty")


def for_github(markdown, revision):
    """Return Markdown as the page of a release shows it. GitHub breaks a line there wherever the source does, so the
    lines of a paragraph and of a list entry are joined. A relative link gets the file's address at `revision`."""
    # Every second part is a block of code, which stays as it is.
    parts = re.split(r"(^ *```.*?^ *```$)", markdown, flags=re.MULTILINE | re.DOTALL)
    for index in range(0, len(parts), 2):
        joined = re.sub(r"(?<=\S)\n *(?=\S)(?!- |\d+\. |#+ |\||>)", " ", parts[index])
        parts[index] = re.sub(r"\]\((?!https?://|#)", f"]({REPOSITORY}/blob/{revision}/", joined)
    return "".join(parts)


def pinned(name):
    return re.search(rf"^{name}=(.+)$", (ROOT / "config" / "runtime.env").read_text(encoding="utf-8"), re.MULTILINE)[1]


def release_text(version, digest):
    """Return the text of the release on GitHub: the version's entry in the changelog, and what the files are."""
    changelog = (ROOT / "CHANGELOG.md").read_text(encoding="utf-8")
    revision = f"v{version}" if is_release(version) else git("rev-parse", "HEAD")
    kernel = json.loads((ROOT / "model-codec" / "package.json").read_text(encoding="utf-8"))["dependencies"]["@linked.archi/kernel"]
    workspace = pinned("WORKSPACE_COMMIT")
    return f"""{for_github(changelog_entry(version, changelog), revision)}

### Image and starter

- **The image**, for amd64 and arm64: `{IMAGE}:{version}@{digest}`
- **`{starter_name(version)}.tar.gz`**: the starter, an installation on one computer that runs this image. `SHA256SUMS` has its checksum.

The image holds the kernel {kernel} and the [Workspace](https://github.com/linked-archi/workspace) at the commit [`{workspace[:12]}`](https://github.com/linked-archi/workspace/commit/{workspace}). [Releases and compatibility](https://linked-archi.github.io/platform/releases/) says how to take a release and what may change between two.
"""


def image_digest(archive):
    """Return the digest of the image in an OCI archive. Stops unless the image is there for both architectures."""
    with tarfile.open(archive) as files:
        def read(name):
            return json.load(files.extractfile(name))

        images = read("index.json")["manifests"]
        if len(images) != 1:
            fail(f"{archive} holds {len(images)} images, not 1")
        digest = images[0]["digest"]
        platforms = {f"{image['platform']['os']}/{image['platform']['architecture']}"
                     for image in read("blobs/" + digest.replace(":", "/")).get("manifests", [])}
    if platforms != PLATFORMS:
        fail(f"{archive} holds an image for {', '.join(sorted(platforms)) or 'one architecture'}, "
             f"not for {' and '.join(sorted(PLATFORMS))}")
    return digest


def starter_name(version):
    return f"linked-archi-starter-{version}"


def starter_files(version, digest):
    """Return the files of the release's starter by name: those of examples/starter, with the image named by its
    digest and the links that leave the folder made addresses, and the platform's licence."""
    revision = f"v{version}" if is_release(version) else git("rev-parse", "HEAD")
    files = {name: (ROOT / STARTER / name).read_bytes() for name in git("ls-files", STARTER).replace(STARTER + "/", "").splitlines()}
    compose = files["compose.yaml"].decode("utf-8")
    default = "${PLATFORM_IMAGE:-" + LOCAL_IMAGE + "}"
    if compose.count(default) != 1:
        fail(f"{STARTER}/compose.yaml names {default} {compose.count(default)} times, not once")
    files["compose.yaml"] = compose.replace(LOCAL_IMAGE, f"{IMAGE}:{version}@{digest}").encode("utf-8")
    readme = files["README.md"].decode("utf-8")
    files["README.md"] = readme.replace("](../../", f"]({REPOSITORY}/blob/{revision}/").encode("utf-8")
    for name in ("LICENSE", "NOTICE"):
        files[name] = (ROOT / name).read_bytes()
    return files


def write_starter(version, digest, folder):
    """Write the starter's archive, the same bytes for the same commit and image, and return its path."""
    name = starter_name(version)
    made = int(git("log", "-1", "--format=%ct"))
    content = io.BytesIO()
    with tarfile.open(fileobj=content, mode="w", format=tarfile.PAX_FORMAT) as archive:
        for path, data in sorted(starter_files(version, digest).items()):
            entry = tarfile.TarInfo(f"{name}/{path}")
            entry.size, entry.mode, entry.mtime = len(data), 0o644, made
            archive.addfile(entry, io.BytesIO(data))
    path = folder / f"{name}.tar.gz"
    path.write_bytes(gzip.compress(content.getvalue(), mtime=made))
    return path


def github(path):
    """Return GitHub's answer about the platform's repository, or None when it has nothing at the path."""
    result = subprocess.run(["gh", "api", f"{REPOSITORY.replace('https://github.com/', 'repos/')}/{path}"],
                            text=True, capture_output=True)
    if result.returncode == 0:
        return json.loads(result.stdout)
    if "(HTTP 404)" in result.stderr:
        return None
    fail(f"GitHub does not answer about {path}: {result.stderr.strip()}")


def check(version):
    """Stop unless the commit that is checked out can be released as the version. Says all that stands against it."""
    if not is_release(version):
        fail(f"{version} is a rehearsal, not a release")
    commit = git("rev-parse", "HEAD")

    def committed(path):
        # The tag gets the files of the commit. Those of the folder can have changes that are not committed.
        return git("show", f"{commit}:{path}")

    against = []
    try:
        changelog_entry(version, committed("CHANGELOG.md"))
    except ValueError as error:
        against.append(str(error))
    for page in COMMAND_PAGES:
        named = re.findall(r"^version=(\S+)$", committed(page), re.MULTILINE)
        if named != [version]:
            against.append(f"the commands in {page} download {' and '.join(named) or 'no version'}, not {version}")
    comparison = github(f"compare/main...{commit}")
    if comparison is None or comparison["status"] not in ("identical", "behind"):
        against.append(f"the commit {commit} is not on main")
    runs = (github(f"actions/workflows/ci.yml/runs?branch=main&event=push&head_sha={commit}") or {}).get("workflow_runs")
    if not runs or runs[0]["conclusion"] != "success":
        against.append(f"CI has not passed on main for the commit {commit}")
    # GitHub makes an environment that a workflow names and that does not exist, without any rule. Then nobody would be
    # asked before the release is published.
    environment = github("environments/release") or {"protection_rules": []}
    if all(rule["type"] != "required_reviewers" for rule in environment["protection_rules"]):
        against.append("the environment release has no required reviewer")
    if github(f"releases/tags/v{version}") is not None:
        against.append(f"{version} is released already")
    if against:
        fail("; ".join(against))


def make_files(version, folder):
    digest = image_digest(folder / "image.tar")
    text = release_text(version, digest)
    starter = write_starter(version, digest, folder)
    (folder / "SHA256SUMS").write_text(f"{hashlib.sha256(starter.read_bytes()).hexdigest()}  {starter.name}\n", encoding="utf-8")
    (folder / "release.md").write_text(text, encoding="utf-8")
    print(f"{IMAGE}:{version}@{digest}")
    for name in (starter.name, "SHA256SUMS", "release.md"):
        print(folder / name)


def published_digest(name):
    """Return the digest that an image has in its registry, or None when the image is not there. Stops when the
    registry does not say which of the two it is, for example because it cannot be reached."""
    result = subprocess.run(["docker", "buildx", "imagetools", "inspect", "--format", "{{.Manifest.Digest}}", name],
                            text=True, capture_output=True)
    if result.returncode == 0:
        return result.stdout.strip()
    answer = result.stderr.strip()
    # GitHub's registry answers 403 for a package that does not exist, as the platform's before its first release. It
    # answers the same for a package that may not be read, and then it refuses the push as well.
    if answer.endswith(": not found") or answer.endswith("403 Forbidden"):
        return None
    fail(f"the registry does not say whether {name} is there: {answer}")


def push(version, repository, folder):
    """Push the image's archive under the release's tags, and return the image's full name in the registry. A version
    that the registry has with another digest is never replaced."""
    archive = folder / "image.tar"
    digest = image_digest(archive)
    present = published_digest(f"{repository}:{version}")
    if present not in (None, digest):
        fail(f"{repository}:{version} is already published as {present}, and a published version is never replaced")
    with tempfile.TemporaryDirectory() as layout:
        with tarfile.open(archive) as files:
            files.extractall(layout, filter="data")
        names = [f"{repository}:{tag}" for tag in tags(version)]
        subprocess.run(["docker", "buildx", "imagetools", "create", *(part for name in names for part in ("--tag", name)),
                        f"oci-layout://{layout}@{digest}"], check=True, stdout=sys.stderr)
    for name in names:
        if published_digest(name) != digest:
            fail(f"{name} does not have the digest of the archive, {digest}")
    return f"{repository}:{version}@{digest}"


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("check", "files", "push"):
        command = commands.add_parser(name)
        command.add_argument("version", help="the release, such as 0.1.0")
        if name == "push":
            command.add_argument("repository", help="where the image goes, such as ghcr.io/linked-archi/platform")
        if name != "check":
            command.add_argument("--folder", type=Path, default=ROOT / ".local" / "release", help="the folder of image.tar")
    arguments = parser.parse_args()
    try:
        if arguments.command == "check":
            check(arguments.version)
            print(f"The commit {git('rev-parse', 'HEAD')} can be released as {arguments.version}.")
        elif arguments.command == "files":
            make_files(arguments.version, arguments.folder)
        else:
            print(push(arguments.version, arguments.repository, arguments.folder))
        return 0
    except (ValueError, OSError, tarfile.TarError, subprocess.CalledProcessError) as error:
        print(f"Release stopped: {error}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
