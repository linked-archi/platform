import json
import os
from pathlib import Path
import runpy
import subprocess
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch


qualification = runpy.run_path(str(Path(__file__).resolve().parents[1] / "qualify-hosted-models.py"))
configured_forge_environment = qualification["configured_forge_environment"]


class ForgeQualificationTests(unittest.TestCase):
    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        self.config = self.root / "forge.json"
        self.credentials = {"knownHosts": "known hosts", "editorKey": "editor", "publisherKey": "publisher"}
        for path in self.credentials.values():
            (self.root / path).touch()
        self.repositories = {
            backend: {role: f"ssh://git@{backend}.example.org/architecture/{role}.git" for role in ("work", "published")}
            for backend in ("git", "rdf4j")
        }

    def run_with(self):
        document = {**self.credentials, "repositories": self.repositories}
        self.config.write_text(json.dumps(document), encoding="utf-8")
        return configured_forge_environment(self.config)

    def ssh_reply(self, command, **options):
        if command[0] == "ssh-keygen":
            return subprocess.CompletedProcess(command, 0, f"ssh-ed25519 {Path(command[-1]).name}".encode(), b"")
        return subprocess.CompletedProcess(command, 0, b"", b"")

    def test_preflights_every_repository_with_both_identities(self):
        with patch.object(subprocess, "run", side_effect=self.ssh_reply) as command:
            with patch.dict(os.environ, {"GIT_CONFIG_COUNT": "1"}):
                result = self.run_with()
        self.assertEqual(self.repositories, json.loads(result["LINKED_ARCHI_TEST_GIT_REMOTES"]))
        self.assertEqual(str(self.root / "editor"), result["LINKED_ARCHI_TEST_GIT_EDITOR_KEY"])
        self.assertEqual(str(self.root / "publisher"), result["LINKED_ARCHI_TEST_GIT_PUBLISHER_KEY"])
        self.assertEqual(str(self.root / "known hosts"), result["LINKED_ARCHI_TEST_GIT_KNOWN_HOSTS"])
        probes = [call for call in command.call_args_list if call.args[0][0] == "git"]
        self.assertEqual(8, len(probes))
        for call, role in zip(probes, ["editor"] * 4 + ["publisher"] * 4, strict=True):
            self.assertEqual(["refs/heads/work/*", "refs/heads/published/*"], call.args[0][-2:])
            env = call.kwargs["env"]
            self.assertIn(str(self.root / role), env["GIT_SSH_COMMAND"])
            self.assertIn("StrictHostKeyChecking=yes", env["GIT_SSH_COMMAND"])
            self.assertIn("IdentityAgent=none", env["GIT_SSH_COMMAND"])
            self.assertNotIn("GIT_CONFIG_COUNT", env)

    def test_rejects_reserved_refs_before_qualification(self):
        def replies(command, **options):
            if command[0] == "ssh-keygen":
                return self.ssh_reply(command, **options)
            return subprocess.CompletedProcess(command, 0, b"existing\trefs/heads/work/main\n", b"")

        with patch.object(subprocess, "run", side_effect=replies):
            with self.assertRaisesRegex(ValueError, "already has"):
                self.run_with()

    def test_rejects_authentication_failure_before_qualification(self):
        def replies(command, **options):
            if command[0] == "ssh-keygen":
                return self.ssh_reply(command, **options)
            return subprocess.CompletedProcess(command, 1, b"", b"denied")

        with patch.object(subprocess, "run", side_effect=replies):
            with self.assertRaisesRegex(ValueError, "editor key could not read"):
                self.run_with()

    def test_validates_remotes_before_connecting(self):
        for value in ("file:///tmp/work.git", "ssh://git@forge/work.git#bad", "ssh://git@forge:0/work.git",
                      "ssh://git@forge/-work.git", "ssh://git@forge/work.git\n"):
            with self.subTest(value=value), patch.object(subprocess, "run") as command:
                self.repositories["git"]["work"] = value
                with self.assertRaisesRegex(ValueError, "forge"):
                    self.run_with()
                command.assert_not_called()

    def test_rejects_repeated_repository_ignoring_account_and_default_port(self):
        self.repositories["rdf4j"]["work"] = "ssh://publisher@GIT.example.org:22/architecture/work"
        with patch.object(subprocess, "run") as command:
            with self.assertRaisesRegex(ValueError, "four distinct repositories"):
                self.run_with()
            command.assert_not_called()

    def test_distinct_paths_must_have_distinct_ssh_identities(self):
        with patch.object(subprocess, "run", return_value=subprocess.CompletedProcess([], 0, b"ssh-ed25519 same", b"")) as command:
            with self.assertRaisesRegex(ValueError, "distinct editor and publisher SSH identities"):
                self.run_with()
            self.assertEqual(2, command.call_count)
