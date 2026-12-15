import hashlib
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import converter_release as release


def write_release(directory, version="1.4.0", prefix="./"):
    """A release folder as the converters publish one: the JARs, the records, and SHA256SUMS over them."""
    files = {name: f"{name} bytes".encode() for name in release.JARS.values()}
    files.update({"VERSION": f"{version}\n".encode(), "SOURCE_REVISION": b"a" * 40 + b"\n",
                  "SOURCE_URL": b"https://github.com/linked-archi/converters\n"})
    for name, content in files.items():
        (directory / name).write_bytes(content)
    sums = "".join(f"{hashlib.sha256(content).hexdigest()}  {prefix}{name}\n" for name, content in files.items())
    (directory / "SHA256SUMS").write_text(sums)


class ConverterReleaseTests(unittest.TestCase):
    def test_checksums_read_names_with_or_without_a_prefix(self):
        sums = release.checksums("AB  ./a.jar\ncd *b.jar\nef  c.jar\n\n")
        self.assertEqual({"a.jar": "ab", "b.jar": "cd", "c.jar": "ef"}, sums)

    def test_a_release_folder_is_taken_only_as_its_checksums_say(self):
        with tempfile.TemporaryDirectory() as name:
            directory = Path(name)
            write_release(directory)
            release.check(directory, "1.4.0")
            with self.assertRaisesRegex(ValueError, "says it is 1.4.0"):
                release.check(directory, "1.5.0")
            (directory / "bpmn2linkedarchi.jar").write_bytes(b"changed")
            with self.assertRaisesRegex(ValueError, "bpmn2linkedarchi.jar does not match"):
                release.check(directory, "1.4.0")

    def test_a_release_without_a_checksum_for_a_jar_is_refused(self):
        with tempfile.TemporaryDirectory() as name:
            directory = Path(name)
            write_release(directory, prefix="")
            sums = directory / "SHA256SUMS"
            sums.write_text("".join(line + "\n" for line in sums.read_text().splitlines() if "leanix" not in line))
            with self.assertRaisesRegex(ValueError, "does not list leanix2linkedarchi.jar"):
                release.check(directory, "1.4.0")

    def test_a_jar_of_a_release_records_the_release_and_its_revision(self):
        with tempfile.TemporaryDirectory() as name:
            directory = Path(name)
            write_release(directory)
            self.assertEqual({"release": "1.4.0", "revision": "a" * 40,
                              "repository": "https://github.com/linked-archi/converters"},
                             release.observation(directory / "leanix2linkedarchi.jar"))

    def test_the_scripts_run_the_release_unless_a_variable_names_another_jar(self):
        with mock.patch.dict(os.environ, {}, clear=False):
            for variable in ("CONVERTER_JAR", "BPMN_CONVERTER_JAR", "CONVERTERS_RELEASE"):
                os.environ.pop(variable, None)
            self.assertEqual(release.PROJECT / ".local/converters" / release.RELEASE / "bpmn2linkedarchi.jar",
                             release.converter_jar("bpmn"))
            os.environ["CONVERTER_JAR"] = "/elsewhere/archimate.jar"
            os.environ["BPMN_CONVERTER_JAR"] = "/elsewhere/bpmn.jar"
            self.assertEqual(Path("/elsewhere/archimate.jar"), release.converter_jar("archimate"))
            self.assertEqual(Path("/elsewhere/bpmn.jar"), release.converter_jar("bpmn"))


if __name__ == "__main__":
    unittest.main()
