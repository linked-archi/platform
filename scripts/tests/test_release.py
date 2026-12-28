import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import sys
import tarfile
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import release

DIGEST = "sha256:" + "ab" * 32
CHANGELOG = """# Changelog

What changes for those who run the platform.

## Unreleased

- A change that no release has.

## 0.2.0 — 2027-01-31

### To do when upgrading

- Rename the setting.

## 0.1.1

- An entry without its date.

## 0.1.0 — 2026-12-31

## 0.0.9 - 2026-12-01

- An entry with another dash.
"""


def write_archive(path, platforms):
    """Write an OCI archive as Buildx does, without the layers, and return the digest of its image."""
    blobs = {}

    def blob(value):
        data = json.dumps(value).encode()
        digest = hashlib.sha256(data).hexdigest()
        blobs[f"blobs/sha256/{digest}"] = data
        return f"sha256:{digest}"

    images = [{"digest": blob({"config": platform}), "platform": dict(zip(("os", "architecture"), platform.split("/")))}
              for platform in platforms]
    # An image for one architecture has no list of images.
    image = blob({"manifests": images}) if len(images) > 1 else images[0]["digest"]
    with tarfile.open(path, "w") as archive:
        for name, data in {**blobs, "index.json": json.dumps({"manifests": [{"digest": image}]}).encode()}.items():
            entry = tarfile.TarInfo(name)
            entry.size = len(data)
            archive.addfile(entry, io.BytesIO(data))
    return image


class VersionTests(unittest.TestCase):
    def test_a_version_is_three_numbers_without_a_leading_v(self):
        for version in ("v0.1.0", "0.1", "0.01.0", "0.1.0-rc.1", "0.1.0 ", "latest", ""):
            with self.subTest(version), self.assertRaisesRegex(ValueError, "is not a version such as 0.1.0"):
                release.is_release(version)

    def test_only_a_release_moves_the_tag_of_its_minor_version(self):
        self.assertEqual(["0.12.3", "0.12"], release.tags("0.12.3"))
        self.assertEqual(["0.0.0-SNAPSHOT"], release.tags("0.0.0-SNAPSHOT"))


class ChangelogTests(unittest.TestCase):
    def test_a_release_takes_its_own_entry_and_nothing_of_the_next_one(self):
        self.assertEqual("### To do when upgrading\n\n- Rename the setting.", release.changelog_entry("0.2.0", CHANGELOG))

    def test_a_release_needs_an_entry_with_a_date_and_a_text(self):
        for version in ("0.3.0", "0.1.1", "0.0.9"):
            with self.subTest(version), self.assertRaisesRegex(ValueError, f"no entry headed '## {re.escape(version)} — '"):
                release.changelog_entry(version, CHANGELOG)
        with self.assertRaisesRegex(ValueError, "the entry of 0.1.0 in CHANGELOG.md is empty"):
            release.changelog_entry("0.1.0", CHANGELOG)

    def test_a_rehearsal_takes_the_entry_of_what_is_not_released_yet(self):
        self.assertEqual("- A change that no release has.", release.changelog_entry("0.0.0-SNAPSHOT", CHANGELOG))
        self.assertEqual("Nothing is noted under Unreleased.", release.changelog_entry("0.0.0-SNAPSHOT", "# Changelog\n"))

    def test_the_text_on_github_has_no_line_breaks_inside_a_paragraph(self):
        source = "A paragraph\nof two lines.\n\n### Added\n\n- One entry\n  of two lines.\n- Another.\n  - Below it,\n    also two.\n"
        self.assertEqual("A paragraph of two lines.\n\n### Added\n\n- One entry of two lines.\n- Another.\n  - Below it, also two.\n",
                         release.for_github(source, "v0.2.0"))

    def test_the_text_on_github_keeps_code_and_tables(self):
        source = "Run\nthis:\n\n```sh\ndocker compose stop platform\ndocker compose up --wait\n```\n\n| A | B |\n| --- | --- |\n| 1 | 2 |\n"
        self.assertEqual(source.replace("Run\nthis:", "Run this:"), release.for_github(source, "v0.2.0"))

    def test_a_link_to_a_file_opens_that_file_as_it_is_in_the_release(self):
        self.assertEqual("[Guide](https://github.com/linked-archi/platform/blob/v0.2.0/docs/guide.md#part), "
                         "[site](https://example.org/) and [above](#above)",
                         release.for_github("[Guide](docs/guide.md#part), [site](https://example.org/) and [above](#above)", "v0.2.0"))


class CheckTests(unittest.TestCase):
    COMMIT = "c" * 40
    RUNS = f"actions/workflows/ci.yml/runs?branch=main&event=push&head_sha={COMMIT}"
    # What GitHub answers when the commit can be released as 0.2.0.
    READY = {f"compare/main...{COMMIT}": {"status": "behind"},
             RUNS: {"workflow_runs": [{"conclusion": "success"}]},
             "environments/release": {"protection_rules": [{"type": "branch_policy"}, {"type": "required_reviewers"}]}}

    # The files of that commit.
    FILES = {"CHANGELOG.md": CHANGELOG, **dict.fromkeys(("README.md", "docs/releases.md"), "```sh\nversion=0.2.0\ncurl\n```\n")}

    def check(self, version, files=None, **changed):
        """Run the check on a commit, of which some files are changed, with GitHub's answers, of which some are changed.
        None stands for an answer of 404."""
        answers = {path: value for path, value in {**self.READY, **changed}.items() if value is not None}
        committed = {f"{self.COMMIT}:{path}": text for path, text in {**self.FILES, **(files or {})}.items()}

        def git(command, *arguments):
            return committed[arguments[0]] if command == "show" else self.COMMIT

        def gh(command, **_):
            self.assertEqual(["gh", "api"], command[:2])
            path = command[2].removeprefix("repos/linked-archi/platform/")
            if path in answers:
                return subprocess.CompletedProcess(command, 0, json.dumps(answers[path]), "")
            return subprocess.CompletedProcess(command, 1, "", "gh: Not Found (HTTP 404)")

        with mock.patch.object(release, "git", git), mock.patch.object(release.subprocess, "run", gh):
            release.check(version)

    def test_a_commit_on_main_that_passed_ci_can_be_released(self):
        self.check("0.2.0")
        self.check("0.2.0", **{f"compare/main...{self.COMMIT}": {"status": "identical"}})

    def test_the_changelog_and_the_pages_are_those_of_the_commit(self):
        with tempfile.TemporaryDirectory() as folder, mock.patch.object(release, "ROOT", Path(folder)):
            for path, text in self.FILES.items():
                file = Path(folder) / path
                file.parent.mkdir(exist_ok=True)
                file.write_text(text, encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "^CHANGELOG.md has no entry headed '## 0.2.0 — '"):
                self.check("0.2.0", {"CHANGELOG.md": "# Changelog\n\n## Unreleased\n"})

    def test_a_release_is_refused_while_a_command_downloads_another_version(self):
        for page in ("README.md", "docs/releases.md"):
            for text, named in (("version=0.1.0\n", "0.1.0"), ("version=0.2.0\nversion=0.1.0\n", "0.2.0 and 0.1.0"), ("", "no version")):
                with self.subTest(page=page, named=named), self.assertRaisesRegex(
                        ValueError, f"^the commands in {re.escape(page)} download {re.escape(named)}, not 0.2.0$"):
                    self.check("0.2.0", {page: text})

    def test_a_commit_that_is_not_on_main_is_refused(self):
        for answer in ({"status": "ahead"}, {"status": "diverged"}, None):
            with self.subTest(answer), self.assertRaisesRegex(ValueError, f"^the commit {self.COMMIT} is not on main$"):
                self.check("0.2.0", **{f"compare/main...{self.COMMIT}": answer})

    def test_a_commit_is_refused_until_ci_has_passed_on_main(self):
        for runs in ([], [{"conclusion": None}], [{"conclusion": "failure"}, {"conclusion": "success"}]):
            with self.subTest(runs), self.assertRaisesRegex(ValueError, "^CI has not passed on main for the commit"):
                self.check("0.2.0", **{self.RUNS: {"workflow_runs": runs}})

    def test_a_release_is_refused_when_nobody_would_be_asked_before_it_is_published(self):
        for environment in (None, {"protection_rules": []}, {"protection_rules": [{"type": "branch_policy"}]}):
            with self.subTest(environment), self.assertRaisesRegex(ValueError, "^the environment release has no required reviewer$"):
                self.check("0.2.0", **{"environments/release": environment})

    def test_a_version_is_released_once(self):
        with self.assertRaisesRegex(ValueError, "^0.2.0 is released already$"):
            self.check("0.2.0", **{"releases/tags/v0.2.0": {"tag_name": "v0.2.0"}})

    def test_all_that_stands_against_a_release_is_said_at_once(self):
        with self.assertRaisesRegex(ValueError, "no entry headed '## 0.3.0 — '.*; CI has not passed .*; the environment release"):
            self.check("0.3.0", **{self.RUNS: None, "environments/release": None})

    def test_a_rehearsal_cannot_be_released(self):
        with self.assertRaisesRegex(ValueError, "0.0.0-SNAPSHOT is a rehearsal, not a release"):
            self.check("0.0.0-SNAPSHOT")

    def test_the_check_stops_when_github_does_not_answer(self):
        down = subprocess.CompletedProcess([], 1, "", "error connecting to api.github.com")
        with mock.patch.object(release.subprocess, "run", return_value=down), \
                self.assertRaisesRegex(ValueError, "GitHub does not answer about environments/release: error connecting"):
            release.github("environments/release")


class FilesTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)

    def test_the_digest_is_the_one_of_the_image_for_both_architectures(self):
        digest = write_archive(self.folder / "image.tar", ("linux/amd64", "linux/arm64"))
        self.assertEqual(digest, release.image_digest(self.folder / "image.tar"))

    def test_an_image_that_lacks_an_architecture_is_refused(self):
        write_archive(self.folder / "image.tar", ("linux/amd64", "linux/s390x"))
        with self.assertRaisesRegex(ValueError, "an image for linux/amd64, linux/s390x, not for linux/amd64 and linux/arm64"):
            release.image_digest(self.folder / "image.tar")
        write_archive(self.folder / "image.tar", ("linux/arm64",))
        with self.assertRaisesRegex(ValueError, "an image for one architecture"):
            release.image_digest(self.folder / "image.tar")

    def test_the_starter_of_a_release_runs_the_image_of_that_release(self):
        files = release.starter_files("0.2.0", DIGEST)
        compose = files["compose.yaml"].decode()
        self.assertEqual(1, compose.count(f"${{PLATFORM_IMAGE:-ghcr.io/linked-archi/platform:0.2.0@{DIGEST}}}"))
        self.assertNotIn(release.LOCAL_IMAGE, compose)

    def test_the_starter_of_a_release_does_not_need_the_repository_beside_it(self):
        files = release.starter_files("0.2.0", DIGEST)
        self.assertLessEqual({"LICENSE", "NOTICE", "README.md", "compose.yaml", "own-ui/compose.yaml", "seed/registry.sql"}, set(files))
        for link in re.findall(r"\]\(([^)#]+)", files["README.md"].decode()):
            with self.subTest(link):
                self.assertTrue(link.startswith("http") or link.rstrip("/") in files
                                or any(name.startswith(link.rstrip("/") + "/") for name in files))

    def test_the_files_of_a_release_are_the_same_each_time(self):
        write_archive(self.folder / "image.tar", ("linux/amd64", "linux/arm64"))
        made = []
        for _ in range(2):
            with mock.patch("builtins.print"):
                release.make_files("0.0.0-SNAPSHOT", self.folder)
            made.append({path.name: path.read_bytes() for path in self.folder.iterdir()})
        self.assertEqual(*made)
        starter = "linked-archi-starter-0.0.0-SNAPSHOT"
        self.assertEqual({"image.tar", "SHA256SUMS", "release.md", f"{starter}.tar.gz"}, set(made[0]))
        self.assertEqual(f"{hashlib.sha256(made[0][f'{starter}.tar.gz']).hexdigest()}  {starter}.tar.gz\n",
                         made[0]["SHA256SUMS"].decode())
        with tarfile.open(self.folder / f"{starter}.tar.gz") as archive:
            self.assertEqual({starter}, {name.split("/")[0] for name in archive.getnames()})

    def test_the_text_of_the_release_names_the_image_and_has_no_link_to_a_file_beside_it(self):
        text = release.release_text("0.0.0-SNAPSHOT", DIGEST)
        self.assertIn(f"`ghcr.io/linked-archi/platform:0.0.0-SNAPSHOT@{DIGEST}`", text)
        self.assertEqual([], [link for link in re.findall(r"\]\(([^)]+)\)", text) if not link.startswith("https://")])


class PushTests(unittest.TestCase):
    REPOSITORY = "registry.example.org/linked-archi/platform"

    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.folder = Path(folder.name)
        self.digest = write_archive(self.folder / "image.tar", ("linux/amd64", "linux/arm64"))

    def push(self, version, registry, answer=": not found"):
        """Push the archive to a pretend registry, a dictionary of names and their digests. For a name that it does not
        have, the registry gives the answer. Returns the image's full name and the names that were pushed."""
        pushed = []

        def docker(command, **_):
            if command[:4] == ["docker", "buildx", "imagetools", "inspect"]:
                digest = registry.get(command[-1])
                return subprocess.CompletedProcess(command, 0 if digest else 1, f"{digest}\n" if digest else "",
                                                   "" if digest else f"ERROR: {command[-1]}{answer}\n")
            self.assertEqual(["docker", "buildx", "imagetools", "create"], command[:4])
            names = [name for option, name in zip(command, command[1:]) if option == "--tag"]
            registry.update(dict.fromkeys(names, command[-1].rpartition("@")[2]))
            pushed.extend(names)
            return subprocess.CompletedProcess(command, 0)

        with mock.patch.object(release.subprocess, "run", docker):
            return release.push(version, self.REPOSITORY, self.folder), pushed

    def test_a_release_is_pushed_under_its_version_and_its_minor_version(self):
        registry = {f"{self.REPOSITORY}:0.2": DIGEST, f"{self.REPOSITORY}:0.2.0": DIGEST}
        name, pushed = self.push("0.2.1", registry)
        self.assertEqual(f"{self.REPOSITORY}:0.2.1@{self.digest}", name)
        self.assertEqual([f"{self.REPOSITORY}:0.2.1", f"{self.REPOSITORY}:0.2"], pushed)
        self.assertEqual(DIGEST, registry[f"{self.REPOSITORY}:0.2.0"])

    def test_the_first_release_is_pushed_where_github_has_no_package_yet(self):
        answer = ": unexpected status from GET request to https://ghcr.io/token: 403 Forbidden"
        _, pushed = self.push("0.1.0", {}, answer)
        self.assertEqual([f"{self.REPOSITORY}:0.1.0", f"{self.REPOSITORY}:0.1"], pushed)

    def test_a_push_that_was_interrupted_can_be_repeated(self):
        _, pushed = self.push("0.2.1", {f"{self.REPOSITORY}:0.2.1": self.digest})
        self.assertEqual([f"{self.REPOSITORY}:0.2.1", f"{self.REPOSITORY}:0.2"], pushed)

    def test_a_published_version_is_never_replaced(self):
        registry = {f"{self.REPOSITORY}:0.2.1": DIGEST}
        with self.assertRaisesRegex(ValueError, "already published as " + DIGEST):
            self.push("0.2.1", registry)
        self.assertEqual({f"{self.REPOSITORY}:0.2.1": DIGEST}, registry)

    def test_nothing_is_pushed_when_the_registry_does_not_say_what_it_has(self):
        registry = {}
        with self.assertRaisesRegex(ValueError, "does not say whether .*:0.2.1 is there: .*connection refused"):
            self.push("0.2.1", registry, ": connection refused")
        self.assertEqual({}, registry)


if __name__ == "__main__":
    unittest.main()
