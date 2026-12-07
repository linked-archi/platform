import copy
import importlib.util
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from contract_validation import CONTRACTS, validate, verify_files
from jsonschema import ValidationError

spec = importlib.util.spec_from_file_location("prepare_app", Path(__file__).resolve().parents[1] / "prepare-app.py")
prepare = importlib.util.module_from_spec(spec)
spec.loader.exec_module(prepare)


class ContractTests(unittest.TestCase):
    def example(self, filename):
        return json.loads((CONTRACTS / "examples" / filename).read_text())

    def rejected(self, kind, value):
        with self.assertRaises((ValueError, ValidationError)):
            validate(kind, value)

    def test_default_named_and_blank_node_contexts(self):
        value = self.example("dataset.json")
        for context in ({"kind": "default"}, {"kind": "iri", "value": "urn:example:g"},
                        {"kind": "blank-node", "value": "b1"}):
            with self.subTest(context=context):
                value["graphs"][0]["originalContext"] = context
                validate("dataset", value)
        value["graphs"][0]["originalContext"] = {"kind": "default", "value": "guessed"}
        self.rejected("dataset", value)

    def test_graph_bindings_cannot_alias(self):
        for key in ("id", "storageGraphIri", "originalContext"):
            with self.subTest(key=key):
                value = self.example("dataset.json")
                other = {**value["graphs"][0], "id": "other", "storageGraphIri": "urn:example:other",
                         "originalContext": {"kind": "iri", "value": "urn:example:original"}}
                other[key] = value["graphs"][0][key]
                value["graphs"].append(other)
                self.rejected("dataset", value)

    def test_editable_model_versions_require_all_four_distinct_roles(self):
        value = self.example("model-version-manifest.json")
        validate("model-version-manifest", value)
        provenance = value["graphs"].pop()
        self.rejected("model-version-manifest", value)
        value["graphs"].append({**provenance, "role": "views"})
        self.rejected("model-version-manifest", value)
        value["graphs"][-1]["role"] = "audit"
        self.rejected("model-version-manifest", value)

    def test_editable_model_version_contexts_belong_only_to_rdf4j(self):
        value = self.example("model-version-manifest.json")
        for field in ("logicalIri", "context"):
            with self.subTest(field=field):
                aliased = copy.deepcopy(value)
                aliased["graphs"][1][field] = aliased["graphs"][0][field]
                self.rejected("model-version-manifest", aliased)
        value["backend"] = "git"
        self.rejected("model-version-manifest", value)
        for graph in value["graphs"]:
            del graph["context"]
        validate("model-version-manifest", value)
        value["backend"] = "rdf4j"
        self.rejected("model-version-manifest", value)

    def test_scope_and_revision_are_required(self):
        for key in ("scope", "revisionId"):
            value = self.example("dataset.json"); del value[key]
            self.rejected("dataset", value)

    def test_unicode_semantic_iris_are_accepted(self):
        value = self.example("dataset.json")
        value["graphs"][0]["originalContext"] = {"kind": "iri", "value": "https://example.org/modèle"}
        validate("dataset", value)

    def test_live_observation_does_not_claim_canonical_snapshot(self):
        value = self.example("dataset-live.json")
        value["canonical"] = self.example("dataset.json")["canonical"]
        self.rejected("dataset", value)
        del value["canonical"]; del value["observedAt"]
        self.rejected("dataset", value)

    def test_unknown_versions_and_secrets_rejected(self):
        value = self.example("dataset.json"); value["schemaVersion"] = "v999"
        self.rejected("dataset", value)
        value = self.example("package/manifest.json"); value["credentials"] = {"token": "example"}
        self.rejected("package", value)

    def test_package_references_and_paths(self):
        for path in ("../outside.rq", "/absolute.rq", "a/../../x", "a\\x", "https://example.org/x"):
            value = self.example("package/manifest.json"); value["files"][0]["path"] = path
            self.rejected("package", value)
        value = self.example("package/manifest.json"); value["artifacts"][0]["entrypoint"] = "missing.rq"
        self.rejected("package", value)
        value = self.example("package/manifest.json"); value["files"].append(value["files"][0])
        self.rejected("package", value)

    def test_payload_tampering_and_symlinks(self):
        value = self.example("package/manifest.json")
        verify_files(value, CONTRACTS / "examples/package")
        value["files"][0]["sha256"] = "f" * 64
        with self.assertRaisesRegex(ValueError, "Checksum"):
            verify_files(value, CONTRACTS / "examples/package")
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "queries").symlink_to(CONTRACTS / "examples/package/queries", target_is_directory=True)
            with self.assertRaisesRegex(ValueError, "symlinks"):
                verify_files(self.example("package/manifest.json"), root)

    def test_validation_success_cannot_mask_engine_error_or_zero_targets(self):
        for verdict, count in (("error", 1), ("unsupported", 1), ("conforms", 0)):
            value = self.example("run.json"); value["kind"] = "validation"
            value["validation"] = {"verdict": verdict, "targetCount": count}
            self.rejected("run", value)

    def test_only_converter_drift_requires_explicit_relock(self):
        expected = {"schemaVersion": "linked-archi.adapters-lock/v1", "converters": {"example": "a"},
                    "semanticAssets": {"shape.ttl": "b"}}
        changed = copy.deepcopy(expected); changed["semanticAssets"] = {"shape.ttl": "new classification"}
        prepare.verify_lock(expected, changed)
        changed["converters"] = {}
        with self.assertRaisesRegex(ValueError, "differs"):
            prepare.verify_lock(expected, changed)

    def test_semantic_refresh_switches_complete_bundles_and_retains_previous(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(prepare, "ASSETS", ("core/shape.ttl",)):
            root = Path(directory); source = root / "source"; staged = root / "runtime"
            (source / "core").mkdir(parents=True)
            file = source / "core/shape.ttl"; file.write_text("old classification")
            first = prepare.refresh_semantic_assets(source, staged)
            file.write_text("new classification")
            second = prepare.refresh_semantic_assets(source, staged)
            self.assertNotEqual(first, second)
            self.assertEqual((staged / "current/core/shape.ttl").read_text(), "new classification")
            self.assertEqual((staged / "bundles" / first / "core/shape.ttl").read_text(), "old classification")
            self.assertEqual(second, prepare.refresh_semantic_assets(source, staged))
            manifest = json.loads((staged / "current/manifest.json").read_text())
            self.assertEqual(manifest["files"]["core/shape.ttl"], prepare.sha256(file))
            file.unlink()
            with self.assertRaises(FileNotFoundError): prepare.refresh_semantic_assets(source, staged)
            self.assertEqual((staged / "current").resolve(), (staged / "bundles" / second).resolve())

    def test_semantic_source_change_during_copy_leaves_current_unchanged(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(prepare, "ASSETS", ("shape.ttl",)):
            root = Path(directory); source = root / "source"; source.mkdir(); staged = root / "runtime"
            file = source / "shape.ttl"; file.write_text("original")
            first = prepare.refresh_semantic_assets(source, staged)
            file.write_text("intended update")
            copy = prepare.copy_if_changed
            def changing_copy(src, dst):
                digest = copy(src, dst); src.write_text("concurrent edit"); return digest
            with patch.object(prepare, "copy_if_changed", side_effect=changing_copy):
                with self.assertRaisesRegex(OSError, "changed while"):
                    prepare.refresh_semantic_assets(source, staged)
            self.assertEqual((staged / "current").resolve(), (staged / "bundles" / first).resolve())
            self.assertEqual((staged / "current/shape.ttl").read_text(), "original")

    def test_changed_copy_does_not_replace_staged_dependency(self):
        with tempfile.TemporaryDirectory() as directory:
            source = Path(directory) / "source.jar"
            destination = Path(directory) / "staged.jar"
            source.write_bytes(b"selected artifact"); destination.write_bytes(b"previous artifact")
            with patch.object(prepare.shutil, "copyfile", side_effect=lambda src, dst: dst.write_bytes(b"changed")):
                with self.assertRaisesRegex(OSError, "changed while"):
                    prepare.copy_if_changed(source, destination)
            self.assertEqual(destination.read_bytes(), b"previous artifact")


if __name__ == "__main__":
    unittest.main()
