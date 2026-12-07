"""Offline structural/integrity checks; not an authorization or execution engine."""

import hashlib
import json
from pathlib import Path

from jsonschema import Draft202012Validator, FormatChecker
from referencing import Registry, Resource

ROOT = Path(__file__).resolve().parents[1]
CONTRACTS = ROOT / "contracts"
SCHEMAS = {path.stem.removesuffix(".schema"): json.loads(path.read_text())
           for path in (CONTRACTS / "schemas").glob("*.json")}
# All schema references are resolved from this explicit local registry. No URL fetching.
REGISTRY = Registry().with_resources((schema["$id"], Resource.from_contents(schema))
                                     for schema in SCHEMAS.values())


def validate(kind, instance):
    Draft202012Validator(SCHEMAS[kind], registry=REGISTRY,
                         format_checker=FormatChecker()).validate(instance)
    if kind == "dataset":
        unique([graph["id"] for graph in instance["graphs"]], "graph ID")
        unique([graph["storageGraphIri"] for graph in instance["graphs"]], "storage graph")
        unique([json.dumps(graph["originalContext"], sort_keys=True) for graph in instance["graphs"]],
               "original context")
    elif kind == "model-version-manifest":
        unique([graph["logicalIri"] for graph in instance["graphs"]], "logical graph IRI")
        if instance["backend"] == "rdf4j":
            unique([graph["context"] for graph in instance["graphs"]], "physical context")
    elif kind == "package":
        paths = [file["path"] for file in instance["files"]]
        unique(paths, "payload path")
        unique([(artifact["logicalId"], artifact["version"]) for artifact in instance["artifacts"]],
               "artifact revision")
        for artifact in instance["artifacts"]:
            for path in [artifact["entrypoint"],
                         *(test[key] for test in artifact["tests"] for key in ("fixture", "expected"))]:
                if path not in paths:
                    raise ValueError(f"Unlisted package payload: {path}")


def unique(values, label):
    if len(values) != len(set(values)):
        raise ValueError(f"Duplicate {label}")


def verify_files(manifest, directory):
    """Check an already-extracted fixture directory; this is not a ZIP importer."""
    validate("package", manifest)
    root = directory.resolve()
    for item in manifest["files"]:
        path = root / item["path"]
        if not path.resolve().is_relative_to(root) or any(
                parent.is_symlink() for parent in (path, *path.parents) if parent != root):
            raise ValueError("Payload symlinks and paths outside the package are forbidden")
        if not path.is_file() or path.stat().st_size != item["bytes"]:
            raise ValueError(f"Missing payload or size mismatch: {item['path']}")
        with path.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
        if digest != item["sha256"]:
            raise ValueError(f"Checksum mismatch: {item['path']}")


def validate_response(document, schema_name, payload):
    # OpenAPI components use local JSON pointers; no remote references are needed.
    schema = {"$ref": f"#/components/schemas/{schema_name}", "components": document["components"]}
    Draft202012Validator(schema, format_checker=FormatChecker()).validate(payload)


def verify_qualification_evidence(report):
    """Reject stale/incomplete converter evidence; this does not enable runtime uploads."""
    def digest(path):
        return hashlib.sha256(path.read_bytes()).hexdigest()
    if (report.get("schemaVersion") != "linked-archi.converter-qualification-report/v1"
            or report.get("passed") is not True or report.get("synthetic") is not True
            or report.get("platformIntegration") != "not-implemented"):
        raise ValueError("Invalid converter qualification outcome")
    if report.get("dependencyLockSha256") != digest(ROOT / "config/converter-qualification.lock.json"):
        raise ValueError("Qualification dependency lock changed; requalify")
    if report.get("verifierSha256") != digest(ROOT / "scripts/qualify-converters.py"):
        raise ValueError("Qualification verifier changed; requalify")
    fixtures = ROOT / "fixtures/converter-qualification"
    if report.get("fixtureSha256") != {p.relative_to(fixtures).as_posix(): digest(p)
                                      for p in sorted(fixtures.rglob("*")) if p.is_file()}:
        raise ValueError("Qualification fixtures changed; requalify")
    suite = json.loads((fixtures / "suite.json").read_text())
    expected = {case["id"]: case for case in suite["cases"]}
    actual = report.get("cases", [])
    if len(actual) != len(expected) or {case["id"] for case in actual} != set(expected):
        raise ValueError("Qualification evidence is missing or duplicates a case")
    for case in actual:
        definition = expected[case["id"]]
        if (case.get("passed") is not True or case.get("family") != definition["family"]
                or case.get("exit") != definition["exit"]):
            raise ValueError("Qualification case failed or disagrees with its definition")
        if "counts" in definition and case.get("counts") != definition["counts"]:
            raise ValueError("Qualification counts disagree with fixture expectations")
        if "integrationGate" in definition and case.get("integrationGate") != definition["integrationGate"]:
            raise ValueError("Qualification cannot hide a platform integration gate")
        if "validate" in definition and case.get("validation", {}).get("verdict") != definition["validate"]:
            raise ValueError("Qualification validation verdict disagrees with fixture expectations")


def verify_rule_qualification_evidence(report):
    """Verify pinned, synthetic rule evidence without loading assets or running an engine."""
    import importlib.util
    spec = importlib.util.spec_from_file_location("rule_qualification", ROOT / "scripts/qualify-rules.py")
    runner = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(runner)
    if (report.get("schemaVersion") != "linked-archi.rule-qualification/v1"
            or report.get("passed") is not True or report.get("syntheticOnly") is not True
            or report.get("platformIntegration") != "not-implemented"):
        raise ValueError("Invalid rule qualification outcome")
    if report.get("dependencyLockSha256") != runner.sha(runner.LOCK):
        raise ValueError("Rule qualification lock changed; requalify")
    if report.get("qualificationSourceSha256") != runner.source_hash():
        raise ValueError("Rule qualification source changed; requalify")
    expected = json.loads((runner.MODULE / "cases.json").read_text())["cases"]
    actual = report.get("cases", [])
    ids = lambda rows: {(case["class"], case["name"]) for case in rows}
    if len(actual) != len(expected) or ids(actual) != ids(expected):
        raise ValueError("Rule qualification cases are missing or duplicated")
    if not all(case.get("passed") is True for case in actual):
        raise ValueError("Rule qualification case failed")
    observations = report.get("observations", {})
    if observations.get("time.derivation") != "gated-legacy-rdf-star-and-missing-dependent-rule-order":
        raise ValueError("Rule qualification cannot hide the TIME integration gates")
    if len(report.get("gates", [])) < 4:
        raise ValueError("Rule qualification must retain its integration gates")
