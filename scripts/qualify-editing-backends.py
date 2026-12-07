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

from qualify_git_publication import (
    BRANCH_REF, GitPublication, catalog_conflict_deltas, git, inbox_checkout, inbox_refs, prepare_follow_up,
)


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


def expect(response, status, operation, code=None):
    body = response["body"]
    if response["status"] != status or (
        code is not None and (not isinstance(body, dict) or body.get("code") != code)
    ):
        received_code = body.get("code") if isinstance(body, dict) else None
        raise RuntimeError(f"{operation}: expected {status} {code or ''}, got {response['status']} {received_code or ''}")
    return body


def publish_git(base, tokens, model, branch, version, *, actor="git-publisher", status=200, code=None):
    return expect(http(
        f"{base}/editing/models/{model}/branches/{branch}/git-publication", "POST", tokens[actor],
        {"expectedHeadVersion": version},
    ), status, f"Git publication as {actor}", code)


def verify_git_output(base, tokens, evidence, outbox, inbox, clone):
    model = evidence["modelId"]
    model_url = f"{base}/models/{model}"
    published = evidence["mainHead"]
    branches = expect(http(model_url + "/branches", token=tokens["reader"]), 200, "Read branch list")
    branch = next(item["id"] for item in branches["branches"] if item["name"] == "main")
    previous_refs = inbox_refs(inbox)
    previous_checkout = inbox_checkout(inbox)
    outbox_contents = set(outbox.iterdir())
    publish_git(base, tokens, model, branch, published, actor="reader", status=403, code="forbidden")
    publish_git(base, tokens, model, branch, published, actor="scoped-git-publisher", status=403, code="forbidden_graph")
    publish_git(base, tokens, model, branch, evidence["secondMerge"], status=409, code="head_changed")
    if set(outbox.iterdir()) != outbox_contents:
        raise RuntimeError("Denied or stale requests created a Git publication.")

    receipt = publish_git(base, tokens, model, branch, published)
    if set(receipt) != {"versionId", "gitRef", "gitCommit", "gitRepository"} or receipt["versionId"] != published:
        raise RuntimeError("The Git publication receipt did not identify the requested version.")
    publication = GitPublication(outbox, receipt)
    history = publication.history((evidence["firstMerge"], evidence["secondMerge"]))
    published_rdf = None
    for commit, manifest in history.items():
        version_url = model_url + f"/versions/{manifest['id']}"
        version = expect(http(version_url, token=tokens["reader"]), 200, "Read exported version manifest")
        artifact = expect(http(version_url + "/rdf", token=tokens["reader"]), 200, "Read exported version RDF")
        if version["assetBundle"] != evidence["assetBundle"] or sha256(artifact) != version["sha256"]:
            raise RuntimeError("An exported version did not retain the reviewed RDF digest and asset pin.")
        publication.assert_artifact(commit, version, artifact)
        if commit == publication.commit:
            if version["id"] != published or "gitCommit" in version:
                raise RuntimeError("The return journey requires an exported version without an original Git commit.")
            published_rdf = artifact
    if published_rdf is None:
        raise RuntimeError("The Git publication history does not contain its advertised head.")
    if publish_git(base, tokens, model, branch, published) != receipt:
        raise RuntimeError("Retrying the same Git publication produced a different commit.")
    publication.clone(clone)
    git_commit, trig = prepare_follow_up(clone, published_rdf)
    publication.refuse_client_push(clone)
    if inbox_refs(inbox) != previous_refs or inbox_checkout(inbox) != previous_checkout:
        raise RuntimeError("Export or clone changed the existing Git ingress repository.")
    print(f"Verified {len(history)} published Git commits against their version manifests and RDF bytes.", flush=True)
    return receipt, branch, publication, git_commit, trig


def verify_git_return(base, tokens, evidence, inbox, clone, git_commit, trig):
    model = evidence["modelId"]
    model_url = f"{base}/models/{model}"
    version_id = evidence["mainHead"]
    original_refs = inbox_refs(inbox)
    original_checkout = inbox_checkout(inbox)
    branch_name = "f04-return"
    branch_ref = BRANCH_REF + branch_name
    branch = expect(http(model_url + "/branches", "POST", tokens["workspace-editor"], {
        "name": branch_name, "fromVersion": version_id,
    }), 201, "Fork the published version")
    git(clone, "push", str(inbox), f"HEAD:{branch_ref}")
    if inbox_refs(inbox) != {**original_refs, branch_ref: git_commit} or inbox_checkout(inbox) != original_checkout:
        raise RuntimeError("Returning the Git edit should add only its working ref to the inbox.")
    review = expect(http(
        f"{base}/editing/models/{model}/branches/{branch['id']}/git", "POST", tokens["git-ingress"],
        {"gitRef": branch_ref, "gitCommit": git_commit, "expectedHeadVersion": version_id},
    ), 201, "Review the Git edit based on the outbound publication")
    if (review["baseVersion"], review["targetVersion"], review["state"], review["origin"], review["candidateSha256"]) != (
        version_id, version_id, "ready", "la-gram", sha256(trig),
    ):
        raise RuntimeError("The returned Git edit was not reviewed against the exported version.")
    review_url = f"{model_url}/reviews/{review['id']}"
    candidate = expect(http(review_url + "/rdf", token=tokens["reviewer"]), 200, "Read the returned Git candidate")
    if candidate != trig:
        raise RuntimeError("The review changed the exact bytes of the returned Git edit.")
    returned = expect(http(review_url + "/publish", "POST", tokens["reviewer"], {
        "expectedHeadVersion": version_id, "candidateSha256": sha256(trig),
    }), 201, "Publish the returned Git edit")
    if returned["parents"] != [version_id] or returned.get("gitCommit") != git_commit:
        raise RuntimeError("The returned version did not record its parent version and incoming Git commit.")
    artifact = expect(http(f"{model_url}/versions/{returned['id']}/rdf", token=tokens["reader"]),
                      200, "Read the returned Git version")
    if artifact != trig:
        raise RuntimeError("Publication changed the returned Git model.")
    branches = expect(http(model_url + "/branches", token=tokens["reader"]), 200, "Read returned branch heads")
    heads = {item["name"]: item["headVersion"] for item in branches["branches"]}
    if heads != {"main": version_id, "target-state": evidence["sourceHead"], branch_name: returned["id"]}:
        raise RuntimeError("Publishing the returned Git edit moved another branch.")


def verify_delete_conflict(model_url, tokens, base_version, trig):
    catalog, graph, deltas = catalog_conflict_deltas(trig)
    published = []
    for name, removed, added in deltas:
        branch = expect(http(model_url + "/branches", "POST", tokens["workspace-editor"], {
            "name": name, "fromVersion": base_version,
        }), 201, "Fork the delete-versus-edit branches")
        branch_id = branch["id"]
        review = expect(http(f"{model_url}/branches/{branch_id}/change-sets", "POST", tokens["workspace-editor"], {
            "baseVersion": base_version,
            "removed": {"trig": removed, "sha256": sha256(removed)},
            "added": {"trig": added, "sha256": sha256(added)},
        }), 201, f"Review {name}")
        if review["state"] != "ready":
            raise RuntimeError("Each side of the delete-versus-edit fixture must pass validation independently.")
        version = expect(http(f"{model_url}/reviews/{review['id']}/publish", "POST", tokens["reviewer"], {
            "expectedHeadVersion": base_version, "candidateSha256": review["candidateSha256"],
        }), 201, f"Publish {name}")
        published.append((branch_id, version))
    (target, deleted), (source, renamed) = published
    review = expect(http(f"{model_url}/branches/{target}/merges", "POST", tokens["workspace-editor"], {
        "expectedHeadVersion": deleted["id"], "sourceBranchId": source, "sourceVersion": renamed["id"],
    }), 201, "Review the delete-versus-edit conflict")
    if review["state"] != "conflicted" or review["baseVersion"] != base_version or not any(
        entry["subject"] == catalog and entry["graph"] == graph for entry in review["conflicts"]
    ):
        raise RuntimeError("Renaming the deleted catalog must produce a graph-aware merge conflict.")
    expect(http(f"{model_url}/reviews/{review['id']}/publish", "POST", tokens["reviewer"], {
        "expectedHeadVersion": deleted["id"], "candidateSha256": deleted["sha256"],
    }), 409, "Refuse to publish an unresolved delete-versus-edit conflict", "merge_conflict")
    for branch, version in published:
        actual = expect(http(f"{model_url}/branches/{branch}", token=tokens["reader"]), 200, "Read head after conflict")
        if actual["headVersion"] != version["id"]:
            raise RuntimeError("Delete-versus-edit conflict moved a branch head.")


def qualify(backend, args, folder, store):
    folder.mkdir()
    inbox = folder / "inbox"
    inbox.mkdir()
    outbox = folder / "outbox"
    outbox.mkdir()
    tenant = "qualification"
    model = f"shop-{uuid4().hex}"
    grants = {
        "fixture": (["provision"], ROLES, []),
        "workspace-editor": (["edit"], ROLES, ROLES),
        "git-ingress": (["ingest"], ROLES, ROLES),
        "git-publisher": (["export"], ROLES, []),
        "scoped-git-publisher": (["export"], ROLES[:-1], []),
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
        "gitModelFile": "shop.trig", "gitOutbox": str(outbox), **store,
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
        registered = inbox / tenant / model
        clone = folder / "git-client"
        receipt, branch, publication, git_commit, returned_trig = verify_git_output(
            base, tokens, evidence, outbox, registered, clone,
        )
        if backend == "rdf4j":
            if git_root.exists():
                raise RuntimeError("The RDF4J model was also written to Git.")
            seed_trig = (ROOT / "contracts/qualification/branch-interop/shop.trig").read_text(encoding="utf-8")
            other = http(base + "/editing/models", "POST", tokens["fixture"], {
                "modelId": "git-default", "modelIri": "https://example.org/acme/shop/model",
                "trig": seed_trig, "sha256": sha256(seed_trig), "assetBundle": bundle["body"],
            })
            if other["status"] != 201 or not git_root.is_dir():
                raise RuntimeError("The default Git model could not coexist with the routed RDF4J model.")

    with service(args.java, args.jar, config, folder / "restart.log") as url:
        base = f"{url}/api/v1/tenants/{tenant}"
        model_url = f"{base}/models/{evidence['modelId']}"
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
        if publish_git(base, tokens, model, branch, evidence["mainHead"]) != receipt:
            raise RuntimeError("Git publication identity changed after service restart.")
        publication.assert_head(receipt["gitCommit"])
        verify_git_return(base, tokens, evidence, registered, clone, git_commit, returned_trig)
        verify_delete_conflict(model_url, tokens, evidence["mainHead"], artifact["body"])
        divergent_ref = publication.diverge_from_publication()
        publish_git(base, tokens, model, branch, evidence["mainHead"], status=409, code="git_reference_changed")
        publication.assert_head(divergent_ref)
        current_main = expect(http(f"{model_url}/branches/{branch}", token=tokens["reader"]), 200, "Read main after divergence")
        if current_main["headVersion"] != evidence["mainHead"]:
            raise RuntimeError("A divergent Git ref changed the authoritative branch head.")
    print(f"PASS {backend} HTTP qualification, Git export, protected ref, return edit, delete-versus-edit and restart", flush=True)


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
