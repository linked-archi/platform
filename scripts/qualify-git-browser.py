#!/usr/bin/env python3
"""Run the browser Git publication journey on isolated Git and RDF4J backends."""

import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import runpy
import secrets
import subprocess
from tempfile import TemporaryDirectory


ROOT = Path(__file__).resolve().parents[1]
TENANT = "qualification"
MODEL = "shop"
ROLES = ["model", "semantic", "views", "provenance"]


def qualify(backend, args, folder, store, helpers):
    folder.mkdir()
    inbox, outbox = folder / "inbox", folder / "outbox"
    inbox.mkdir()
    outbox.mkdir()
    permissions = {
        "fixture": (["provision"], []),
        "editor": (["edit"], ROLES),
        "git-ingress": (["ingest"], ROLES),
        "curator": (["publish"], ROLES),
        "git-publisher": (["export"], []),
        "reader": ([], []),
    }
    tokens = {name: secrets.token_urlsafe(32) for name in permissions}
    config = folder / "server.json"
    config.write_text(json.dumps({
        "backend": backend, "gitRoot": str(folder / "model-store"), "port": 0,
        "laGramGitCli": str(args.la_gram_cli), "gitInbox": str(inbox), "gitOutbox": str(outbox),
        "gitModelFile": "shop.trig", **store,
        "principals": [{"id": name, "tenantId": TENANT, "privileges": privileges,
                        "read": ROLES, "write": write, "tokenSha256": helpers["sha256"](tokens[name])}
                       for name, (privileges, write) in permissions.items()],
    }), encoding="utf-8")
    with helpers["service"](args.java, args.jar, config, folder / "server.log") as url:
        subprocess.run([
            "node", str(ROOT / "scripts/verify-git-browser.mjs"),
        ], cwd=ROOT, input=json.dumps({
            "url": url, "backend": backend, "workspace": str(args.workspace), "modeller": str(args.la_gram_web),
            "folder": str(folder), "inbox": str(inbox), "outbox": str(outbox), "tokens": tokens,
            "tenantId": TENANT, "modelId": MODEL,
        }), text=True, timeout=300, check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--workspace", required=True, type=Path, help="Workspace checkout with built dist and npm ci")
    parser.add_argument("--la-gram-web", required=True, type=Path, help="Unpacked la-gram 0.6.0 web release")
    parser.add_argument("--la-gram-cli", required=True, type=Path, help="Installed la-gram-git 0.1.2 entry point")
    parser.add_argument("--jar", type=Path, default=ROOT / "app/build/libs/linked-archi-app.jar")
    parser.add_argument("--java", default=str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java")
    parser.add_argument("--backend", choices=("both", "git", "rdf4j"), default="both")
    args = parser.parse_args()
    for key in ("workspace", "la_gram_web", "la_gram_cli", "jar"):
        setattr(args, key, getattr(args, key).resolve(strict=True))
    helpers = runpy.run_path(str(ROOT / "scripts/qualify-editing-backends.py"))
    with TemporaryDirectory(prefix="la-f04-browser-") as directory, ExitStack() as stack:
        root = Path(directory).resolve()
        if args.backend in ("both", "git"):
            qualify("git", args, root / "git", {}, helpers)
        if args.backend in ("both", "rdf4j"):
            server = stack.enter_context(helpers["rdf4j"]())
            qualify("rdf4j", args, root / "rdf4j", {"rdf4jServer": server, "rdf4jRepository": "linked-archi"}, helpers)


if __name__ == "__main__":
    main()
