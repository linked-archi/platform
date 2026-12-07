#!/usr/bin/env python3
"""Qualify hosted models and browser editing against real Git and a disposable RDF4J server."""

import argparse
import os
from pathlib import Path
import runpy
import subprocess
from tempfile import TemporaryDirectory


ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--la-gram-cli", type=Path, help="Installed la-gram-git 0.1.2 entry point")
    parser.add_argument("--model-codec", type=Path, help="Built model-codec Node entry point")
    parser.add_argument("--studio-engine", type=Path, help="Published @linked.archi/metamodel-engine 0.1.0 entry point")
    parser.add_argument("--editing", action="store_true", help="Also qualify hosted editing and review")
    parser.add_argument("--workspace", type=Path, help="Built Workspace checkout for the hosted OIDC browser qualification")
    args = parser.parse_args()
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
