"""Shop datasets and the offline Git scenarios for Phase B qualification."""

import os
from pathlib import Path
import shutil
import subprocess
from collections.abc import Iterable

from pyoxigraph import Literal, NamedNode, Quad, RdfFormat, parse, serialize


FIXTURE = Path(__file__).resolve().parents[1] / "contracts/qualification/branch-interop/shop.trig"
SHOP = "https://example.org/acme/shop/"
XSD = "http://www.w3.org/2001/XMLSchema#"
LABEL = "http://www.w3.org/2004/02/skos/core#prefLabel"
BOUNDS_X = "https://meta.linked.archi/core-vis#bounds-x"
ACTIVITY_END = "http://www.w3.org/ns/prov#endedAtTime"
MODEL_FILE = "shop.trig"


def parse_trig(text: str) -> frozenset[Quad]:
    return frozenset(parse(text, format=RdfFormat.TRIG))


def trig_of(quads: Iterable[Quad]) -> str:
    ordered = sorted(quads, key=lambda quad: (str(quad.graph_name), str(quad)))
    return serialize(ordered, format=RdfFormat.TRIG).decode("utf-8")


def _quad(subject: str, predicate: str, value: Literal, graph: str) -> Quad:
    return Quad(NamedNode(SHOP + subject), NamedNode(predicate), value, NamedNode(SHOP + "graph/" + graph))


def _with_value(quads: frozenset[Quad], old: Quad, new: Literal) -> frozenset[Quad]:
    if old not in quads:
        raise AssertionError(f"Expected fixture quad is missing: {old}")
    return quads - {old} | {Quad(old.subject, old.predicate, new, old.graph_name)}


def _label(text: str) -> Literal:
    return Literal(text, language="en")


def _double(value: str) -> Literal:
    return Literal(value, datatype=NamedNode(XSD + "double"))


def load_fixture() -> dict[str, str]:
    seed_text = FIXTURE.read_text(encoding="utf-8")
    seed = parse_trig(seed_text)
    payment_label = _quad("payments", LABEL, _label("Payments"), "semantic")
    web_shop_label = _quad("web-shop", LABEL, _label("Web shop"), "semantic")
    hosting_label = _quad("hosting", LABEL, _label("Hosting"), "semantic")
    original_x = _quad("node-payments", BOUNDS_X, _double("440"), "views")
    first_move_x = _quad("node-payments", BOUNDS_X, _double("450"), "views")
    date_time = NamedNode(XSD + "dateTime")
    original_end = _quad(
        "shop-fixture-import", ACTIVITY_END, Literal("2026-01-01T10:00:00Z", datatype=date_time), "provenance",
    )

    workspace = _with_value(seed, payment_label, _label("Payment services"))
    diagram1 = _with_value(seed, original_x, _double("450"))
    merge1 = _with_value(workspace, original_x, _double("450"))
    diagram2 = _with_value(diagram1, first_move_x, _double("470"))
    advanced = _with_value(merge1, web_shop_label, _label("Online storefront"))
    merge2 = _with_value(advanced, first_move_x, _double("470"))
    conflict = _with_value(diagram2, payment_label, _label("Payment operations"))
    forbidden = _with_value(merge2, hosting_label, _label("Shared hosting"))
    forbidden = _with_value(forbidden, original_end, Literal("2026-01-01T11:00:00Z", datatype=date_time))
    return {
        "seed": seed_text,
        "workspace": trig_of(workspace),
        "diagram1": trig_of(diagram1),
        "merge1": trig_of(merge1),
        "diagram2": trig_of(diagram2),
        "advanced": trig_of(advanced),
        "merge2": trig_of(merge2),
        "conflict": trig_of(conflict),
        "forbidden": trig_of(forbidden),
    }


def _run_git(
    directory: Path, *args: str, extra_env: dict[str, str] | None = None,
) -> subprocess.CompletedProcess[str]:
    env = {key: value for key, value in os.environ.items() if not key.startswith("GIT_")}
    env.update({
        "GIT_ATTR_NOSYSTEM": "1",
        "GIT_CONFIG_GLOBAL": os.devnull,
        "GIT_CONFIG_NOSYSTEM": "1",
        "GIT_TERMINAL_PROMPT": "0",
        "GIT_AUTHOR_DATE": "2026-01-01T12:00:00Z",
        "GIT_COMMITTER_DATE": "2026-01-01T12:00:00Z",
        "LC_ALL": "C",
    })
    if extra_env:
        env.update(extra_env)
    return subprocess.run(
        ["git", *args], cwd=directory, env=env, text=True, capture_output=True, timeout=60,
    )


def _git_output(result: subprocess.CompletedProcess[str]) -> str:
    if result.returncode:
        raise RuntimeError(f"{result.args!r} exited {result.returncode}\n{result.stdout}{result.stderr}")
    return result.stdout.strip()


def _git(directory: Path, *args: str) -> str:
    return _git_output(_run_git(directory, *args))


def _commit(directory: Path, model: str, message: str) -> str:
    (directory / MODEL_FILE).write_text(model, encoding="utf-8")
    _git(directory, "add", "--", MODEL_FILE)
    _git(directory, "commit", "-m", message)
    return _git(directory, "rev-parse", "HEAD")


def create_git_source(directory: Path, snapshots: dict[str, str]) -> dict[str, str]:
    """Create the independent Git source branch and leave main at the Shop seed."""
    directory.mkdir(parents=True, exist_ok=True)
    if any(directory.iterdir()):
        raise ValueError(f"Qualification Git directory must be empty: {directory}")
    _git(directory, "init", "--template=", "-b", "main")
    _git(directory, "config", "user.name", "Branch Interop Fixture")
    _git(directory, "config", "user.email", "branch-interop@example.org")
    (directory / ".gitattributes").write_text(f"{MODEL_FILE} merge=la-gram\n", encoding="utf-8")
    _git(directory, "add", "--", ".gitattributes")

    seed = _commit(directory, snapshots["seed"], "Seed canonical Shop model")
    _git(directory, "switch", "-c", "target-state")
    diagram1 = _commit(directory, snapshots["diagram1"], "Move Payments in the service realization diagram")
    diagram2 = _commit(directory, snapshots["diagram2"], "Move Payments further in the diagram")
    conflict = _commit(directory, snapshots["conflict"], "Rename Payments on the source branch")
    _git(directory, "switch", "main")
    return {"seed": seed, "diagram1": diagram1, "diagram2": diagram2, "conflict": conflict}


def _assert_quads(actual: str, expected: str) -> None:
    actual_quads = parse_trig(actual)
    expected_quads = parse_trig(expected)
    if actual_quads != expected_quads:
        missing = sorted(map(str, expected_quads - actual_quads))[:4]
        extra = sorted(map(str, actual_quads - expected_quads))[:4]
        raise AssertionError(f"Git merge changed the dataset. Missing quads: {missing}. Unexpected quads: {extra}.")


def _merge(
    directory: Path, target: str, source: str, base: str, expected: str, env: dict[str, str],
) -> dict[str, str]:
    if _git(directory, "merge-base", target, source) != base:
        raise AssertionError("Git merge base does not match the recorded source history.")
    _git_output(_run_git(directory, "merge", "--no-ff", "--no-edit", source, extra_env=env))
    commit, *parents = _git(directory, "rev-list", "--parents", "-n", "1", "HEAD").split()
    if parents != [target, source]:
        raise AssertionError("Git merge must have the target and exact source commits as its parents.")
    _assert_quads(_git(directory, "show", f"HEAD:{MODEL_FILE}"), expected)
    return {"base": base, "targetParent": target, "sourceParent": source, "commit": commit}


def verify_git(directory: Path, snapshots: dict[str, str], commits: dict[str, str], cli: Path) -> dict:
    """Check branch ancestry, graph fidelity, and conflict handling with la-gram-git."""
    node = shutil.which("node")
    if node is None:
        raise RuntimeError("Node is required to run the prebuilt la-gram-git merge driver.")
    cli = cli.resolve(strict=True)
    version = subprocess.run(
        [node, str(cli), "--version"], cwd=directory, text=True, capture_output=True, check=True, timeout=10,
    ).stdout.strip()
    env = {"LINKED_ARCHI_INTEROP_NODE": node, "LINKED_ARCHI_INTEROP_CLI": str(cli)}
    _git(
        directory, "config", "merge.la-gram.driver",
        '"$LINKED_ARCHI_INTEROP_NODE" "$LINKED_ARCHI_INTEROP_CLI" merge %O %A %B %P',
    )

    if _git(directory, "symbolic-ref", "--short", "HEAD") != "main":
        raise AssertionError("Git qualification must start on main.")
    if _git(directory, "rev-parse", "main", "target-state").splitlines() != [commits["seed"], commits["conflict"]]:
        raise AssertionError("Git qualification must start at the independent branch heads.")

    target1 = _commit(directory, snapshots["workspace"], "Rename Payments from the workspace")
    first = _merge(directory, target1, commits["diagram1"], commits["seed"], snapshots["merge1"], env)
    target2 = _commit(directory, snapshots["advanced"], "Rename the web shop independently")
    second = _merge(directory, target2, commits["diagram2"], commits["diagram1"], snapshots["merge2"], env)

    _git_output(_run_git(directory, "merge", "--no-ff", "--no-edit", commits["diagram2"], extra_env=env))
    if _git(directory, "rev-parse", "HEAD") != second["commit"]:
        raise AssertionError("Merging the same source commit must leave the target head unchanged.")

    if _git(directory, "merge-base", "main", commits["conflict"]) != commits["diagram2"]:
        raise AssertionError("The conflict must use the last integrated source commit as its base.")
    conflict = _run_git(directory, "merge", "--no-ff", "--no-edit", commits["conflict"], extra_env=env)
    output = conflict.stdout + conflict.stderr
    expected_message = "1 change made on both sides to the same thing"
    if conflict.returncode != 1 or expected_message not in output or "Payment operations" not in output:
        raise AssertionError(f"Git did not report the expected la-gram conflict:\n{output}")
    if _git(directory, "status", "--porcelain") != f"UU {MODEL_FILE}":
        raise AssertionError("The Git index must hold the unresolved model conflict.")
    if _git(directory, "rev-parse", "main", "target-state").splitlines() != [second["commit"], commits["conflict"]]:
        raise AssertionError("The conflict must leave both committed branch heads unchanged.")

    held_label = _quad("payments", LABEL, _label("Payment services"), "semantic")
    held_model = _with_value(parse_trig(snapshots["merge2"]), held_label, _label("Payments"))
    _assert_quads((directory / MODEL_FILE).read_text(encoding="utf-8"), trig_of(held_model))
    _git(directory, "merge", "--abort")
    if _git(directory, "status", "--porcelain"):
        raise AssertionError("Aborting the test conflict must restore a clean Git checkout.")
    return {
        "laGramGitVersion": version,
        "sourceHead": commits["conflict"],
        "firstMerge": first,
        "secondMerge": second,
        "repeatPreservedHead": second["commit"],
        "conflict": {"base": commits["diagram2"], "targetHead": second["commit"], "sourceHead": commits["conflict"]},
    }
