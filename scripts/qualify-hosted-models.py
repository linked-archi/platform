#!/usr/bin/env python3
"""Qualify hosted models and browser editing against real Git and a disposable RDF4J server."""

import argparse
from contextlib import contextmanager, nullcontext
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import shlex
import shutil
import subprocess
import tarfile
from tempfile import TemporaryDirectory
import time
from urllib.parse import urlsplit
import uuid


ROOT = Path(__file__).resolve().parents[1]
FORGE_REMOTE = re.compile(
    r"ssh://[A-Za-z0-9][A-Za-z0-9_.-]*@(?:[A-Za-z0-9][A-Za-z0-9.-]*|\[[0-9A-Fa-f:.]+\])"
    r"(?::[0-9]+)?(?:/[A-Za-z0-9][A-Za-z0-9_.-]*)+"
)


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


def forge_repository_identity(url: str) -> tuple[str, int, str]:
    if not isinstance(url, str) or not FORGE_REMOTE.fullmatch(url):
        raise ValueError("Use fixed ssh://user@host/repository URLs for the forge repositories.")
    parsed = urlsplit(url)
    if parsed.port == 0:
        raise ValueError("The forge SSH port must be between 1 and 65535.")
    return parsed.hostname.rstrip("."), parsed.port or 22, parsed.path.removesuffix(".git")


def forge_credential_path(config: Path, document: dict, field: str) -> Path:
    value = document[field]
    if not isinstance(value, str) or not value:
        raise ValueError(f"Set {field} to a readable credential file path.")
    path = (config.parent / value).resolve(strict=True)
    if not path.is_file() or not os.access(path, os.R_OK) or any(c in str(path) for c in '\\"\r\n\t%'):
        raise ValueError(f"Set {field} to a readable credential file with a supported path.")
    return path


def preflight_forge_access(repositories: dict, known_hosts: Path, credentials: dict[str, Path]) -> None:
    identities = []
    for role, key in credentials.items():
        result = subprocess.run(["ssh-keygen", "-y", "-P", "", "-f", str(key)],
                                check=False, capture_output=True, timeout=5)
        identity = result.stdout.split()[:2]
        if result.returncode != 0 or len(identity) != 2:
            raise ValueError(f"The forge {role} key could not be opened for unattended SSH.")
        identities.append(identity)
    if identities[0] == identities[1]:
        raise ValueError("The forge qualification requires distinct editor and publisher SSH identities.")

    with TemporaryDirectory(prefix="la-forge-check-") as directory:
        for role, key in credentials.items():
            ssh = shlex.join(["ssh", "-F", os.devnull, "-i", str(key), "-o", f'UserKnownHostsFile="{known_hosts}"',
                              "-o", f"GlobalKnownHostsFile={os.devnull}", "-o", "StrictHostKeyChecking=yes",
                              "-o", "BatchMode=yes", "-o", "IdentitiesOnly=yes", "-o", "IdentityAgent=none",
                              "-o", "PreferredAuthentications=publickey", "-o", "ClearAllForwardings=yes",
                              "-o", "ConnectTimeout=5"])
            env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
            env.update(GIT_SSH_COMMAND=ssh, GIT_SSH_VARIANT="ssh", GIT_CONFIG_NOSYSTEM="1",
                       GIT_CONFIG_GLOBAL=os.devnull, GIT_TERMINAL_PROMPT="0")
            for backend, remotes in repositories.items():
                for purpose, remote in remotes.items():
                    result = subprocess.run(["git", "-c", "protocol.allow=never", "-c", "protocol.ssh.allow=always",
                                             "ls-remote", "--refs", "--", remote,
                                             "refs/heads/work/*", "refs/heads/published/*"],
                                            cwd=directory, env=env, check=False, capture_output=True, timeout=15)
                    if result.returncode != 0:
                        raise ValueError(f"The forge {role} key could not read the {backend} {purpose} repository.")
                    if result.stdout.strip():
                        raise ValueError(f"The forge {backend} {purpose} repository already has a work/ or published/ branch.")


def configured_forge_environment(config: Path) -> dict[str, str]:
    config = config.resolve(strict=True)
    document = json.loads(config.read_text(encoding="utf-8"))
    if not isinstance(document, dict) or set(document) != {"knownHosts", "editorKey", "publisherKey", "repositories"}:
        raise ValueError("A forge configuration requires knownHosts, editorKey, publisherKey and repositories.")
    repositories = document["repositories"]
    if not isinstance(repositories, dict) or set(repositories) != {"git", "rdf4j"} or any(
        not isinstance(remotes, dict) or set(remotes) != {"work", "published"} for remotes in repositories.values()
    ):
        raise ValueError("Set work and published repositories for both git and rdf4j in the forge configuration.")
    identities = {forge_repository_identity(url) for remotes in repositories.values() for url in remotes.values()}
    if len(identities) != 4:
        raise ValueError("The forge qualification requires four distinct repositories.")
    known_hosts = forge_credential_path(config, document, "knownHosts")
    editor = forge_credential_path(config, document, "editorKey")
    publisher = forge_credential_path(config, document, "publisherKey")
    if editor.samefile(publisher):
        raise ValueError("The forge qualification requires distinct editor and publisher SSH identities.")
    preflight_forge_access(repositories, known_hosts, {"editor": editor, "publisher": publisher})
    return {
        "LINKED_ARCHI_TEST_GIT_EDITOR_KEY": str(editor),
        "LINKED_ARCHI_TEST_GIT_PUBLISHER_KEY": str(publisher),
        "LINKED_ARCHI_TEST_GIT_KNOWN_HOSTS": str(known_hosts),
        "LINKED_ARCHI_TEST_GIT_REMOTES": json.dumps(repositories),
    }


def next_model_codec(directory: Path, kernel: str) -> Path:
    """Build the model codec from this checkout's sources on another kernel release, as an installation that took it."""
    directory.mkdir()
    source = ROOT / "model-codec"
    shutil.copytree(source / "src", directory / "src")
    shutil.copy(source / "build.mjs", directory)
    package = json.loads((source / "package.json").read_text(encoding="utf-8"))
    package["dependencies"]["@linked.archi/kernel"] = kernel
    (directory / "package.json").write_text(json.dumps(package), encoding="utf-8")
    for command in (["npm", "install", "--no-audit", "--no-fund"], ["npm", "run", "build"]):
        subprocess.run(command, cwd=directory, check=True, timeout=300)
    return (directory / "dist/model-codec.cjs").resolve(strict=True)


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
    parser.add_argument("--studio-engine", type=Path, help="Published @linked.archi/metamodel-engine 0.3.4 entry point")
    parser.add_argument("--editing", action="store_true", help="Also qualify hosted editing and review")
    parser.add_argument("--source-refresh", action="store_true", help="Qualify reviewed source refresh over both model stores")
    parser.add_argument("--publication-recovery", action="store_true",
                        help="Qualify interrupted reviewed publication over both model stores")
    parser.add_argument("--hosted-git", action="store_true", help="Qualify hosted Git over authenticated SSH")
    parser.add_argument("--forge-config", type=Path, help="Use explicitly configured disposable SSH repositories with --hosted-git")
    parser.add_argument("--la-gram-web", type=Path, help="Unpacked released la-gram web build for the hosted two-tool run")
    parser.add_argument("--workspace", type=Path, help="Built Workspace checkout for the hosted OIDC browser qualification")
    parser.add_argument("--workspace-package", type=Path, help="Workspace npm archive to serve through Platform")
    parser.add_argument("--workspace-sha256", help="Expected lowercase SHA-256 of the Workspace npm archive")
    parser.add_argument("--hosted-jar", type=Path, help="Built hosted boot JAR for the pinned Workspace delivery test")
    parser.add_argument("--next-kernel", help="Kernel version of a later release: run the kernel upgrade qualification "
                        "from models stored by --model-codec to a codec built from the same sources on that kernel")
    args = parser.parse_args()
    if args.forge_config and not args.hosted_git:
        parser.error("--forge-config requires --hosted-git")
    if args.workspace_package or args.workspace_sha256:
        if not args.workspace or not args.workspace_package or not re.fullmatch(r"[a-f0-9]{64}", args.workspace_sha256 or ""):
            parser.error("Workspace delivery requires --workspace, --workspace-package and a valid --workspace-sha256")
        delivery = workspace_archive_report(args.workspace_package, args.workspace_sha256)
    else:
        delivery = None
    if args.hosted_jar:
        if not delivery or args.hosted_git:
            parser.error("--hosted-jar requires the pinned Workspace delivery qualification")
        if not args.hosted_jar.is_file():
            parser.error("--hosted-jar must identify the built hosted boot JAR")
    if args.la_gram_web:
        if not args.hosted_git or not delivery:
            parser.error("--la-gram-web requires --hosted-git and a pinned Workspace package")
        args.la_gram_web = args.la_gram_web.resolve(strict=True)
        if not (args.la_gram_web / "index.html").is_file():
            parser.error("--la-gram-web must point to an unpacked web release")
    if args.next_kernel:
        if (not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?", args.next_kernel) or not args.model_codec or
                not args.studio_engine or any((args.hosted_git, args.workspace, args.editing, args.la_gram_cli,
                                               args.source_refresh, args.publication_recovery))):
            parser.error("--next-kernel takes a kernel version, requires --model-codec and --studio-engine, "
                         "and runs without other qualification modes")
    elif args.source_refresh or args.publication_recovery:
        mode = "--source-refresh" if args.source_refresh else "--publication-recovery"
        if (not args.model_codec or (args.source_refresh and args.publication_recovery) or
                any((args.hosted_git, args.workspace, args.editing, args.studio_engine, args.la_gram_cli))):
            parser.error(f"{mode} requires --model-codec and runs without other qualification modes")
    elif args.hosted_git:
        if (not args.model_codec or not args.la_gram_cli or (args.workspace and not args.la_gram_web) or args.editing or
                (args.studio_engine and not args.la_gram_web)):
            parser.error("--hosted-git requires --model-codec and --la-gram-cli; "
                         "--studio-engine adds a published metamodel set to the two-tool run")
    elif args.workspace:
        if not args.model_codec or args.editing or (args.studio_engine and not delivery):
            parser.error("--workspace runs the browser qualification and requires --model-codec; "
                         "--studio-engine adds a model on an authored extension to the pinned delivery run")
    else:
        if not args.la_gram_cli:
            parser.error("Hosted model qualification requires --la-gram-cli")
        if bool(args.model_codec) != bool(args.studio_engine):
            parser.error("--model-codec and --studio-engine must be provided together")
        if args.editing and not args.model_codec:
            parser.error("--editing requires --model-codec and --studio-engine")
    forge = None
    if args.forge_config:
        try:
            forge = configured_forge_environment(args.forge_config)
        except (OSError, ValueError, subprocess.TimeoutExpired) as error:
            parser.error(str(error))
    helpers = runpy.run_path(str(ROOT / "scripts/qualify-editing-backends.py"))
    with TemporaryDirectory(prefix="la-hosted-models-") as directory, helpers["rdf4j"]() as server:
        env = {
            **os.environ,
            "LINKED_ARCHI_TEST_RDF4J_SERVER": server,
            "LINKED_ARCHI_TEST_RDF4J_REPOSITORY": "linked-archi",
        }
        env.pop("LINKED_ARCHI_TEST_HOSTED_JAR", None)
        if args.hosted_jar:
            env["LINKED_ARCHI_TEST_HOSTED_JAR"] = str(args.hosted_jar.resolve(strict=True))
        if args.la_gram_cli:
            env["LA_GRAM_GIT_CLI"] = str(args.la_gram_cli.resolve(strict=True))
        if args.model_codec:
            env["LINKED_ARCHI_TEST_MODEL_CODEC"] = str(args.model_codec.resolve(strict=True))
        env.pop("LINKED_ARCHI_TEST_NEXT_MODEL_CODEC", None)
        if args.next_kernel:
            env["LINKED_ARCHI_TEST_NEXT_MODEL_CODEC"] = str(next_model_codec(Path(directory) / "next-codec", args.next_kernel))
            tasks = [":hosted:testKernelUpgrade"]
        elif args.workspace:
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
        env.pop("LINKED_ARCHI_TEST_STUDIO_FIXTURE", None)
        if args.studio_engine:
            engine = args.studio_engine.resolve(strict=True)
            # The second set of the fixture is for the workspace of the run that publishes it.
            tenant = ["hosted-git"] if args.hosted_git else []
            subprocess.run(["node", str(ROOT / "scripts/studio-model-qualification.mjs"), str(engine), directory, *tenant],
                           cwd=ROOT, check=True, timeout=45)
            env["LINKED_ARCHI_TEST_STUDIO_FIXTURE"] = directory
            # The Workspace delivery run opens the fixture's model itself. The other modes store and export it.
            if not args.workspace and not args.next_kernel:
                tasks.append(":hosted:testCanonicalModels")
        if args.editing:
            tasks.append(":hosted:testEditing")
        # The tasks of the Workspace and the hosted Git runs have 900 s of their own (hosted/build.gradle.kts). Gradle
        # gets 120 s more to start and to compile, so that it is Gradle that says which task ran out of time.
        gradle_seconds = 1020 if args.workspace or args.hosted_git else 360
        if args.hosted_git:
            if args.la_gram_web:
                env["LINKED_ARCHI_TEST_LA_GRAM_WEB"] = str(args.la_gram_web)
            env.pop("LINKED_ARCHI_TEST_GIT_PORT", None)
            env.pop("LINKED_ARCHI_TEST_GIT_REMOTES", None)
            provider = nullcontext(forge) if forge is not None else ssh_git_fixture(Path(directory))
            with provider as git:
                subprocess.run([str(ROOT / "gradlew"), "--no-daemon", "--console=plain", ":hosted:testHostedGit"],
                               cwd=ROOT, check=True, timeout=gradle_seconds, env={**env, **git})
            return
        subprocess.run([str(ROOT / "gradlew"), "--no-daemon", "--console=plain", *tasks],
                       cwd=ROOT, check=True, timeout=gradle_seconds, env=env)


if __name__ == "__main__":
    main()
