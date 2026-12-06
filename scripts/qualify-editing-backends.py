#!/usr/bin/env python3
"""Run the Phase B contract against each real, disposable editing backend."""

import argparse
from contextlib import contextmanager, ExitStack
import hashlib
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
from urllib.error import HTTPError
from urllib.request import Request, urlopen
from uuid import uuid4


ROOT = Path(__file__).resolve().parents[1]
DRIVER_CONFIG = "LINKED_ARCHI_EDITING_DRIVER_CONFIG"
MODEL = "org.linkedarchi.platform.editing.EditingPlatformApp"
ROLES = ["model", "semantic", "views", "provenance"]


def sha256(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def http(url, method="GET", token=None, body=None):
    headers = {"Authorization": f"Bearer {token}"} if token else {}
    data = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body).encode("utf-8")
    try:
        response = urlopen(Request(url, data=data, method=method, headers=headers), timeout=60)
    except HTTPError as error:
        response = error
    with response:
        text = response.read().decode("utf-8")
        payload = json.loads(text) if response.headers.get_content_type() == "application/json" else text
        return {"status": response.status, "body": payload}


def driver(config, request):
    operation = request["operationId"]
    path = request["pathParameters"]
    body = request.get("body")
    if operation == "provision":
        model = config["model"]
        destination = Path(config["gitInbox"]) / config["tenant"] / model
        body = dict(body)
        shutil.copytree(body.pop("gitRepository"), destination)
        body["modelId"] = model
        method, route = "POST", "/editing/models"
    elif operation == "ingestGit":
        method, route = "POST", "/editing/models/{modelId}/branches/{branchId}/git".format(**path)
    else:
        routes = json.loads((ROOT / "contracts/openapi-editing.json").read_text())["paths"]
        method, route = next(
            (method.upper(), template.format(**path))
            for template, methods in routes.items() for method, details in methods.items()
            if isinstance(details, dict) and details.get("operationId") == operation
        )
    return http(config["url"] + route, method, config["tokens"][request["principal"]], body)


@contextmanager
def rdf4j():
    project = f"la-editing-{uuid4().hex[:12]}"
    compose = ["docker", "compose", "--env-file", "config/runtime.env", "--project-name", project]
    env = {**os.environ, "RDF4J_PORT": "0"}
    try:
        subprocess.run(compose + ["up", "-d", "--wait", "--wait-timeout", "180", "rdf4j"],
                       cwd=ROOT, env=env, check=True, timeout=220)
        bound = subprocess.check_output(compose + ["port", "rdf4j", "8080"], cwd=ROOT, env=env, text=True, timeout=20)
        port = int(bound.strip().rsplit(":", 1)[1])
        yield f"http://127.0.0.1:{port}/rdf4j-server"
    finally:
        subprocess.run(compose + ["down", "--volumes"], cwd=ROOT, env=env, check=True, timeout=45)


@contextmanager
def service(java, jar, config_file, log):
    with log.open("w+", encoding="utf-8") as output:
        process = subprocess.Popen([java, "-cp", str(jar), MODEL, str(config_file)], cwd=ROOT,
                                   stdout=output, stderr=subprocess.STDOUT)
        try:
            for _ in range(160):
                text = log.read_text(encoding="utf-8")
                match = re.search(r"editing backend listening at (http://127\.0\.0\.1:\d+)", text)
                if match is not None:
                    yield match[1]
                    break
                if process.poll() is not None:
                    raise RuntimeError("The editing service failed to start.")
                time.sleep(0.25)
            else:
                raise TimeoutError("The editing service did not start.")
        except Exception:
            print(log.read_text(encoding="utf-8"), file=sys.stderr)
            raise
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=10)


def qualify(backend, args, folder, store):
    folder.mkdir()
    inbox = folder / "inbox"
    inbox.mkdir()
    tenant = "qualification"
    model = f"shop-{uuid4().hex}"
    grants = {
        "fixture": (["provision"], ROLES, []),
        "workspace-editor": (["edit"], ROLES, ROLES),
        "git-ingress": (["ingest"], ROLES, ROLES),
        "reviewer": (["publish"], ROLES, ROLES),
        "reader": ([], ROLES, []),
        "scoped-reader": ([], ROLES[:-1], []),
        "scoped-editor": (["edit"], ROLES[:-1], ROLES[:-1]),
    }
    tokens = {name: secrets.token_urlsafe(32) for name in grants}
    git_root = folder / "git-models"
    routes = {f"{tenant}/{model}": "rdf4j"} if backend == "rdf4j" else {}
    config = folder / "server.json"
    config.write_text(json.dumps({
        "backend": "git", "gitRoot": str(git_root), "modelRoutes": routes,
        "port": 0, "laGramGitCli": str(args.la_gram_cli), "gitInbox": str(inbox),
        "gitModelFile": "shop.trig", **store,
        "principals": [{"id": name, "tenantId": tenant, "tokenSha256": sha256(tokens[name]),
                        "privileges": privileges, "read": read, "write": write}
                       for name, (privileges, read, write) in grants.items()],
    }), encoding="utf-8")
    log = folder / "server.log"
    with service(args.java, args.jar, config, log) as url:
        base = f"{url}/api/v1/tenants/{tenant}"
        bundle = http(base + "/editing/asset-bundle", token=tokens["fixture"])
        if bundle["status"] != 200:
            raise RuntimeError("The service did not expose its asset bundle pin.")
        pin = folder / "bundle.json"
        pin.write_text(json.dumps(bundle["body"]), encoding="utf-8")
        driver_config = folder / "driver.json"
        driver_config.write_text(json.dumps({
            "gitInbox": str(inbox), "tenant": tenant, "url": base, "tokens": tokens, "model": model,
        }), encoding="utf-8")
        env = {**os.environ, DRIVER_CONFIG: str(driver_config), "PYTHONDONTWRITEBYTECODE": "1"}
        print(f"Qualifying {backend} over HTTP", flush=True)
        result = subprocess.run([
            sys.executable, str(ROOT / "scripts/verify-branch-interop.py"),
            "--la-gram-cli", str(args.la_gram_cli), "--driver", str(Path(__file__).resolve()),
            "--asset-bundle", str(pin),
        ], cwd=ROOT, env=env, stdout=subprocess.PIPE, text=True, timeout=360)
        print(result.stdout, end="", flush=True)
        result.check_returncode()
        evidence = json.loads(next(
            line.removeprefix("PASS hosted candidate scenario ") for line in result.stdout.splitlines()
            if line.startswith("PASS hosted candidate scenario ")
        ))
        if backend == "rdf4j":
            if git_root.exists():
                raise RuntimeError("The RDF4J model was also written to Git.")
            trig = (ROOT / "contracts/qualification/branch-interop/shop.trig").read_text(encoding="utf-8")
            other = http(base + "/editing/models", "POST", tokens["fixture"], {
                "modelId": "git-default", "modelIri": "https://example.org/acme/shop/model",
                "trig": trig, "sha256": sha256(trig), "assetBundle": bundle["body"],
            })
            if other["status"] != 201 or not git_root.is_dir():
                raise RuntimeError("The default Git model could not coexist with the routed RDF4J model.")

    with service(args.java, args.jar, config, folder / "restart.log") as url:
        model_url = f"{url}/api/v1/tenants/{tenant}/models/{evidence['modelId']}"
        branches = http(model_url + "/branches", token=tokens["reader"])
        expected = {"main": evidence["mainHead"], "target-state": evidence["sourceHead"]}
        if branches["status"] != 200 or {b["name"]: b["headVersion"] for b in branches["body"]["branches"]} != expected:
            raise RuntimeError("The published branch heads did not survive service restart.")
        version_url = model_url + f"/versions/{evidence['mainHead']}"
        version = http(version_url, token=tokens["reader"])
        artifact = http(version_url + "/rdf", token=tokens["reader"])
        if version["status"] != 200 or artifact["status"] != 200 or sha256(artifact["body"]) != version["body"]["sha256"]:
            raise RuntimeError("The published RDF and digest did not survive service restart.")
        if http(model_url + "/branches")["status"] != 401:
            raise RuntimeError("A model was readable without authentication.")
    print(f"PASS {backend} HTTP qualification and restart", flush=True)


def main():
    if DRIVER_CONFIG in os.environ:
        config = json.loads(Path(os.environ[DRIVER_CONFIG]).read_text(encoding="utf-8"))
        print(json.dumps(driver(config, json.load(sys.stdin))))
        return
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--la-gram-cli", type=Path, required=True)
    parser.add_argument("--jar", type=Path, default=ROOT / "app/build/libs/linked-archi-app.jar")
    parser.add_argument("--java", default=str(Path(os.environ["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in os.environ else "java")
    parser.add_argument("--backend", choices=("both", "git", "rdf4j"), default="both")
    args = parser.parse_args()
    args.jar = args.jar.resolve(strict=True)
    args.la_gram_cli = args.la_gram_cli.resolve(strict=True)
    with TemporaryDirectory(prefix="la-editing-backends-") as directory, ExitStack() as stack:
        folder = Path(directory).resolve()
        if args.backend in ("both", "git"):
            qualify("git", args, folder / "git", {})
        if args.backend in ("both", "rdf4j"):
            server = stack.enter_context(rdf4j())
            qualify("rdf4j", args, folder / "rdf4j", {"rdf4jServer": server, "rdf4jRepository": "linked-archi"})


if __name__ == "__main__":
    main()
