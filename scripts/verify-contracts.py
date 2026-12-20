#!/usr/bin/env python3
"""Validate schemas, OpenAPI, adapter coverage, synthetic examples and emitted API fixtures."""

import argparse
import json
from pathlib import Path

from jsonschema import Draft202012Validator
from openapi_spec_validator import validate as validate_openapi

from contract_validation import CONTRACTS, ROOT, SCHEMAS, validate, validate_response, verify_files, verify_qualification_evidence, verify_rule_qualification_evidence


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--responses", type=Path, help="Directory emitted by ApiContractTest")
    args = parser.parse_args()
    for schema in SCHEMAS.values():
        Draft202012Validator.check_schema(schema)
    document = json.loads((CONTRACTS / "openapi-local.json").read_text())
    validate_openapi(document)
    validate_openapi(json.loads((CONTRACTS / "openapi-editing.json").read_text()))
    for filename, kind in (("dataset.json", "dataset"), ("dataset-live.json", "dataset"), ("run.json", "run"),
                           ("model-version-manifest.json", "model-version-manifest"),
                           ("workspace-delivery.json", "workspace-delivery")):
        validate(kind, json.loads((CONTRACTS / "examples" / filename).read_text()))
    package = CONTRACTS / "examples/package"
    verify_files(json.loads((package / "manifest.json").read_text()), package)
    adapters = [json.loads(path.read_text()) for path in sorted((CONTRACTS / "adapters").glob("*.json"))]
    expected = {"archimate-exchange", "bpmn", "plantuml", "structurizr", "backstage", "leanix",
                "trig", "nquads", "turtle", "ntriples", "rdfxml", "jsonld"}
    if {row["id"] for row in adapters} != expected or len(adapters) != len(expected):
        raise ValueError("The V1 compatibility matrix must retain all six converters and six RDF syntaxes")
    lock = json.loads((ROOT / "config/adapters.lock.json").read_text())
    qualification_lock = json.loads((ROOT / "config/converter-qualification.lock.json").read_text())
    qualification_report = json.loads((CONTRACTS / "qualification/converters.json").read_text())
    verify_qualification_evidence(qualification_report)
    verify_rule_qualification_evidence(json.loads((CONTRACTS / "qualification/rules.json").read_text()))
    for adapter in adapters:
        validate("adapter", adapter)
        if adapter["platformStatus"] == "local-prototype":
            if adapter["id"] not in lock["converters"] or not (ROOT / adapter["fixture"]).is_file():
                raise ValueError("Implemented adapter needs a lock entry and fixture")
        elif adapter["qualification"] == "converter-fixture-proof":
            if (adapter["id"] not in qualification_lock["converters"]
                    or adapter["qualificationLockKey"] != "converters." + adapter["id"]
                    or adapter["qualificationReport"] != "contracts/qualification/converters.json"
                    or not (ROOT / adapter["fixture"]).is_file()):
                raise ValueError("Qualified converter needs pinned dependencies, fixtures and current evidence")
        elif adapter["qualification"] == "rdf-fixture-proof":
            if (not (ROOT / adapter["fixture"]).is_file()
                    or not all((ROOT / path).is_file() for path in adapter["evidence"])):
                raise ValueError("Qualified RDF subset needs its fixtures and executable evidence")
        elif adapter["qualification"] != "pending":
            raise ValueError("Do not advertise an unqualified adapter as implemented")
    count = 0
    if args.responses:
        fixtures = list(args.responses.glob("*.json"))
        if {path.stem for path in fixtures} != {"Import", "Formats", "Graph", "Capabilities", "Search"}:
            raise ValueError("Expected all five emitted response fixtures; run ApiContractTest first")
        for path in fixtures:
            payload = json.loads(path.read_text())
            validate_response(document, path.stem, payload)
            if path.stem == "Formats" and {row["id"] for row in payload["formats"]} != {
                    row["id"] for row in adapters if row["platformStatus"] == "local-prototype"}:
                raise ValueError("Runtime format discovery and adapter descriptors disagree")
            count += 1
    print(f"PASS: {len(SCHEMAS)} schemas, 2 OpenAPI documents, synthetic examples, 12 adapter descriptors, {count} emitted API responses.")


if __name__ == "__main__":
    main()
