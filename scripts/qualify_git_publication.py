"""Verify the outbound Git artifacts using only disposable qualification repositories."""

import json
import os
import re
import subprocess


MODEL_FILE = "shop.trig"
MANIFEST_FILE = "linked-archi-version.json"
OID = re.compile(r"(?:[a-f0-9]{40}|[a-f0-9]{64})")
BRANCH_REF = "refs/heads/"


def git(directory, *args, check=True, data=None):
    env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
    env.update(GIT_CONFIG_GLOBAL=os.devnull, GIT_CONFIG_NOSYSTEM="1", GIT_OPTIONAL_LOCKS="0",
               GIT_TERMINAL_PROMPT="0", LC_ALL="C")
    result = subprocess.run(
        ["git", "-c", "user.name=Linked.Archi F04 fixture", "-c", "user.email=f04-fixture@example.org", *args],
        cwd=directory, env=env, input=data, capture_output=True, timeout=40,
    )
    if check and result.returncode:
        raise RuntimeError(f"Git {args[0]} failed: {result.stderr.decode('utf-8', 'replace').strip()}")
    return result


def git_text(directory, *args):
    return git(directory, *args).stdout.decode("utf-8").strip()


def inbox_refs(inbox):
    return dict(line.split(" ", 1) for line in git_text(
        inbox, "for-each-ref", "--format=%(refname) %(objectname)", "refs",
    ).splitlines())


def inbox_checkout(inbox):
    return (
        git(inbox, "symbolic-ref", "HEAD").stdout,
        git(inbox, "status", "--porcelain", "--untracked-files=all").stdout,
        (inbox / MODEL_FILE).read_bytes(),
    )


class GitPublication:
    def __init__(self, outbox, receipt):
        repository_name = receipt["gitRepository"]
        if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", repository_name):
            raise RuntimeError("The export receipt did not name a single repository in the outbox.")
        self.repo = outbox / repository_name
        if not self.repo.is_dir() or self.repo.is_symlink() or self.repo.resolve().parent != outbox.resolve():
            raise RuntimeError("The advertised Git repository is outside the disposable outbox.")
        self.ref = receipt["gitRef"]
        self.commit = receipt["gitCommit"]
        if not self.ref.startswith(BRANCH_REF) or not OID.fullmatch(self.commit):
            raise RuntimeError("The export receipt did not identify a Git branch and exact commit.")
        git(self.repo, "check-ref-format", self.ref)
        if git_text(self.repo, "rev-parse", "--is-bare-repository") != "true":
            raise RuntimeError("The outbox must expose a bare Git repository.")
        self.assert_head(self.commit)

    def assert_head(self, expected):
        if git_text(self.repo, "rev-parse", "--verify", self.ref) != expected:
            raise RuntimeError("The protected Git branch did not retain the expected commit.")

    def manifest(self, commit):
        return json.loads(git(self.repo, "cat-file", "blob", f"{commit}:{MANIFEST_FILE}").stdout)

    def history(self, expected_merges):
        commits = [line.split() for line in git_text(self.repo, "rev-list", "--parents", self.commit).splitlines()]
        manifests = {commit: self.manifest(commit) for commit, *_ in commits}
        seen_versions = set()
        merge_versions = set()
        for commit, *parents in commits:
            manifest = manifests[commit]
            if manifest["id"] in seen_versions:
                raise RuntimeError("The Git export history contains duplicate model versions.")
            seen_versions.add(manifest["id"])
            if manifest["parents"] != [manifests[parent]["id"] for parent in parents]:
                raise RuntimeError("An exported commit's ordered Git parents differ from the model version's parents.")
            if len(parents) == 2:
                merge_versions.add(manifest["id"])
        if not set(expected_merges).issubset(merge_versions):
            raise RuntimeError("An integrated merge was missing from the Git export ancestry.")
        return manifests

    def assert_artifact(self, commit, version, trig):
        if self.manifest(commit) != version:
            raise RuntimeError("Git version sidecar differs from the published API manifest.")
        if git(self.repo, "cat-file", "blob", f"{commit}:{MODEL_FILE}").stdout != trig.encode("utf-8"):
            raise RuntimeError("The Git model blob differs from the exact published API bytes.")

    def clone(self, directory):
        git(directory.parent, "clone", "--no-local", "--single-branch", "--no-tags",
            "--branch", self.ref.removeprefix(BRANCH_REF), str(self.repo), str(directory))
        if git_text(directory, "rev-parse", "--verify", "HEAD") != self.commit:
            raise RuntimeError("A fresh clone did not resolve the reviewed Git publication.")

    def refuse_client_push(self, clone):
        if git_text(clone, "rev-list", "--parents", "--max-count=1", "HEAD").split()[1:] != [self.commit]:
            raise RuntimeError("The push protection check requires a direct fast-forward child.")
        result = git(clone, "push", "origin", f"HEAD:{self.ref}", check=False)
        if result.returncode == 0 or b"pre-receive hook declined" not in result.stderr:
            raise RuntimeError("The outbox did not refuse an ordinary push through its receive hook.")
        self.assert_head(self.commit)

    def diverge_from_publication(self):
        self.assert_head(self.commit)
        empty_tree = git(self.repo, "mktree", data=b"").stdout.decode("ascii").strip()
        other = git_text(self.repo, "commit-tree", empty_tree, "-p", self.commit, "-m", "Untracked fixture commit")
        git(self.repo, "update-ref", self.ref, other, self.commit)
        return other


def prepare_follow_up(clone, expected_rdf):
    from branch_interop_fixture import LABEL, SHOP, parse_trig, trig_of
    from pyoxigraph import Literal, Quad

    file = clone / MODEL_FILE
    if file.read_bytes() != expected_rdf.encode("utf-8"):
        raise RuntimeError("Git checkout did not preserve the reviewed TriG bytes.")
    quads = parse_trig(expected_rdf)
    labels = [quad for quad in quads if quad.subject.value == SHOP + "hosting"
              and quad.predicate.value == LABEL and quad.object.language == "en"]
    if len(labels) != 1:
        raise RuntimeError("The returned Git model did not contain the expected Hosting label.")
    old = labels[0]
    new = Quad(old.subject, old.predicate, Literal("Hosting after Git reload", language="en"), old.graph_name)
    trig = trig_of(quads - {old} | {new})
    file.write_text(trig, encoding="utf-8")
    git(clone, "add", "--", MODEL_FILE)
    git(clone, "commit", "-m", "Edit the reviewed model after Git reload")
    return git_text(clone, "rev-parse", "HEAD"), trig


def catalog_conflict_deltas(trig):
    from branch_interop_fixture import LABEL, SHOP, parse_trig, trig_of
    from pyoxigraph import Literal, NamedNode, Quad

    catalog = NamedNode(SHOP + "view-who-is-who")
    quads = parse_trig(trig)
    rename = next(quad for quad in quads if quad.subject == catalog and quad.predicate.value == LABEL)
    renamed = Quad(catalog, rename.predicate, Literal("Shop participants", language="en"), rename.graph_name)
    removed = {quad for quad in quads if quad.subject == catalog or quad.object == catalog}
    return catalog.value, rename.graph_name.value, (
        ("f04-view-delete", trig_of(removed), ""),
        ("f04-view-rename", trig_of({rename}), trig_of({renamed})),
    )
