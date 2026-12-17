#!/usr/bin/env python3
"""Run JVM regression tests in the pinned build image, then validate their emitted API fixtures.

The image has no git and no node program, so the tests that start them are disabled here by
LINKED_ARCHI_TEST_WITHOUT_GIT and LINKED_ARCHI_TEST_WITHOUT_NODE. They run with the host's `./gradlew :app:test`.
The run keeps a task history of its own, so that the host's next test run is not taken as up to date on results
that left those tests out.
"""

from pathlib import Path
import shutil
import subprocess
import sys

ROOT = Path(__file__).resolve().parents[1]


def main():
    settings = dict(line.split("=", 1) for line in (ROOT / "config/runtime.env").read_text().splitlines()
                    if line and not line.startswith("#"))
    image = settings["BUILD_JDK_IMAGE"]
    if "@sha256:" not in image:
        raise ValueError("The JDK test image must be digest-pinned")
    # Only generated response evidence is removed, so stale files cannot pass verification.
    evidence = ROOT / "app/build/contract-fixtures"
    if evidence.exists():
        shutil.rmtree(evidence)
    subprocess.run(["docker", "run", "--rm", "-v", f"{ROOT}:/build", "-w", "/build",
                    "-e", "GRADLE_USER_HOME=/build/.local/gradle-cache", "-e", "LINKED_ARCHI_TEST_WITHOUT_GIT=1", "-e", "LINKED_ARCHI_TEST_WITHOUT_NODE=1", image, "./gradlew", "--no-daemon", "--console=plain", "--rerun-tasks",
                    "--project-cache-dir", "/build/.local/gradle-image-history", ":app:test"],
                   cwd=ROOT, check=True, timeout=600)
    subprocess.run([sys.executable, "scripts/verify-contracts.py", "--responses", str(evidence)],
                   cwd=ROOT, check=True, timeout=60)


if __name__ == "__main__":
    main()
