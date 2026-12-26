from pathlib import Path
import re
import unittest

ROOT = Path(__file__).resolve().parents[2]


class HostedImageTests(unittest.TestCase):
    def test_no_file_that_git_ignores_gets_into_the_jars(self):
        # A checkout in use can hold such files, and the clean one of a release does not. The JARs would then differ.
        dockerfile = (ROOT / "containers" / "hosted.Dockerfile").read_text(encoding="utf-8")
        copied = re.findall(r"^COPY (\S+/src/main) \1$", dockerfile, re.MULTILINE)
        self.assertEqual(["app/src/main", "hosted/src/main"], copied)
        removed = re.findall(r"^RUN rm -rf (\S+)$", dockerfile, re.MULTILINE)
        for line in (ROOT / ".gitignore").read_text(encoding="utf-8").splitlines():
            path = line.lstrip("/")
            if path.startswith(tuple(f"{folder}/" for folder in copied)):
                with self.subTest(path):
                    self.assertTrue(path.startswith(tuple(f"{folder}/" for folder in removed)))


if __name__ == "__main__":
    unittest.main()
