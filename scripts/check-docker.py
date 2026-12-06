#!/usr/bin/env python3
"""Fail promptly when the Docker engine is unavailable, before starting Compose."""

import argparse
import math
import subprocess
import sys


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--timeout", type=float, default=15, help="Engine readiness timeout in seconds")
    args = parser.parse_args()
    if not math.isfinite(args.timeout) or args.timeout <= 0:
        parser.error("--timeout must be finite and positive")

    print("Checking Docker engine readiness...", flush=True)
    try:
        result = subprocess.run(
            ["docker", "info", "--format", "{{.ServerVersion}}"],
            capture_output=True,
            text=True,
            timeout=args.timeout,
        )
    except FileNotFoundError:
        print("Docker CLI was not found. Install Docker and ensure docker is on PATH.", file=sys.stderr)
        return 1
    except subprocess.TimeoutExpired:
        print(f"Docker engine did not respond within {args.timeout:g} seconds.", file=sys.stderr)
        print("Start or recover the Docker engine, then retry. On macOS, check Docker Desktop.", file=sys.stderr)
        print("RDF4J has not been built or started by this command.", file=sys.stderr)
        return 1

    if result.returncode != 0 or not result.stdout.strip():
        print("Docker engine is unavailable.", file=sys.stderr)
        if result.stderr.strip():
            print(result.stderr.strip(), file=sys.stderr)
        print("Start Docker and confirm docker info succeeds, then retry.", file=sys.stderr)
        return 1

    print(f"Docker engine {result.stdout.strip()} is ready.")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except KeyboardInterrupt:
        sys.exit(130)
