#!/usr/bin/env python3
"""Assemble Meta for the platform's scripts into one tree, every file at the path the locks name.

Meta is written in its module repositories (meta-core, meta-archimate and the others), checked out beside
meta-index in the workspace's meta/ folder. meta-index assembles them into one tree, each module under its
folder of the published layout (core/, modelingLanguages/archimate/ and so on), and checks their namespaces
and imports. This script runs that assembly, puts each module's licence at its folder, records the revision
each module was read at, and replaces .local/meta-assets with the result.

The scripts that read Meta import this module: SEMANTIC_ASSETS names another tree, or a checkout, with the
same layout.
"""

import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

PROJECT = Path(__file__).resolve().parents[1]
WORKSPACE = PROJECT.parents[2]
DEFAULT_TREE = PROJECT / ".local/meta-assets"
RECORD = "modules.json"


def semantic_assets():
    """The directory the scripts read Meta from."""
    return Path(os.environ.get("SEMANTIC_ASSETS", str(DEFAULT_TREE))).resolve()


def missing_help():
    return "Run make meta-assets to assemble Meta, or set SEMANTIC_ASSETS to a directory with its layout."


def git(path, *args):
    return subprocess.run(["git", "-C", str(path), *args], check=True,
                          capture_output=True, text=True, timeout=15).stdout.strip()


def observation(path, selected=()):
    """Provenance only: the revisions the files were read at, and whether any had uncommitted changes."""
    record = path / RECORD
    if record.is_file():
        assembled = json.loads(record.read_text())
        modules = assembled["modules"]

        def owner(name):
            # A file belongs to the module with the longest folder its path starts with.
            folders = [module for module, about in modules.items()
                       if name.startswith(about["folder"] + "/")]
            return max(folders, key=lambda module: len(modules[module]["folder"]), default=None)

        owners = sorted({module for module in map(owner, selected) if module}) or sorted(modules)
        return {"revision": assembled["metaIndex"]["revision"],
                "modules": {module: modules[module]["revision"] for module in owners},
                "selectedPathsModified": any(modules[module]["modified"] for module in owners)}
    try:
        root = git(path, "rev-parse", "--show-toplevel")
        return {"revision": git(path, "rev-parse", "HEAD"),
                "selectedPathsModified": bool(git(path, "status", "--porcelain", "--", *(selected or (root,))))}
    except (OSError, subprocess.SubprocessError):
        return {"revision": None, "selectedPathsModified": None}


def checkout(path):
    return {"revision": git(path, "rev-parse", "HEAD"), "modified": bool(git(path, "status", "--porcelain"))}


def prepare(meta_root, python, output):
    index = meta_root / "meta-index"
    layout = json.loads((index / "module-layout.json").read_text())
    output.parent.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix="meta-assets.", dir=output.parent))
    try:
        lock = work / "site.lock.json"
        build = [python, str(index / "build.py"), "--modules-root", str(meta_root)]
        environment = {**os.environ, "PYTHONDONTWRITEBYTECODE": "1"}
        subprocess.run([*build, "lock", str(lock)], check=True, env=environment, cwd=work)
        subprocess.run([*build, "prepare", str(lock), str(work / "prepared")], check=True, env=environment, cwd=work)
        tree = work / "prepared/tree"
        modules = {}
        for module, folder in sorted(layout.items()):
            source = meta_root / module
            # meta-index assembles the RDF, templates and notation; a module's licence notice stays at its root
            # and names its files from there, so it goes to the module's folder, where those names still hold.
            for name in ("LICENSE.md", "LICENSE"):
                licence = source / name
                if licence.is_file():
                    target = tree / folder / name
                    if target.exists():
                        raise ValueError(f"Two inputs claim {folder}/{name}")
                    target.parent.mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(licence, target)
            modules[module] = {"folder": folder, **checkout(source)}
        (tree / RECORD).write_text(json.dumps({
            "schemaVersion": "linked-archi.meta-assets/v1",
            "metaIndex": checkout(index),
            "modules": modules,
        }, indent=2) + "\n")
        if output.exists():
            output.replace(work / "previous")
        tree.replace(output)
    finally:
        shutil.rmtree(work, ignore_errors=True)
    changed = sorted(module for module, about in modules.items() if about["modified"])
    print(f"Assembled Meta from {len(modules)} modules in {output}"
          + (f"; uncommitted changes in {', '.join(changed)}" if changed else ""))


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--meta-root", type=Path, default=WORKSPACE / "meta",
                        help="the folder with meta-index and the module checkouts")
    parser.add_argument("--python", default=sys.executable, help="a Python with meta-index's requirements")
    parser.add_argument("output", type=Path, nargs="?", default=DEFAULT_TREE)
    args = parser.parse_args()
    # meta-index runs in a directory of its own: a Python given by its path is given absolute.
    python = str(Path(args.python).absolute()) if os.sep in args.python else args.python
    try:
        prepare(args.meta_root.resolve(), python, args.output.resolve())
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        parser.exit(1, f"error: {error}\n")


if __name__ == "__main__":
    main()
