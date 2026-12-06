"""Portable snapshot projection. No repository paths, registry or tenant assumptions."""
from __future__ import annotations
import argparse
from collections import defaultdict
import hashlib
import json
import math
from pathlib import Path
import tempfile
import os
import pyoxigraph as ox

CORE = "https://meta.linked.archi/core#"
VIS = "https://meta.linked.archi/core-vis#"
RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
RDFS = "http://www.w3.org/2000/01/rdf-schema#"
SKOS = "http://www.w3.org/2004/02/skos/core#"
DCT = "http://purl.org/dc/terms/"


def profile(path=None):
    value = json.loads(Path(path or Path(__file__).with_name("profile.json")).read_text())
    if value.get("schemaVersion") != 1:
        raise ValueError("Unsupported projector profile version")
    for entry in value.get("relationships", []):
        if entry["dependency"] not in ("none", "source-to-target", "target-to-source"):
            raise ValueError("Invalid dependency rule")
        if "containment" in entry and entry["containment"]["whole"] not in ("source", "target"):
            raise ValueError("Invalid containment rule")
    return value


def build(store, *, dataset_id, revision, rules=None, synthetic=False, extra_warnings=()):
    rules = rules or profile()
    index = defaultdict(lambda: defaultdict(set))
    for quad in store:
        if isinstance(quad.subject, ox.NamedNode):
            index[quad.subject.value][quad.predicate.value].add(quad.object)

    def values(subject, predicate):
        return index.get(subject, {}).get(predicate, set())
    def iris(subject, predicate):
        return sorted(v.value for v in values(subject, predicate) if isinstance(v, ox.NamedNode))
    def one(subject, predicate):
        vals = iris(subject, predicate)
        return vals[0] if len(vals) == 1 else None
    def literals(subject, predicate):
        return sorted((v for v in values(subject, predicate) if isinstance(v, ox.Literal)), key=lambda v: (0 if v.language == "en" else 1 if not v.language else 2, v.value))
    def preferred(subject, predicates, fallback=""):
        for predicate in predicates:
            vals = literals(subject, predicate)
            if vals: return vals[0].value
        return fallback
    def local(iri):
        return iri.rsplit("#", 1)[-1].rsplit("/", 1)[-1]
    def label(iri):
        return preferred(iri, [SKOS + "prefLabel", RDFS + "label", SKOS + "notation", DCT + "identifier"], local(iri))
    def klass(iri):
        types = iris(iri, RDF + "type")
        return next((t for t in types if not t.startswith(CORE)), types[0] if types else "")
    warnings = list(extra_warnings)
    nodes = []
    for iri in sorted(index):
        if not set(iris(iri, RDF + "type")).intersection(rules["elementTypes"]): continue
        node = {"iri": iri, "label": label(iri), "type": klass(iri), "description": ""}
        model = one(iri, CORE + "inModel")
        if model: node["modelIri"] = model
        facets, measures = {}, {}
        for f in rules.get("facets", []):
            entries = sorted({v.value for v in values(iri, f["predicate"]) if isinstance(v, (ox.Literal, ox.NamedNode))})
            if entries: facets[f["id"]] = entries
        for m in rules.get("measures", []):
            vals = literals(iri, m["predicate"])
            if len(vals) != 1: continue
            try:
                number = float(vals[0].value)
                if math.isfinite(number) and abs(number) <= 1e12: measures[m["id"]] = number
            except ValueError: pass
        if facets: node["facets"] = facets
        if measures: node["measures"] = measures
        nodes.append(node)
    node_ids = {n["iri"] for n in nodes}
    edges, represented, dropped = [], set(), 0
    for iri in sorted(index):
        if CORE + "QualifiedRelationship" not in iris(iri, RDF + "type"): continue
        source, target = one(iri, CORE + "source"), one(iri, CORE + "target")
        if source not in node_ids or target not in node_ids:
            dropped += 1; continue
        kind = klass(iri)
        edges.append({"iri": iri, "source": source, "target": target, "type": kind,
                      "label": preferred(iri, [SKOS + "prefLabel", RDFS + "label"], local(kind))})
        represented.add((source, kind, target))
    # Only declared predicates become direct edges. A restatement of an existing
    # qualified relationship never becomes a duplicate; genuine parallel edges stay.
    for rule in rules.get("relationships", []):
        for predicate in rule.get("predicates", []):
            for source in sorted(node_ids):
                for target in iris(source, predicate):
                    if target not in node_ids or (source, rule["iri"], target) in represented: continue
                    digest = hashlib.sha256(json.dumps([source, predicate, target]).encode()).hexdigest()
                    edges.append({"iri": "urn:linked-archi:statement:" + digest, "source": source, "target": target,
                                  "type": rule["iri"], "label": rule["label"], "derived": True})
                    represented.add((source, rule["iri"], target))
    if len(nodes) > 100000 or len(edges) > 300000:
        raise ValueError("Snapshot exceeds the portable graph size limits")
    edges.sort(key=lambda e: e["iri"])
    edge_by_id = {e["iri"]: e for e in edges}
    if dropped: warnings.append(f"{dropped} qualified relationships excluded because endpoints were ambiguous or outside the element projection.")
    view_ids = {iri for iri in index if set(iris(iri, RDF + "type")).intersection({CORE + "View", CORE + "Diagram"})}
    members_by_view, rels_by_view, drawings_by_view = defaultdict(set), defaultdict(set), defaultdict(list)
    for iri in sorted(index):
        for view_id in iris(iri, CORE + "inView"):
            if iri in node_ids: members_by_view[view_id].add(iri)
            if iri in edge_by_id: rels_by_view[view_id].add(iri)
        for view_id in iris(iri, VIS + "view"): drawings_by_view[view_id].append(iri)
    views = []
    for view_id in sorted(view_ids):
        members = members_by_view[view_id].copy()
        rels = rels_by_view[view_id].copy()
        occurrences = []
        for occurrence in drawings_by_view[view_id]:
            element = one(occurrence, VIS + "archElement")
            if element not in node_ids: continue
            members.add(element)
            try:
                coords = {key: float(literals(occurrence, VIS + predicate)[0].value) for key, predicate in
                          [("x", "bounds-x"), ("y", "bounds-y"), ("width", "bounds-w"), ("height", "bounds-h")]}
                if not all(math.isfinite(x) and abs(x) <= 1e12 for x in coords.values()) or min(coords["width"], coords["height"]) <= 0: raise ValueError()
            except (IndexError, ValueError):
                warnings.append("A diagram occurrence has unavailable or invalid bounds; its semantic membership is retained."); continue
            occurrences.append({"id": occurrence, "elementIri": element, **coords}); members.add(element)
        occurrence_by_id = {o["id"]: o for o in occurrences}
        connections = []
        for connection in drawings_by_view[view_id]:
            relationship = one(connection, VIS + "archRelationship")
            source, target = one(connection, VIS + "source"), one(connection, VIS + "target")
            edge = edge_by_id.get(relationship)
            if edge: rels.add(relationship)
            if not edge or source not in occurrence_by_id or target not in occurrence_by_id: continue
            if occurrence_by_id[source]["elementIri"] != edge["source"] or occurrence_by_id[target]["elementIri"] != edge["target"]: continue
            if values(connection, VIS + "points"): warnings.append("Recorded connection routes are not projected; viewer routing is generated.")
            connections.append({"id": connection, "relationshipIri": relationship, "sourceId": source, "targetId": target}); rels.add(relationship)
        for iri in rels: members.update([edge_by_id[iri]["source"], edge_by_id[iri]["target"]])
        view = {"iri": view_id, "label": label(view_id), "nodeIris": sorted(members), "edgeIris": sorted(rels),
                "occurrences": occurrences, "connections": connections}
        model, viewpoint = one(view_id, CORE + "inModel"), one(view_id, CORE + "viewConformsToViewpoint")
        if model: view["modelIri"] = model
        if viewpoint: view["viewpoint"] = viewpoint
        views.append(view)
    model_ids = sorted({n["modelIri"] for n in nodes + views if "modelIri" in n})
    graph = {"schemaVersion": 1, "snapshotId": "", "nodes": nodes, "edges": edges, "views": views,
             "models": [{"iri": iri, "label": label(iri)} for iri in model_ids],
             "relationshipTypes": [{k: v for k, v in rule.items() if k != "predicates"} for rule in rules.get("relationships", [])],
             "facets": [{"id": f["id"], "label": f["label"]} for f in rules.get("facets", [])],
             "measures": [{k: v for k, v in m.items() if k != "predicate"} for m in rules.get("measures", [])],
             "evidence": {"datasetId": dataset_id, "revision": revision, "synthetic": synthetic, "truncated": bool(dropped), "warnings": sorted(set(warnings))}}
    def detail(iri):
        return {"iri": iri, "description": preferred(iri, [SKOS + "definition", DCT + "description", RDFS + "comment"]),
                "attributes": {p: sorted(v.value for v in vals if isinstance(v, ox.Literal)) for p, vals in sorted(index.get(iri, {}).items()) if any(isinstance(v, ox.Literal) for v in vals)}}
    details = {"schemaVersion": 1, "snapshotId": "", "nodeCount": len(nodes), "edgeCount": len(edges),
               "nodes": [detail(n["iri"]) for n in nodes], "edges": [detail(e["iri"]) for e in edges]}
    fingerprint = hashlib.sha256(json.dumps([graph, details], sort_keys=True, separators=(",", ":")).encode()).hexdigest()
    graph["snapshotId"] = details["snapshotId"] = "sha256:" + fingerprint
    return graph, details


def write(graph, details, out):
    out = Path(out); out.mkdir(parents=True, exist_ok=True)
    for name, payload in [("graph.json", graph), ("details.json", details)]:
        with tempfile.NamedTemporaryFile(mode="w", encoding="utf8", dir=out, delete=False) as stream:
            json.dump(payload, stream, ensure_ascii=False, separators=(",", ":")); stream.write("\n"); temp = stream.name
        os.replace(temp, out / name)


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--data", type=Path, action="append", required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--dataset-id", required=True); parser.add_argument("--revision", required=True)
    parser.add_argument("--profile", type=Path); parser.add_argument("--synthetic", action="store_true")
    parser.add_argument("--warning", action="append", default=[])
    parser.add_argument("--memory-limit-mib", type=int, help="Optional process address-space limit (platform worker)")
    args = parser.parse_args(argv)
    if args.memory_limit_mib is not None:
        if args.memory_limit_mib < 128: parser.error("Memory limit must be at least 128 MiB")
        import resource
        bound = args.memory_limit_mib * 1024 * 1024
        resource.setrlimit(resource.RLIMIT_AS, (bound, bound))
    formats = {".trig": ox.RdfFormat.TRIG, ".ttl": ox.RdfFormat.TURTLE, ".nq": ox.RdfFormat.N_QUADS, ".nt": ox.RdfFormat.N_TRIPLES, ".rdf": ox.RdfFormat.RDF_XML}
    store = ox.Store()
    for path in args.data:
        if path.suffix.lower() not in formats: parser.error("Expected .trig, .ttl, .nq, .nt or .rdf input")
        if path.stat().st_size > 64 * 1024 * 1024: parser.error("Input file exceeds 64 MiB")
        store.load(path=str(path), format=formats[path.suffix.lower()])
    graph, details = build(store, dataset_id=args.dataset_id, revision=args.revision, rules=profile(args.profile), synthetic=args.synthetic, extra_warnings=args.warning)
    write(graph, details, args.out)
    print(f"Wrote {len(graph['nodes'])} entities, {len(graph['edges'])} relationships and {len(graph['views'])} views to {args.out}")
    return 0
