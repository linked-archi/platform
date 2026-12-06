import copy
import json
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from contract_validation import CONTRACTS, validate, verify_qualification_evidence, verify_rule_qualification_evidence
from jsonschema import ValidationError


class QualificationEvidenceTests(unittest.TestCase):
    def report(self):
        return json.loads((CONTRACTS / "qualification/converters.json").read_text())

    def test_current_evidence_matches_pins_fixtures_and_verifier(self):
        verify_qualification_evidence(self.report())

    def test_stale_dependencies_fixtures_and_verifier_are_rejected(self):
        for key in ("dependencyLockSha256", "fixtureSha256", "verifierSha256"):
            with self.subTest(key=key):
                report = self.report(); report[key] = "stale"
                with self.assertRaisesRegex(ValueError, "changed"):
                    verify_qualification_evidence(report)

    def test_failed_or_missing_cases_cannot_qualify(self):
        report = self.report(); report["cases"].pop()
        with self.assertRaisesRegex(ValueError, "missing"):
            verify_qualification_evidence(report)
        report = self.report(); report["cases"][0]["passed"] = False
        with self.assertRaisesRegex(ValueError, "failed"):
            verify_qualification_evidence(report)

    def test_known_gaps_must_remain_visible(self):
        report = self.report()
        case = next(case for case in report["cases"] if "integrationGate" in case)
        del case["integrationGate"]
        with self.assertRaisesRegex(ValueError, "integration gate"):
            verify_qualification_evidence(report)

    def test_rule_evidence_is_current_and_rejects_stale_or_incomplete_results(self):
        report = json.loads((CONTRACTS / "qualification/rules.json").read_text())
        verify_rule_qualification_evidence(report)
        for field in ("dependencyLockSha256", "qualificationSourceSha256"):
            changed = copy.deepcopy(report); changed[field] = "stale"
            with self.assertRaisesRegex(ValueError, "changed"):
                verify_rule_qualification_evidence(changed)
        missing = copy.deepcopy(report); missing["cases"].pop()
        with self.assertRaisesRegex(ValueError, "missing"):
            verify_rule_qualification_evidence(missing)
        failed = copy.deepcopy(report); failed["cases"][0]["passed"] = False
        with self.assertRaisesRegex(ValueError, "failed"):
            verify_rule_qualification_evidence(failed)
        enabled = copy.deepcopy(report); enabled["platformIntegration"] = "implemented"
        with self.assertRaisesRegex(ValueError, "outcome"):
            verify_rule_qualification_evidence(enabled)
        hidden = copy.deepcopy(report); hidden["observations"].pop("time.derivation")
        with self.assertRaisesRegex(ValueError, "gates"):
            verify_rule_qualification_evidence(hidden)

    def test_rdf_qualification_is_limited_to_planned_runtime_formats(self):
        for family in ("trig", "nquads", "turtle", "ntriples", "rdfxml", "jsonld"):
            descriptor = json.loads((CONTRACTS / f"adapters/{family}.json").read_text())
            validate("adapter", descriptor)
            descriptor["platformStatus"] = "local-prototype"
            with self.assertRaises(ValidationError):
                validate("adapter", descriptor)

    def test_qualification_does_not_advertise_runtime_support(self):
        descriptor = json.loads((CONTRACTS / "adapters/leanix.json").read_text())
        validate("adapter", descriptor)
        changed = copy.deepcopy(descriptor); changed["platformStatus"] = "local-prototype"
        with self.assertRaises(ValidationError):
            validate("adapter", changed)


if __name__ == "__main__":
    unittest.main()
