#!/usr/bin/env python3
"""Stage locked converters and refresh source-backed offline semantic bundles."""

import hashlib
import argparse
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile

from meta_assets import missing_help, observation as meta_observation, semantic_assets

PROJECT = Path(__file__).resolve().parents[1]
WORKSPACE = PROJECT.parents[2]
LOCK = PROJECT / "config/adapters.lock.json"
ASSETS = (
    "core/core-onto.ttl",
    "core/core-shapes.ttl",
    "core/LICENSE.md",
    "modelingLanguages/archimate/3.2/archimate3.2-onto.ttl",
    "modelingLanguages/archimate/3.2/archimate3.2-element-shapes.ttl",
    "modelingLanguages/archimate/3.2/archimate3.2-relationship-shapes.ttl",
    "modelingLanguages/archimate/LICENSE.md",
    "modelingLanguages/bpmn/linkedarchi-bpmn-onto.ttl",
    "modelingLanguages/bpmn/linkedarchi-bpmn-infra-onto.ttl",
    "modelingLanguages/bpmn/linkedarchi-bpmndi-onto.ttl",
    "modelingLanguages/bpmn/linkedarchi-di-onto.ttl",
    "modelingLanguages/bpmn/linkedarchi-dc-onto.ttl",
    "modelingLanguages/bpmn/linkedarchi-bpmn-shacl.ttl",
    "modelingLanguages/bpmn/linkedarchi-bpmn-infra-shacl.ttl",
    # The BPMN module's folder is modelingLanguages: its notice names its files from there.
    "modelingLanguages/LICENSE.md",
    "modelingLanguages/uml/uml-onto.ttl",
    "modelingLanguages/uml/uml-shapes.ttl",
    "modelingLanguages/uml/LICENSE.md",
)


def sha256(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        for chunk in iter(lambda: source.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def copy_if_changed(source, destination):
    digest = sha256(source)
    if not destination.exists() or sha256(destination) != digest:
        destination.parent.mkdir(parents=True, exist_ok=True)
        temporary = destination.with_suffix(destination.suffix + ".tmp")
        shutil.copyfile(source, temporary)
        if sha256(temporary) != digest:
            temporary.unlink()
            raise OSError(f"Dependency changed while being staged: {source.name}. Retry preparation.")
        temporary.replace(destination)
    return digest


def checkout_observation(path, selected=()):
    """Record provenance metadata only; never copy checkout contents or diffs."""
    def git(*args):
        return subprocess.run(["git", "-C", str(path), *args], check=True,
                              capture_output=True, text=True, timeout=15).stdout.strip()
    try:
        root = git("rev-parse", "--show-toplevel")
        return {"revision": git("rev-parse", "HEAD"),
                "selectedPathsModified": bool(git("status", "--porcelain", "--", *(selected or (root,))))}
    except (OSError, subprocess.SubprocessError):
        return {"revision": None, "selectedPathsModified": None}


def verify_lock(expected, actual):
    """Pin executable converters; semantic content is refreshed from its source."""
    if expected.get("schemaVersion") != "linked-archi.adapters-lock/v1":
        raise ValueError("Unsupported adapter lock version")
    for section in ("converters",):
        if expected.get(section) != actual[section]:
            raise ValueError(f"{section} differs from config/adapters.lock.json. "
                             "Restore the pinned dependencies or review the changes and run "
                             "make lock-adapters, then rerun compatibility checks.")


def refresh_semantic_assets(source, destination):
    """Publish a complete content-addressed bundle, then switch current in one rename."""
    hashes = {name: sha256(source / name) for name in ASSETS}
    bundle_id = hashlib.sha256(json.dumps(hashes, sort_keys=True).encode()).hexdigest()
    bundles = destination / "bundles"
    bundles.mkdir(parents=True, exist_ok=True)
    bundle = bundles / bundle_id
    with tempfile.TemporaryDirectory(prefix=".staging-", dir=bundles) as directory:
        staging = Path(directory)
        for name in ASSETS:
            copied = copy_if_changed(source / name, staging / name)
            if copied != hashes[name]:
                raise OSError("Semantic source changed while staging; retry refresh.")
        if hashes != {name: sha256(source / name) for name in ASSETS}:
            raise OSError("Semantic source changed while staging; retry refresh.")
        manifest = {"schemaVersion": "linked-archi.semantic-bundle/v1", "bundleSha256": bundle_id,
                    "files": hashes, "source": meta_observation(source, ASSETS)}
        (staging / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
        # All selected asset paths are fixed ASCII paths, safe as Properties keys.
        (staging / "files.properties").write_text("".join(f"{name}={digest}\n" for name, digest in hashes.items()))
        staging.chmod(0o755)  # The app's non-root UID must be able to read the bundle.
        if bundle.exists():
            if any(sha256(bundle / name) != digest for name, digest in hashes.items()):
                raise OSError("Previously published semantic bundle was modified.")
        else:
            try:
                staging.rename(bundle)
            except OSError:
                # Another refresh may have published this same immutable content concurrently.
                if not bundle.is_dir() or any(sha256(bundle / name) != digest for name, digest in hashes.items()):
                    raise
    # Only the pointer is replaced; published bundles are retained for current readers.
    temporary = destination / (".current-" + os.urandom(8).hex())
    try:
        temporary.symlink_to(Path("bundles") / bundle_id, target_is_directory=True)
        temporary.replace(destination / "current")
    finally:
        temporary.unlink(missing_ok=True)
    print(f"Semantic assets refreshed from source: {bundle_id}")
    return bundle_id


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--update-lock", action="store_true",
                        help="Explicitly accept current dependency hashes; review the lock diff and requalify")
    parser.add_argument("--semantic-only", action="store_true", help="Refresh semantic assets for new imports without rebuilding the app")
    args = parser.parse_args()
    converter = Path(os.environ.get("CONVERTER_JAR", str(WORKSPACE /
        "tools/converters/linked-archi-converters/converter-archimate/build/libs/archimate2linkedarchi.jar"))).resolve()
    semantic = semantic_assets()
    if args.semantic_only:
        refresh_semantic_assets(semantic, PROJECT / ".local/semantic-assets")
        return 0
    converters = {"archimate-exchange": (converter, "converter.jar")}
    for name in ("bpmn", "plantuml"):
        source = Path(os.environ.get(name.upper() + "_CONVERTER_JAR", str(WORKSPACE /
            f"tools/converters/linked-archi-converters/converter-{name}/build/libs/{name}2linkedarchi.jar"))).resolve()
        converters[name] = (source, f"{name}-converter.jar")
    missing = [p for p in (*(item[0] for item in converters.values()), *(semantic / name for name in ASSETS)) if not p.is_file()]
    if missing:
        print("Cannot prepare the upload service. Missing dependencies:", file=sys.stderr)
        for path in missing:
            print(f"  {path}", file=sys.stderr)
        print("Build the sibling ArchiMate, BPMN and PlantUML converters with Java 25, or set "
              "CONVERTER_JAR, BPMN_CONVERTER_JAR and PLANTUML_CONVERTER_JAR. " + missing_help(), file=sys.stderr)
        return 1

    observed = {
        "schemaVersion": "linked-archi.adapters-lock/v1",
        "converters": {name: {"filename": source.name, "sha256": sha256(source)}
                       for name, (source, _) in converters.items()},
        "semanticAssets": {name: sha256(semantic / name) for name in ASSETS},
    }
    if args.update_lock:
        observed["sourceObservations"] = {
            "converters": {name: checkout_observation(source.parent) for name, (source, _) in converters.items()},
            "semanticAssets": meta_observation(semantic, ASSETS),
        }
        observed["buildProvenance"] = "Artifact hashes are authoritative. Checkout observations do not prove that a JAR was built from that revision."
        LOCK.write_text(json.dumps(observed, indent=2) + "\n")
        print("Updated config/adapters.lock.json. Review the diff and run compatibility checks.")
    else:
        try:
            verify_lock(json.loads(LOCK.read_text()), observed)
        except (OSError, ValueError) as error:
            print(f"Cannot prepare locked runtime: {error}", file=sys.stderr)
            return 1

    refresh_semantic_assets(semantic, PROJECT / ".local/semantic-assets")
    destination = PROJECT / ".local/runtime"
    manifest = {"converter": {"filename": converter.name,
                "sha256": copy_if_changed(converter, destination / "converter.jar")}, "semanticAssetPolicy": "source-current-per-import"}
    manifest["converters"] = {name: {"filename": source.name, "sha256": copy_if_changed(source, destination / target)}
                              for name, (source, target) in converters.items()}
    manifest["dependencyLockSha256"] = sha256(LOCK)
    # Recheck the copied bytes too, in case a build changed an input during staging.
    verify_lock(observed, manifest)
    manifest_path = destination / "runtime-manifest.json"
    manifest_text = json.dumps(manifest, indent=2) + "\n"
    if not manifest_path.exists() or manifest_path.read_text() != manifest_text:
        manifest_path.write_text(manifest_text)
    for name in ("capability-demo.xml", "process-demo.bpmn", "component-demo.puml"):
        copy_if_changed(PROJECT / "fixtures" / name, PROJECT / "app/src/main/resources/fixtures" / name)
    print("Prepared ArchiMate, BPMN and PlantUML converters and offline validation assets.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
