#!/usr/bin/env python3
"""Verify the Phase B branch scenario locally, then optionally against a real backend."""

import argparse
from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import re
import subprocess
from pathlib import Path
from tempfile import TemporaryDirectory

from branch_interop_fixture import create_git_source, load_fixture, parse_trig, trig_of, verify_git


MODEL_IRI = "https://example.org/acme/shop/model"
GRAPH_BASE = "https://example.org/acme/shop/graph/"
ROLES = ("model", "semantic", "views", "provenance")


def digest(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def require(condition, message):
    if not condition:
        raise ValueError(message)


def delta(before, after):
    previous, current = parse_trig(before), parse_trig(after)
    parts = {"removed": trig_of(previous - current), "added": trig_of(current - previous)}
    return {key: {"trig": text, "sha256": digest(text)} for key, text in parts.items()}


class Candidate:
    """The driver translates operations and returns observations from the candidate."""

    def __init__(self, executable, asset_bundle, snapshots, repository, commits):
        self.executable = executable
        self.asset_bundle = asset_bundle
        self.snapshots = snapshots
        self.commits = commits
        initial = self.call("provision", "fixture", 201, body={
            "modelIri": MODEL_IRI, "trig": snapshots["seed"], "sha256": digest(snapshots["seed"]),
            "assetBundle": asset_bundle, "gitRepository": str(repository), "gitSeedCommit": commits["seed"],
        })
        self.model = model_id = initial["modelId"]
        main = initial["main"]
        require(main["modelId"] == model_id and main["name"] == "main", "Wrong initial branch")
        self.main, self.seed = main["id"], main["headVersion"]
        branch = self.call("createBranch", "workspace-editor", 201, body={
            "name": "target-state", "fromVersion": self.seed,
        })
        require(branch["modelId"] == model_id and branch["name"] == "target-state"
                and branch["headVersion"] == self.seed and branch["id"] != self.main,
                "The new branch must start at the same immutable revision")
        self.source = branch["id"]

    def call(self, operation, principal, status, *, body=None, error=None, **path):
        response = self.request(operation, principal, body=body, **path)
        require(response["status"] == status,
                f"{operation} as {principal}: expected HTTP {status}, received {response['status']}")
        payload = response["body"]
        if error is not None:
            require(payload.get("code") == error, f"{operation}: expected error {error}")
        return payload

    def request(self, operation, principal, *, body=None, **path):
        if operation != "provision":
            path = {"modelId": self.model, **path}
        request = {"operationId": operation, "principal": principal, "pathParameters": path}
        if body is not None:
            request["body"] = body
        run = subprocess.run(
            [str(self.executable)], input=json.dumps(request), encoding="utf-8",
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, timeout=120,
        )
        require(run.returncode == 0, f"{operation}: driver exited {run.returncode}")
        return json.loads(run.stdout)

    def heads(self, main, source):
        for branch, version in ((self.main, main), (self.source, source)):
            result = self.call("getBranch", "reader", 200, branchId=branch)
            require(result["id"] == branch and result["modelId"] == self.model
                    and result["headVersion"] == version, f"Unexpected head of branch {branch}")

    def snapshot(self, version_id, expected, *, principal="reader", parents=None, git_commit=None,
                 reviewed_digest=None):
        version = self.call("getVersion", principal, 200, versionId=version_id)
        rdf = self.call("getVersionRdf", principal, 200, versionId=version_id)
        require(version["id"] == version_id and version["modelId"] == self.model
                and version["modelIri"] == MODEL_IRI, "Wrong model or version identity")
        require(version["assetBundle"] == self.asset_bundle, "Asset bundle pin changed")
        require(isinstance(rdf, str) and version["sha256"] == digest(rdf), "RDF response digest mismatch")
        if reviewed_digest is not None:
            require(version["sha256"] == reviewed_digest, "Published RDF bytes differ from the reviewed candidate")
        scoped = principal == "scoped-reader"
        roles = ROLES[:-1] if scoped else ROLES
        bindings = version["graphs"]
        require(version["complete"] is (not scoped) and len(bindings) == len(roles)
                and {item["role"]: item["iri"] for item in bindings} == {role: GRAPH_BASE + role for role in roles},
                "Graph roles or read scope changed")
        reference = parse_trig(self.snapshots[expected])
        selected = {quad for quad in reference if quad.graph_name.value in {GRAPH_BASE + role for role in roles}}
        require(parse_trig(rdf) == selected, f"Exact RDF dataset differs for {expected} as {principal}")
        if parents is not None:
            require(version["parents"] == parents, f"Wrong revision ancestry for {expected}")
        if git_commit is not None:
            require(version["gitCommit"] == git_commit, f"Missing or incorrect Git origin for {expected}")

    def review(self, operation, principal, branch, body, *, base, head, origin, source=None, state="ready"):
        proposal = self.call(operation, principal, 201, branchId=branch, body=body)
        result = self.call("getReview", principal, 200, reviewId=proposal["id"])
        require(proposal == result, "The created review and its saved record differ")
        require(result["modelId"] == self.model and result["branchId"] == branch
                and result["baseVersion"] == base and result["targetVersion"] == head
                and result.get("sourceVersion") == source and result["state"] == state
                and result["origin"] == origin and isinstance(result["authorId"], str) and result["authorId"],
                f"{operation}: wrong review scope, ancestry, origin or state")
        head_after_review = self.call("getBranch", "reader", 200, branchId=branch)
        require(head_after_review["headVersion"] == head, f"{operation}: creating a review advanced the branch")
        return result

    def workspace_edit(self, base, before, after):
        return self.review("submitChangeSet", "workspace-editor", self.main, {
            "baseVersion": base, "origin": "workspace", **delta(self.snapshots[before], self.snapshots[after]),
        }, base=base, head=base, origin="workspace")

    def git_edit(self, base, commit):
        return self.review("ingestGit", "git-ingress", self.source, {
            "gitRef": "refs/heads/target-state", "gitCommit": self.commits[commit], "expectedHeadVersion": base,
        }, base=base, head=base, origin="la-gram")

    def merge(self, base, target, source, state="ready"):
        return self.review("previewMerge", "workspace-editor", self.main, {
            "sourceBranchId": self.source, "sourceVersion": source, "expectedHeadVersion": target,
        }, base=base, head=target, source=source, origin="merge", state=state)

    def publish(self, review, expected, *, git_commit=None):
        target, candidate_sha = review["targetVersion"], review["candidateSha256"]
        rdf = self.call("getReviewRdf", "reviewer", 200, reviewId=review["id"])
        require(digest(rdf) == candidate_sha and parse_trig(rdf) == parse_trig(self.snapshots[expected]),
                "The reviewer did not receive the exact candidate RDF")
        result = self.call("publishReview", "reviewer", 201, reviewId=review["id"], body={
            "expectedHeadVersion": target, "candidateSha256": candidate_sha,
        })
        version = result["id"]
        parents = [target]
        if "sourceVersion" in review:
            parents.append(review["sourceVersion"])
        require(version not in parents and result["sha256"] == candidate_sha,
                "Publication did not create an immutable version of the reviewed candidate")
        self.snapshot(version, expected, parents=parents, git_commit=git_commit, reviewed_digest=candidate_sha)
        return version

    def verify(self):
        self.heads(self.seed, self.seed)
        branches = self.call("listBranches", "reader", 200)["branches"]
        require(len(branches) == 2 and {branch["id"]: branch["name"] for branch in branches}
                == {self.main: "main", self.source: "target-state"}
                and all(branch["modelId"] == self.model and branch["headVersion"] == self.seed for branch in branches),
                "The branch list does not show both independent branches at the seed")
        self.snapshot(self.seed, "seed", parents=[])
        workspace_review = self.workspace_edit(self.seed, "seed", "workspace")
        left = self.publish(workspace_review, "workspace")
        self.heads(left, self.seed)
        git_review = self.git_edit(self.seed, "diagram1")
        require(workspace_review["authorId"] != git_review["authorId"], "Workspace and Git proposers were conflated")
        right = self.publish(git_review, "diagram1", git_commit=self.commits["diagram1"])
        self.heads(left, right)
        self.snapshot(self.seed, "seed", parents=[])

        first = self.publish(self.merge(self.seed, left, right), "merge1")
        self.heads(first, right)
        self.call("previewMerge", "workspace-editor", 409, branchId=self.main, error="already_integrated", body={
            "sourceBranchId": self.source, "sourceVersion": right, "expectedHeadVersion": first,
        })
        self.heads(first, right)
        follow_up = self.publish(self.git_edit(right, "diagram2"), "diagram2",
                                 git_commit=self.commits["diagram2"])
        stale = self.merge(right, first, follow_up)
        advanced = self.publish(self.workspace_edit(first, "merge1", "advanced"), "advanced")
        for expected_head in (first, advanced):
            self.call("publishReview", "reviewer", 409, reviewId=stale["id"], error="head_changed", body={
                "expectedHeadVersion": expected_head, "candidateSha256": stale["candidateSha256"],
            })
            self.heads(advanced, follow_up)
        second = self.publish(self.merge(right, advanced, follow_up), "merge2")
        self.heads(second, follow_up)
        self.snapshot(first, "merge1", parents=[left, right])

        divergent = self.publish(self.git_edit(follow_up, "conflict"), "conflict",
                                 git_commit=self.commits["conflict"])
        conflict = self.merge(follow_up, second, divergent, state="conflicted")
        require(any(item["graph"] == GRAPH_BASE + "semantic"
                    and item["subject"] == "https://example.org/acme/shop/payments"
                    for item in conflict["conflicts"]), "Missing graph-aware Payments conflict")
        self.call("publishReview", "reviewer", 409, reviewId=conflict["id"], error="merge_conflict", body={
            "expectedHeadVersion": second, "candidateSha256": self.call(
                "getVersion", "reader", 200, versionId=second
            )["sha256"],
        })
        self.call("submitChangeSet", "scoped-editor", 403, branchId=self.main, error="forbidden_graph",
                  body={"baseVersion": second, **delta(self.snapshots["merge2"], self.snapshots["forbidden"])})
        self.heads(second, divergent)
        self.snapshot(second, "merge2")
        self.snapshot(second, "merge2", principal="scoped-reader")
        model = parse_trig(self.snapshots["merge2"])
        target = next(q for q in model if q.subject.value == "https://example.org/acme/shop/card-payment-serves-web-shop"
                      and q.predicate.value == "https://meta.linked.archi/core#target")
        broken = self.review("submitChangeSet", "workspace-editor", self.main, {
            "baseVersion": second, "origin": "workspace", **delta(self.snapshots["merge2"], trig_of(model - {target})),
        }, base=second, head=second, origin="workspace", state="blocked")
        require(any(finding["severity"] == "Violation" for finding in broken["findings"]),
                "The blocked review must contain a validation violation")
        self.call("publishReview", "reviewer", 422, reviewId=broken["id"], error="validation_failed", body={
            "expectedHeadVersion": second, "candidateSha256": "0" * 64,
        })
        self.heads(second, divergent)
        final_head = self.verify_concurrent_publication(second, divergent)
        return {"modelId": self.model, "seed": self.seed, "firstMerge": first, "secondMerge": second,
                "mainHead": final_head, "sourceHead": divergent, "assetBundle": self.asset_bundle}

    def verify_concurrent_publication(self, base, source_head):
        original = parse_trig(self.snapshots["merge2"])
        changed = parse_trig(self.snapshots["forbidden"])
        provenance = GRAPH_BASE + "provenance"
        self.snapshots["scoped"] = trig_of(
            {q for q in original if q.graph_name.value == provenance}
            | {q for q in changed if q.graph_name.value != provenance}
        )
        scoped = self.review("submitChangeSet", "scoped-editor", self.main, {
            "baseVersion": base, "origin": "workspace", **delta(self.snapshots["merge2"], self.snapshots["scoped"]),
        }, base=base, head=base, origin="workspace")
        scoped_full = self.call("getReview", "reviewer", 200, reviewId=scoped["id"])
        require(scoped["candidateSha256"] != scoped_full["candidateSha256"], "Scoped review disclosed the full digest")
        self.call("publishReview", "reviewer", 409, reviewId=scoped["id"], error="candidate_mismatch", body={
            "expectedHeadVersion": base, "candidateSha256": scoped["candidateSha256"],
        })
        approved = self.publish(scoped_full, "scoped")
        self.heads(approved, source_head)
        self.snapshot(base, "merge2")

        candidates = [
            (self.workspace_edit(approved, "scoped", expected), expected)
            for expected in ("merge2", "advanced")
        ]

        def publish(candidate):
            review, expected = candidate
            body = {"expectedHeadVersion": approved, "candidateSha256": review["candidateSha256"]}
            return self.request("publishReview", "reviewer", reviewId=review["id"], body=body), review, expected

        with ThreadPoolExecutor(max_workers=2) as pool:
            results = sorted(pool.map(publish, candidates), key=lambda item: item[0]["status"])
        (winner, review, expected), (loser, _, _) = results
        require([winner["status"], loser["status"]] == [201, 409] and loser["body"]["code"] == "head_changed",
                f"Concurrent publications should produce one winner and one stale request. Got {[r[0]['status'] for r in results]}")
        head = winner["body"]["id"]
        self.snapshot(head, expected, parents=[approved], reviewed_digest=review["candidateSha256"])
        self.heads(head, source_head)
        self.call("publishReview", "reviewer", 201, reviewId=review["id"], body={
            "expectedHeadVersion": approved, "candidateSha256": review["candidateSha256"],
        })
        self.heads(head, source_head)
        return head


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--la-gram-cli", type=Path, required=True, help="Built la-gram-git CLI with its bundled assets")
    parser.add_argument("--driver", type=Path, help="Executable candidate adapter for a disposable test deployment")
    parser.add_argument("--asset-bundle", type=Path, help="JSON with the expected asset bundle id and SHA-256 for the live run")
    args = parser.parse_args()
    if bool(args.driver) != bool(args.asset_bundle):
        parser.error("--driver and --asset-bundle are required together")
    try:
        snapshots = load_fixture()
        with TemporaryDirectory(prefix="la-branch-interop-") as directory:
            root = Path(directory)
            repo = root / "git"
            commits = create_git_source(repo, snapshots)
            offline = verify_git(repo, snapshots, commits, args.la_gram_cli.resolve(strict=True))
            print("PASS local Git and RDF scenario", json.dumps({
                "fixtureSha256": digest(snapshots["seed"]), **offline,
            }), flush=True)
            if args.driver:
                bundle = json.loads(args.asset_bundle.read_text(encoding="utf-8"))
                require(set(bundle) == {"id", "sha256"} and isinstance(bundle["id"], str) and bundle["id"]
                        and re.fullmatch(r"[a-f0-9]{64}", bundle["sha256"]), "Invalid asset bundle pin")
                # The driver receives the original source refs before any local test merges.
                source = root / "candidate-git"
                candidate_commits = create_git_source(source, snapshots)
                candidate = Candidate(args.driver.resolve(strict=True), bundle, snapshots, source, candidate_commits)
                print("PASS hosted candidate scenario", json.dumps(candidate.verify()))
            else:
                print("Hosted qualification was not run. Supply a real candidate driver and asset bundle pin.")
    except (OSError, ValueError, KeyError, TypeError, AssertionError, RuntimeError, subprocess.SubprocessError) as error:
        parser.exit(1, f"Branch interoperability failed: {error}\n")


if __name__ == "__main__":
    main()
