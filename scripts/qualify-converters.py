#!/usr/bin/env python3
"""Qualify three file converters with synthetic fixtures; never touch running datasets."""

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile

import pyoxigraph as ox

ROOT = Path(__file__).resolve().parents[1]
WORKSPACE = ROOT.parents[2]
FIXTURES = ROOT / "fixtures/converter-qualification"
LOCK = ROOT / "config/converter-qualification.lock.json"
FAMILIES = ("structurizr", "backstage", "leanix")
BASE = "https://example.org/qualification/"
CORE = "https://meta.linked.archi/core#"
RDF_TYPE = ox.NamedNode("http://www.w3.org/1999/02/22-rdf-syntax-ns#type")
ASSETS = {
    "structurizr": {
        "shapes": ["core/core-shapes.ttl", "modelingLanguages/c4/c4-shapes.ttl", "modelingLanguages/c4/structurizr-shapes.ttl"],
        "ontology": ["core/core-onto.ttl", "modelingLanguages/c4/c4-onto.ttl", "modelingLanguages/c4/structurizr-onto.ttl"],
    },
    "backstage": {
        "shapes": ["core/core-shapes.ttl", "modelingLanguages/backstage/backstage-shapes.ttl"],
        "ontology": ["core/core-onto.ttl", "modelingLanguages/backstage/backstage-onto.ttl"],
    },
    "leanix": {
        "shapes": ["core/core-shapes.ttl", "modelingLanguages/leanIX/leanIX-shapes.ttl"],
        "ontology": ["core/core-onto.ttl", "modelingLanguages/leanIX/leanIX-v4-onto.ttl",
                     "modelingLanguages/leanIX/leanIX-v3-onto.ttl", "extensions/processes/archProcesses.ttl"],
    },
}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def write_json(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(value, indent=2, ensure_ascii=False) + "\n")


def observation(path, selected=()):
    def git(*args):
        return subprocess.run(["git", "-C", str(path), *args], check=True,
                              capture_output=True, text=True, timeout=10).stdout.strip()
    try:
        root = git("rev-parse", "--show-toplevel")
        return {"revision": git("rev-parse", "HEAD"),
                "selectedPathsModified": bool(git("status", "--porcelain", "--", *(selected or (root,))))}
    except (OSError, subprocess.SubprocessError):
        return {"revision": None, "selectedPathsModified": None}


def dependencies():
    jars = {name: Path(os.environ.get(name.upper() + "_CONVERTER_JAR", str(WORKSPACE /
            f"tools/converters/linked-archi-converters/converter-{name}/build/libs/{name}2linkedarchi.jar"))).resolve()
            for name in FAMILIES}
    semantic = Path(os.environ.get("SEMANTIC_ASSETS", str(WORKSPACE / "linked-archi-meta"))).resolve()
    names = sorted({name for family in ASSETS.values() for paths in family.values() for name in paths})
    missing = [path for path in [*jars.values(), *(semantic / name for name in names)] if not path.is_file()]
    if missing:
        raise ValueError("Missing qualification dependencies: " + ", ".join(map(str, missing)))
    entries = {}
    for name, path in jars.items():
        with zipfile.ZipFile(path) as jar:
            manifest = jar.read("META-INF/MANIFEST.MF").decode()
        version = re.search(r"^Implementation-Version: (.+)$", manifest, re.MULTILINE)
        entries[name] = {"filename": path.name, "sha256": digest(path),
                         "version": version.group(1).strip() if version else "unspecified"}
    pins = {"schemaVersion": "linked-archi.converter-qualification-lock/v1", "converters": entries,
            "semanticAssets": {name: digest(semantic / name) for name in names}}
    return jars, semantic, pins


def check_lock(expected, actual):
    for key in ("schemaVersion", "converters", "semanticAssets"):
        if expected.get(key) != actual[key]:
            raise ValueError(f"Qualification dependency drift in {key}. Restore the pinned inputs or intentionally "
                             "run make lock-converter-qualification, review the diff and requalify.")


def typed(store, iri):
    return {quad.subject for quad in store.quads_for_pattern(None, RDF_TYPE, ox.NamedNode(iri), None)}


def inspect(store):
    counts = {key: len(typed(store, CORE + term)) for key, term in
              (("elements", "Element"), ("relationships", "QualifiedRelationship"), ("views", "View"))}
    graphs = sorted(graph.value for graph in store.named_graphs())
    return {"counts": counts, "graphs": graphs, "statements": len(store)}


def identity_signature(store):
    """Compare semantic facts, independent of provenance paths and generated folder blank nodes."""
    return sorted(str(quad) for quad in store if isinstance(quad.graph_name, ox.NamedNode)
                  and "/graph/semantic" in quad.graph_name.value)


def check_dataset(case, store):
    actual = inspect(store)
    if actual["counts"] != case["counts"]:
        raise ValueError(f"Count mismatch: expected {case['counts']}, got {actual['counts']}")
    slug = "c4" if case["family"] == "structurizr" else case["family"]
    expected_graphs = sorted(BASE + slug + "/synthetic/graph/" + name for name in case["graphs"])
    if actual["graphs"] != expected_graphs:
        raise ValueError("Original graph roles/identities changed")
    for name, expected in case.get("types", {}).items():
        if len(typed(store, case["typeNamespace"] + name)) != expected:
            raise ValueError(f"Type mapping mismatch: {name}")
    for query in case.get("ask", []):
        if not bool(store.query(query)):
            raise ValueError("Semantic identity/containment assertion failed")
    if "reifiedTriples" in case:
        terms = sum(isinstance(q.object, ox.Triple) for q in store.quads_for_pattern(
            None, ox.NamedNode("http://www.w3.org/1999/02/22-rdf-syntax-ns#reifies"), None, None))
        if terms != case["reifiedTriples"]:
            raise ValueError("Relationship triple-term bridge count changed")
        actual["reifiedTriples"] = terms
    return actual


def run(command, directory, label):
    result = subprocess.run(command, cwd=directory, stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, timeout=90)
    (directory / (label + ".log")).write_text(result.stdout)
    return result


def convert_command(java, jar, case, source, output):
    result = [java, "-Xmx512m", "-jar", str(jar), "convert", str(source), "--base-iri", BASE,
              "--model-id", "synthetic", "--require-id", "--emit-direct-rel-triples", "--format", "TRIG",
              "--run-timestamp", "none", "--git-provenance", "off", "--output", str(output)]
    result.extend(case.get("args", []))
    for flag, filename in case.get("fixtureArgs", {}).items():
        result.extend([flag, str(FIXTURES / filename)])
    return result


def load(path):
    store = ox.Store()
    store.load(path=str(path), format=ox.RdfFormat.TRIG)
    return store


def check_case(case, java, jar, semantic, directory):
    source = FIXTURES / case["input"]
    output = directory / "model.trig"
    result = run(convert_command(java, jar, case, source, output), directory, "convert")
    record = {"id": case["id"], "family": case["family"], "exit": result.returncode,
              "diagnostics": [line for line in result.stdout.splitlines() if re.match(r"^\[(WARN|INFO)\]", line)]}
    if result.returncode != case["exit"]:
        raise ValueError(f"Expected converter exit {case['exit']}, got {result.returncode}; see convert.log")
    if case.get("errorContains", "") not in result.stdout:
        raise ValueError("Expected error diagnostic is absent")
    if case["exit"] != 0:
        if output.exists():
            raise ValueError("Rejected input left a published RDF artifact")
        return record
    store = load(output)
    record.update(check_dataset(case, store))
    for fragment in case.get("diagnostics", []):
        if fragment not in "\n".join(record["diagnostics"]):
            raise ValueError(f"Missing mapping-loss diagnostic: {fragment}")
    for fragment in case.get("absentDiagnostics", []):
        if fragment in "\n".join(record["diagnostics"]):
            raise ValueError(f"Mapping configuration did not resolve diagnostic: {fragment}")
    if case.get("repeat"):
        renamed = directory / ("renamed" + source.suffix)
        if source.is_dir():
            shutil.copytree(source, renamed)
        else:
            shutil.copyfile(source, renamed)
        repeated = directory / "renamed.trig"
        again = run(convert_command(java, jar, case, renamed, repeated), directory, "repeat")
        if again.returncode != 0 or identity_signature(store) != identity_signature(load(repeated)):
            raise ValueError("Renaming input changed semantic facts despite the explicit model ID")
        record["renameIdentity"] = "passed"
    if "mappingExit" in case:
        command = [java, "-Xmx512m", "-jar", str(jar), "mapping-report", str(source),
                   "--fail-on-unmapped", *case.get("mappingArgs", case.get("args", []))]
        if "--type-mapping" in case.get("fixtureArgs", {}):
            command.extend(["--type-mapping", str(FIXTURES / case["fixtureArgs"]["--type-mapping"])])
        mapping = run(command, directory, "mapping")
        if mapping.returncode != case["mappingExit"]:
            raise ValueError("LeanIX mapping gate disagrees with the expected mapping coverage")
        if case.get("mappingContains", "") not in mapping.stdout:
            raise ValueError("LeanIX mapping report is missing its expected coverage explanation")
        record["mappingExit"] = mapping.returncode
        record["mappingNotes"] = [line.strip() for line in mapping.stdout.splitlines() if line.strip().startswith("n/a")]
    if "validate" in case:
        report = directory / "validation.ttl"
        command = [java, "-Xmx768m", "-jar", str(jar), "validate", "--input", str(output),
                   "--offline", "--no-store", "--report", str(report)]
        for option, names in ASSETS[case["family"]].items():
            for name in names:
                command.extend(["--" + option, str(semantic / name)])
        validation = run(command, directory, "validate")
        expected = 0 if case["validate"] == "conforms" else 1
        coverage = re.search(r"Shape coverage: (\d+)/(\d+) target class", validation.stdout)
        if validation.returncode != expected or not coverage or int(coverage[1]) == 0:
            raise ValueError("Validation verdict or target coverage differs; see validate.log")
        if report.exists():
            parsed = ox.Store(); parsed.load(path=str(report), format=ox.RdfFormat.TURTLE)
            values = {q.object.value for q in parsed.quads_for_pattern(
                None, ox.NamedNode("http://www.w3.org/ns/shacl#conforms"), None, None)}
            if values != {"true" if expected == 0 else "false"}:
                raise ValueError("SHACL report contradicts the exit status")
        elif expected != 0:
            raise ValueError("Nonconformance requires a retained SHACL report")
        record["validation"] = {"verdict": case["validate"], "matchedTargetClasses": int(coverage[1]),
                                "declaredTargetClasses": int(coverage[2]), "reportPresent": report.exists()}
    if "integrationGate" in case:
        record["integrationGate"] = case["integrationGate"]
    return record


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--update-lock", action="store_true", help="Accept current qualification dependencies, without changing the runtime lock")
    parser.add_argument("--write-summary", action="store_true", help="Write public synthetic test evidence after all probes pass")
    args = parser.parse_args()
    jars, semantic, pins = dependencies()
    if args.update_lock:
        pins["sourceObservations"] = {
            "converters": {name: observation(path.parent) for name, path in jars.items()},
            "semanticAssets": observation(semantic, tuple(pins["semanticAssets"])),
        }
        pins["buildProvenance"] = "Pinned prebuilt JARs, not a reproducible source build. Checkout observations do not attest build provenance."
        write_json(LOCK, pins)
        print("Updated qualification lock only. Review the diff, then run make qualify-converters.")
        return 0
    check_lock(json.loads(LOCK.read_text()), pins)
    default_java = "/opt/homebrew/opt/openjdk@25/bin/java"
    java = os.environ.get("JAVA_BIN", default_java if Path(default_java).is_file() else "java")
    version = subprocess.run([java, "-version"], capture_output=True, text=True, check=True, timeout=10)
    java_version = (version.stderr or version.stdout).splitlines()[0]
    major = re.search(r'version "(\d+)', java_version)
    if not major or int(major[1]) < 25:
        raise ValueError("Converter qualification requires Java 25 or newer. Set JAVA_BIN to its java executable.")
    suite = json.loads((FIXTURES / "suite.json").read_text())
    root = ROOT / ".local/converter-qualification"; root.mkdir(parents=True, exist_ok=True)
    evidence = Path(tempfile.mkdtemp(prefix="run-", dir=root))
    report = {"schemaVersion": "linked-archi.converter-qualification-report/v1", "synthetic": True,
              "createdAt": datetime.now(timezone.utc).isoformat(), "java": java_version,
              "dependencyLockSha256": digest(LOCK),
              "verifierSha256": digest(Path(__file__)),
              "fixtureSha256": {p.relative_to(FIXTURES).as_posix(): digest(p) for p in sorted(FIXTURES.rglob("*")) if p.is_file()},
              "cases": [], "passed": True, "platformIntegration": "not-implemented"}
    print(f"Qualification evidence: {evidence}", flush=True)
    for case in suite["cases"]:
        directory = evidence / case["id"]; directory.mkdir()
        try:
            record = check_case(case, java, jars[case["family"]], semantic, directory)
            record["passed"] = True
        except (OSError, ValueError, subprocess.SubprocessError) as error:
            record = {"id": case["id"], "family": case["family"], "passed": False, "error": str(error)}
            report["passed"] = False
        report["cases"].append(record)
        print(f"{'PASS' if record['passed'] else 'FAIL'} {case['id']}" + (": " + record["error"] if not record["passed"] else ""), flush=True)
    # Fail if dependencies or fixtures changed during the run; evidence must identify actual inputs.
    check_lock(pins, dependencies()[2])
    if report["fixtureSha256"] != {p.relative_to(FIXTURES).as_posix(): digest(p) for p in sorted(FIXTURES.rglob("*")) if p.is_file()}:
        raise ValueError("Qualification fixtures changed during execution")
    write_json(evidence / "report.json", report)
    if report["passed"] and args.write_summary:
        write_json(ROOT / "contracts/qualification/converters.json", report)
    print(f"{'PASS' if report['passed'] else 'FAIL'}: {len(report['cases'])} converter probes. Runtime upload formats are unchanged.")
    return 0 if report["passed"] else 1


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, subprocess.SubprocessError) as error:
        print(f"Qualification failed: {error}", file=sys.stderr)
        sys.exit(1)
