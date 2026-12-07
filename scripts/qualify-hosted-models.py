#!/usr/bin/env python3
"""Qualify hosted model reads against real Git and a disposable RDF4J server."""

import argparse
import os
from pathlib import Path
import runpy
import subprocess


ROOT = Path(__file__).resolve().parents[1]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--la-gram-cli", type=Path, required=True, help="Installed la-gram-git 0.1.2 entry point")
    args = parser.parse_args()
    cli = args.la_gram_cli.resolve(strict=True)
    helpers = runpy.run_path(str(ROOT / "scripts/qualify-editing-backends.py"))
    with helpers["rdf4j"]() as server:
        subprocess.run([
            str(ROOT / "gradlew"), "--no-daemon", "--console=plain", ":hosted:testModelReads",
        ], cwd=ROOT, check=True, timeout=360, env={
            **os.environ,
            "LA_GRAM_GIT_CLI": str(cli),
            "LINKED_ARCHI_TEST_RDF4J_SERVER": server,
            "LINKED_ARCHI_TEST_RDF4J_REPOSITORY": "linked-archi",
        })


if __name__ == "__main__":
    main()
