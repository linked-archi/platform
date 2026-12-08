#!/usr/bin/env python3
"""Qualify hosted models and browser editing against real Git and a disposable RDF4J server."""

import argparse
from contextlib import contextmanager
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import shlex
import subprocess
import tarfile
from tempfile import TemporaryDirectory
import time
import uuid


ROOT = Path(__file__).resolve().parents[1]


def workspace_archive_report(package: Path, expected_sha256: str) -> dict:
    """Read the input bytes independently of Spring's package loader."""
    path = package.resolve(strict=True)
    with path.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != expected_sha256:
            raise SystemExit("The Workspace npm archive differs from --workspace-sha256.")
    with tarfile.open(path, "r:gz") as archive:
        with archive.extractfile("package/package.json") as descriptor:
            metadata = json.load(descriptor)
        files = {}
        for member in archive:
            if member.isfile() and member.name.startswith("package/dist/"):
                with archive.extractfile(member) as stream:
                    files[member.name.removeprefix("package/dist/")] = hashlib.file_digest(stream, "sha256").hexdigest()
    return {"archive": str(path), "sha256": expected_sha256, "version": metadata["version"], "files": files}


@contextmanager
def ssh_git_fixture(root: Path):
    """Run real Git receive/upload-pack with distinct editor and publisher SSH identities."""
    root = root.resolve()
    server = root / "ssh-server"
    server.mkdir()
    host = server / "host_ed25519"
    editor = root / "editor_ed25519"
    publisher = root / "publisher_ed25519"
    for key in (host, editor, publisher):
        subprocess.run(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-f", str(key)], check=True, timeout=15)
    keys = [f'restrict,command="/usr/local/bin/qualification-git-command {role}" '
            f'{key.with_suffix(".pub").read_text().strip()}' for role, key in (("editor", editor), ("publisher", publisher))]
    (server / "authorized_keys").write_text("\n".join(keys) + "\n", encoding="ascii")
    (server / "sshd_config").write_text("""\
Port 2222
HostKey /fixture/host_ed25519
AuthorizedKeysFile /fixture/authorized_keys
StrictModes no
PermitRootLogin no
PasswordAuthentication no
KbdInteractiveAuthentication no
AuthenticationMethods publickey
DisableForwarding yes
PermitTTY no
AllowUsers git
""", encoding="ascii")
    name = f"la-git-qualification-{uuid.uuid4().hex[:12]}"
    subprocess.run(["docker", "build", "--file", "containers/qualification-git.Dockerfile",
                    "--tag", "linked-archi-qualification-git:local", "."], cwd=ROOT, timeout=110, check=True)
    try:
        subprocess.run(["docker", "run", "--rm", "--detach", "--name", name,
                        "--publish", "127.0.0.1::2222",
                        "--mount", f"type=bind,src={server},dst=/fixture,readonly",
                        "linked-archi-qualification-git:local"], check=True, timeout=30)
        endpoint = subprocess.check_output(["docker", "port", name, "2222/tcp"], text=True, timeout=8).strip()
        address, port = endpoint.rsplit(":", 1)
        if address != "127.0.0.1" or not port.isdecimal():
            raise RuntimeError("The Git qualification requires a loopback-only listener")
        known_hosts = root / "known_hosts"
        host_key = host.with_suffix(".pub").read_text().split()
        known_hosts.write_text(f"[127.0.0.1]:{port} {' '.join(host_key[:2])}\n", encoding="ascii")
        ssh = shlex.join(["ssh", "-F", "/dev/null", "-o", "BatchMode=yes", "-o", "ConnectTimeout=3",
                          "-o", "StrictHostKeyChecking=yes", "-o", "GlobalKnownHostsFile=/dev/null",
                          "-o", f"UserKnownHostsFile={known_hosts}", "-o", "IdentityAgent=none",
                          "-o", "IdentitiesOnly=yes", "-i", str(editor)])
        probe = ["git", "ls-remote", f"ssh://git@{endpoint}/work-git.git"]
        for _ in range(20):
            result = subprocess.run(probe, env={**os.environ, "GIT_SSH_COMMAND": ssh, "GIT_TERMINAL_PROMPT": "0"},
                                    capture_output=True, text=True, timeout=5)
            if result.returncode == 0:
                break
            time.sleep(0.25)
        else:
            raise RuntimeError(f"The isolated Git server did not start: {result.stderr.strip()}")
        yield {
            "LINKED_ARCHI_TEST_GIT_PORT": port,
            "LINKED_ARCHI_TEST_GIT_EDITOR_KEY": str(editor),
            "LINKED_ARCHI_TEST_GIT_PUBLISHER_KEY": str(publisher),
            "LINKED_ARCHI_TEST_GIT_KNOWN_HOSTS": str(known_hosts),
        }
    finally:
        subprocess.run(["docker", "rm", "-f", name], capture_output=True, timeout=20)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--la-gram-cli", type=Path, help="Installed la-gram-git 0.1.2 entry point")
    parser.add_argument("--model-codec", type=Path, help="Built model-codec Node entry point")
    parser.add_argument("--studio-engine", type=Path, help="Published @linked.archi/metamodel-engine 0.1.0 entry point")
    parser.add_argument("--editing", action="store_true", help="Also qualify hosted editing and review")
    parser.add_argument("--source-refresh", action="store_true", help="Qualify reviewed source refresh over both model stores")
    parser.add_argument("--publication-recovery", action="store_true",
                        help="Qualify interrupted reviewed publication over both model stores")
    parser.add_argument("--hosted-git", action="store_true", help="Qualify hosted Git over an isolated authenticated SSH provider")
    parser.add_argument("--la-gram-web", type=Path, help="Unpacked released la-gram web build for the hosted two-tool run")
    parser.add_argument("--workspace", type=Path, help="Built Workspace checkout for the hosted OIDC browser qualification")
    parser.add_argument("--workspace-package", type=Path, help="Workspace npm archive to serve through Platform")
    parser.add_argument("--workspace-sha256", help="Expected lowercase SHA-256 of the Workspace npm archive")
    args = parser.parse_args()
    if args.workspace_package or args.workspace_sha256:
        if not args.workspace or not args.workspace_package or not re.fullmatch(r"[a-f0-9]{64}", args.workspace_sha256 or ""):
            parser.error("Workspace delivery requires --workspace, --workspace-package and a valid --workspace-sha256")
        delivery = workspace_archive_report(args.workspace_package, args.workspace_sha256)
    else:
        delivery = None
    if args.la_gram_web:
        if not args.hosted_git or not delivery:
            parser.error("--la-gram-web requires --hosted-git and a pinned Workspace package")
        args.la_gram_web = args.la_gram_web.resolve(strict=True)
        if not (args.la_gram_web / "index.html").is_file():
            parser.error("--la-gram-web must point to an unpacked web release")
    if args.source_refresh or args.publication_recovery:
        mode = "--source-refresh" if args.source_refresh else "--publication-recovery"
        if (not args.model_codec or (args.source_refresh and args.publication_recovery) or
                any((args.hosted_git, args.workspace, args.editing, args.studio_engine, args.la_gram_cli))):
            parser.error(f"{mode} requires --model-codec and runs without other qualification modes")
    elif args.hosted_git:
        if not args.model_codec or not args.la_gram_cli or (args.workspace and not args.la_gram_web) or args.editing or args.studio_engine:
            parser.error("--hosted-git requires --model-codec and --la-gram-cli")
    elif args.workspace:
        if not args.model_codec or args.editing or args.studio_engine:
            parser.error("--workspace runs the browser qualification and requires --model-codec")
    else:
        if not args.la_gram_cli:
            parser.error("Hosted model qualification requires --la-gram-cli")
        if bool(args.model_codec) != bool(args.studio_engine):
            parser.error("--model-codec and --studio-engine must be provided together")
        if args.editing and not args.model_codec:
            parser.error("--editing requires --model-codec and --studio-engine")
    helpers = runpy.run_path(str(ROOT / "scripts/qualify-editing-backends.py"))
    with TemporaryDirectory(prefix="la-hosted-models-") as directory, helpers["rdf4j"]() as server:
        env = {
            **os.environ,
            "LINKED_ARCHI_TEST_RDF4J_SERVER": server,
            "LINKED_ARCHI_TEST_RDF4J_REPOSITORY": "linked-archi",
        }
        if args.la_gram_cli:
            env["LA_GRAM_GIT_CLI"] = str(args.la_gram_cli.resolve(strict=True))
        if args.model_codec:
            env["LINKED_ARCHI_TEST_MODEL_CODEC"] = str(args.model_codec.resolve(strict=True))
        if args.workspace:
            env["LINKED_ARCHI_TEST_WORKSPACE"] = str(args.workspace.resolve(strict=True))
            tasks = [":hosted:testWorkspaceOidc"]
        elif args.source_refresh:
            tasks = [":hosted:testSourceRefresh"]
        elif args.publication_recovery:
            tasks = [":hosted:testPublicationRecovery"]
        else:
            tasks = [":hosted:testModelReads"]
        if delivery:
            report = Path(directory) / "workspace-package.json"
            report.write_text(json.dumps(delivery), encoding="utf-8")
            env["LINKED_ARCHI_TEST_WORKSPACE_DELIVERY"] = str(report)
        if args.studio_engine:
            engine = args.studio_engine.resolve(strict=True)
            subprocess.run(["node", str(ROOT / "scripts/studio-model-qualification.mjs"), str(engine), directory],
                           cwd=ROOT, check=True, timeout=45)
            env["LINKED_ARCHI_TEST_STUDIO_FIXTURE"] = directory
            tasks.append(":hosted:testCanonicalModels")
        if args.editing:
            tasks.append(":hosted:testEditing")
        if args.hosted_git:
            if args.la_gram_web:
                env["LINKED_ARCHI_TEST_LA_GRAM_WEB"] = str(args.la_gram_web)
            with ssh_git_fixture(Path(directory)) as git:
                subprocess.run([str(ROOT / "gradlew"), "--no-daemon", "--console=plain", ":hosted:testHostedGit"],
                               cwd=ROOT, check=True, timeout=360, env={**env, **git})
            return
        subprocess.run([str(ROOT / "gradlew"), "--no-daemon", "--console=plain", *tasks],
                       cwd=ROOT, check=True, timeout=360, env=env)


if __name__ == "__main__":
    main()
