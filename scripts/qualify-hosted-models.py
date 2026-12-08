#!/usr/bin/env python3
"""Qualify hosted models and browser editing against real Git and a disposable RDF4J server."""

import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import runpy
import subprocess
import tarfile
from tempfile import TemporaryDirectory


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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--la-gram-cli", type=Path, help="Installed la-gram-git 0.1.2 entry point")
    parser.add_argument("--model-codec", type=Path, help="Built model-codec Node entry point")
    parser.add_argument("--studio-engine", type=Path, help="Published @linked.archi/metamodel-engine 0.1.0 entry point")
    parser.add_argument("--editing", action="store_true", help="Also qualify hosted editing and review")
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
    if args.workspace:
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
        subprocess.run([str(ROOT / "gradlew"), "--no-daemon", "--console=plain", *tasks],
                       cwd=ROOT, check=True, timeout=360, env=env)


if __name__ == "__main__":
    main()
