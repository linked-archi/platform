#!/usr/bin/env python3
"""Fetch the converters the platform runs: the JARs of one release of linked-archi/converters.

The release's JARs go to .local/converters/<version>/, with its SHA256SUMS, SOURCE_REVISION, SOURCE_URL and
VERSION, and the folder is put in place only when each JAR and record matches SHA256SUMS. The locks pin the
JARs' own hashes; the release records say where they came from.

The scripts that run a converter import this module. CONVERTER_JAR (the ArchiMate converter) and
<NAME>_CONVERTER_JAR (BPMN_CONVERTER_JAR, STRUCTURIZR_CONVERTER_JAR and so on) name another JAR, such as a
build of a converters checkout. CONVERTERS_RELEASE names another release.
"""

import argparse
import hashlib
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import urllib.request

PROJECT = Path(__file__).resolve().parents[1]
RELEASE = "1.4.0"
REPOSITORY = "https://github.com/linked-archi/converters"
# The converters the platform runs, by the names its scripts give them, each with its file in the release.
JARS = {
    "archimate": "archimate2linkedarchi.jar",
    "bpmn": "bpmn2linkedarchi.jar",
    "plantuml": "plantuml2linkedarchi.jar",
    "structurizr": "structurizr2linkedarchi.jar",
    "backstage": "backstage2linkedarchi.jar",
    "leanix": "leanix2linkedarchi.jar",
}
RECORDS = ("SHA256SUMS", "SOURCE_REVISION", "SOURCE_URL", "VERSION")


def release():
    """The release the scripts run the converters of."""
    return os.environ.get("CONVERTERS_RELEASE", RELEASE)


def folder(version=None):
    return PROJECT / ".local/converters" / (version or release())


def variable(name):
    return "CONVERTER_JAR" if name == "archimate" else name.upper() + "_CONVERTER_JAR"


def converter_jar(name):
    """The JAR the scripts run as converter `name`: the one its variable names, or the release's."""
    return Path(os.environ.get(variable(name), str(folder() / JARS[name]))).resolve()


def missing_help():
    return (f"Run make converters to fetch the converters' release {release()}, or set CONVERTER_JAR and "
            "<NAME>_CONVERTER_JAR to other JARs.")


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def read(path):
    return path.read_text(encoding="utf-8").strip()


def observation(jar):
    """Provenance only: the release a JAR was fetched from, or the checkout it was built in and whether that had changes."""
    here = jar.parent
    if all((here / name).is_file() for name in ("VERSION", "SOURCE_REVISION", "SOURCE_URL")):
        return {"release": read(here / "VERSION"), "revision": read(here / "SOURCE_REVISION"),
                "repository": read(here / "SOURCE_URL")}

    def git(*args):
        return subprocess.run(["git", "-C", str(here), *args], check=True,
                              capture_output=True, text=True, timeout=15).stdout.strip()
    try:
        root = git("rev-parse", "--show-toplevel")
        return {"revision": git("rev-parse", "HEAD"), "selectedPathsModified": bool(git("status", "--porcelain", "--", root))}
    except (OSError, subprocess.SubprocessError):
        return {"revision": None, "selectedPathsModified": None}


def checksums(text):
    """SHA256SUMS as file name to digest: lines of a digest and a name, which may start with ./ or *."""
    sums = {}
    for line in text.splitlines():
        if line.strip():
            digest, name = line.split(maxsplit=1)
            sums[name.strip().removeprefix("*").removeprefix("./")] = digest.lower()
    return sums


def check(directory, version):
    """Refuses a folder whose files are not the release's: its VERSION, and every file against SHA256SUMS."""
    recorded = read(directory / "VERSION")
    if recorded != version:
        raise ValueError(f"The release v{version} says it is {recorded}.")
    sums = checksums((directory / "SHA256SUMS").read_text(encoding="utf-8"))
    for name in (*JARS.values(), "SOURCE_REVISION", "SOURCE_URL", "VERSION"):
        if name not in sums:
            raise ValueError(f"The release's SHA256SUMS does not list {name}.")
        if sha256(directory / name) != sums[name]:
            raise ValueError(f"{name} does not match the release's SHA256SUMS.")


def download(url, target):
    with urllib.request.urlopen(url, timeout=300) as answer, target.open("wb") as file:
        shutil.copyfileobj(answer, file)


def fetch(version):
    target = folder(version)
    if target.is_dir():
        try:
            check(target, version)
            print(f"The converters of release {version} are in {target}")
            return
        except (OSError, ValueError):
            pass
    target.parent.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix=f".{version}.", dir=target.parent))
    try:
        for name in (*RECORDS, *JARS.values()):
            download(f"{REPOSITORY}/releases/download/v{version}/{name}", work / name)
        check(work, version)
        if target.exists():
            shutil.rmtree(target)
        work.replace(target)
    finally:
        shutil.rmtree(work, ignore_errors=True)
    print(f"Fetched the converters of release {version} ({read(target / 'SOURCE_REVISION')}) into {target}")


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--release", default=release(), help="the release to fetch, without the v")
    parser.add_argument("--jar", choices=sorted(JARS), help="print the JAR the scripts run as this converter, and stop")
    args = parser.parse_args()
    if args.jar:
        print(converter_jar(args.jar))
        return
    try:
        fetch(args.release)
    except (OSError, ValueError) as error:
        parser.exit(1, f"error: {error}\n")


if __name__ == "__main__":
    main()
