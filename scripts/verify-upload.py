#!/usr/bin/env python3
"""Exercise the browser upload API in an isolated Compose project."""

import json
import hashlib
import importlib.util
import shutil
import http.client
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError
from urllib.parse import quote, urlsplit
from urllib.request import Request, urlopen

PROJECT = Path(__file__).resolve().parents[1]
# The statements the pinned ArchiMate converter writes for fixtures/capability-demo.xml: a release that writes
# other statements changes it.
FIXTURE_STATEMENTS = 157


def main():
    evidence_root = PROJECT / ".local/upload-proofs"
    evidence_root.mkdir(parents=True, exist_ok=True)
    evidence = Path(tempfile.mkdtemp(prefix="run.", dir=evidence_root))
    project_name = "la-upload-proof-" + evidence.name.removeprefix("run.").lower().replace("_", "-")
    (evidence / "compose-project.txt").write_text(project_name + "\n")
    # Refresh only a private copy; never edit the configured semantic source or development bundle.
    spec = importlib.util.spec_from_file_location("prepare_app", PROJECT / "scripts/prepare-app.py")
    prepare = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(prepare)
    semantic_source = evidence / "semantic-source"
    semantic_bundles = evidence / "semantic-bundles"
    shutil.copytree((PROJECT / ".local/semantic-assets/current").resolve(), semantic_source)
    initial_bundle = prepare.refresh_semantic_assets(semantic_source, semantic_bundles)
    env = dict(os.environ, PLATFORM_PORT="0", RDF4J_PORT="0", SEMANTIC_BUNDLE_DIR=str(semantic_bundles))
    compose = ["docker", "compose", "--project-directory", str(PROJECT), "--env-file",
               str(PROJECT / "config/runtime.env"), "--project-name", project_name]
    print(f"Project: {project_name}\nEvidence: {evidence}", flush=True)
    passed = False

    def command(*args, timeout=300, capture=False):
        return subprocess.run([*compose, *args], env=env, cwd=PROJECT, check=True,
                              timeout=timeout, text=True, capture_output=capture)

    def retained(job, filename):
        return command("exec", "-T", "app", "cat",
                       f"/var/linked-archi/imports/{job['id']}/{filename}", capture=True).stdout

    def service_url(service):
        deadline = time.monotonic() + 10
        observed = []

        def loopback_url(value):
            try:
                address = urlsplit("http://" + value.strip())
                if (address.hostname == "127.0.0.1" and address.port and not address.path
                        and not address.query and not address.fragment and address.username is None):
                    return f"http://127.0.0.1:{address.port}"
            except ValueError:
                pass
            return None

        while time.monotonic() < deadline:
            try:
                published = command("port", service, "8080", capture=True,
                                    timeout=max(0.1, min(2, deadline - time.monotonic()))).stdout.strip()
                observed.append({"composePort": published})
                resolved = next((url for value in published.splitlines() if (url := loopback_url(value))), None)
                if not resolved and time.monotonic() < deadline:
                    identifier = command("ps", "--quiet", service, capture=True,
                                         timeout=max(0.1, min(2, deadline - time.monotonic()))).stdout.strip()
                    if identifier and time.monotonic() < deadline:
                        inspected = subprocess.run(
                            ["docker", "inspect", "--format", "{{json .NetworkSettings.Ports}}", identifier],
                            env=env, cwd=PROJECT, check=True, text=True, capture_output=True,
                            timeout=max(0.1, min(2, deadline - time.monotonic())))
                        ports = (json.loads(inspected.stdout) or {}).get("8080/tcp") or []
                        observed.append({"inspectedPorts": ports})
                        resolved = next((url for port in ports if
                                         (url := loopback_url(f'{port.get("HostIp", "")}:{port.get("HostPort", "")}'))), None)
                if resolved:
                    (evidence / f"{service}-url.txt").write_text(resolved + "\n")
                    (evidence / f"{service}-port-discovery.json").write_text(json.dumps(observed, indent=2) + "\n")
                    return resolved
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired, ValueError) as error:
                observed.append({"error": str(error)})
            time.sleep(min(0.25, max(0, deadline - time.monotonic())))
        (evidence / f"{service}-port-discovery.json").write_text(json.dumps(observed, indent=2) + "\n")
        raise AssertionError(f"No published loopback port for {service}:8080 after 10 seconds; "
                             f"see {evidence / f'{service}-port-discovery.json'}")

    def request(base, path, data=None, headers=None, expected=200):
        req = Request(base + path, data=data, headers=headers or {})
        try:
            with urlopen(req, timeout=30) as response:
                status, body = response.status, response.read()
        except HTTPError as response:
            status, body = response.code, response.read()
        assert status == expected, f"{path}: expected {expected}, got {status}: {body[:1000]!r}"
        return body

    def upload(base, payload, filename="capability-demo.xml"):
        return json.loads(request(base, "/api/imports", payload,
            {"Content-Type": "application/xml", "X-Filename": quote(filename)}, expected=202))

    def wait_job(base, job, expected="ready"):
        deadline = time.monotonic() + 240
        while time.monotonic() < deadline:
            job = json.loads(request(base, "/api/imports/" + job["id"]))
            if job["status"] in ("ready", "failed"):
                (evidence / f'{job["id"]}.json').write_text(json.dumps(job, indent=2) + "\n")
                assert job["status"] == expected, job
                return job
            time.sleep(0.5)
        raise AssertionError(f"Import did not complete: {job}")

    def view(base, job, kind, suffix="", expected=200):
        return json.loads(request(base, f'/api/imports/{job["id"]}/{kind}{suffix}', expected=expected))

    def snapshot(base, job):
        deadline = time.monotonic() + 130
        while time.monotonic() < deadline:
            state = view(base, job, "snapshot")
            assert state["status"] != "failed", state
            if state["status"] == "ready":
                graph = view(base, job, "graph.json")
                details = view(base, job, "details.json")
                assert graph["snapshotId"] == details["snapshotId"]
                assert graph["evidence"]["datasetId"] == job["id"]
                assert graph["evidence"]["revision"] == "import:" + job["id"]
                assert details["nodeCount"] == len(graph["nodes"])
                assert details["edgeCount"] == len(graph["edges"])
                return graph
            time.sleep(0.2)
        raise AssertionError("Snapshot generation timed out")

    def check_views(base, job, labels):
        graph = view(base, job, "graph")
        capabilities = view(base, job, "capabilities")
        for kind, projection, expected_nodes in (("graph", graph, 5), ("capabilities", capabilities, 4)):
            assert projection["importId"] == job["id"], projection
            assert projection["filename"] == job["filename"], projection
            assert len(projection["nodes"]) == expected_nodes, projection
            assert len(projection["edges"]) == 4, projection
            assert projection["totals"] == {"nodes": expected_nodes, "edges": 4}, projection
            assert projection["modelTotals"] == {"nodes": expected_nodes, "edges": 4}, projection
            assert projection["limits"] == {"nodes": 500, "edges": 1500}, projection
            assert projection["truncated"] is False, projection
            nodes = {node["sourceId"]: node for node in projection["nodes"]}
            expected_ids = set(labels) - ({"portal"} if kind == "capabilities" else set())
            assert set(nodes) == expected_ids, projection
            assert {source: node["label"] for source, node in nodes.items()} == {
                source: labels[source] for source in expected_ids
            }, projection
            source_ids = {node["id"]: source for source, node in nodes.items()}
            edges = {(source_ids[edge["source"]], source_ids[edge["target"]], edge["type"].rsplit("#", 1)[-1])
                     for edge in projection["edges"]}
            assert edges == {
                ("commerce", "billing", "Composition"),
                ("commerce", "fulfilment", "Composition"),
                ("billing", "customer-data", "Aggregation"),
                ("fulfilment", "customer-data", "Aggregation"),
            }, projection
            assert len({edge["id"] for edge in projection["edges"]}) == 4, projection
            (evidence / f'{job["id"]}-{kind}.json').write_text(json.dumps(projection, indent=2) + "\n")
        capability_ids = {node["sourceId"]: node["id"] for node in capabilities["nodes"]}
        assert capabilities["roots"] == [capability_ids["commerce"]], capabilities
        assert capabilities["cycles"] == [], capabilities
        assert capabilities["diagnosticsScope"] == "displayed", capabilities
        assert len(capabilities["multipleParents"]) == 1, capabilities
        shared = capabilities["multipleParents"][0]
        assert shared["id"] == capability_ids["customer-data"], capabilities
        assert set(shared["parents"]) == {capability_ids["billing"], capability_ids["fulfilment"]}, capabilities
        graph_nodes = {node["sourceId"]: node for node in graph["nodes"]}
        portal = graph_nodes["portal"]
        assert portal["type"] == "https://meta.linked.archi/archimate3/onto#ApplicationComponent", portal
        assert all(portal["id"] not in (edge["source"], edge["target"]) for edge in graph["edges"]), graph
        neighbourhood = view(base, job, "graph", "?root=" + quote(portal["id"], safe="") + "&depth=1")
        assert neighbourhood["nodes"] == [portal] and neighbourhood["edges"] == [], neighbourhood
        assert neighbourhood["modelTotals"] == {"nodes": 5, "edges": 4}, neighbourhood
        return graph, capabilities

    try:
        with (evidence / "startup.log").open("w") as log:
            subprocess.run([*compose, "up", "--detach", "--build", "--wait", "--wait-timeout", "300", "app"],
                           env=env, cwd=PROJECT, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=600)
        app = service_url("app")
        rdf = service_url("rdf4j")
        (evidence / "app-url.txt").write_text(app + "\n")
        root = request(app, "/").decode()
        assert "<html" in root.lower() and "upload" in root.lower(), "Upload page was not served"
        assert json.loads(request(app, "/api/imports"))["imports"] == []
        fixture = (PROJECT / "fixtures/capability-demo.xml").read_bytes()
        assert request(app, "/fixtures/capability-demo.xml") == fixture
        headers = {"Content-Type": "application/xml", "X-Filename": "invalid.xml"}
        for payload in (b"<model", b'<model xmlns="http://www.archimatetool.com/archimate"/>',
                        b'<!DOCTYPE model [<!ENTITY x SYSTEM "file:///etc/passwd">]>' + fixture.split(b"?>", 1)[1]):
            req = Request(app + "/api/imports", data=payload, headers=headers)
            try:
                with urlopen(req, timeout=30) as response:
                    raise AssertionError(f"Unsafe/invalid XML accepted with status {response.status}")
            except HTTPError as error:
                assert error.code in (400, 415), (error.code, error.read())
        request(app, "/api/imports", fixture, {**headers, "Origin": "https://unrelated.example"}, expected=403)
        request(app, "/api/imports", fixture, {"Content-Type": "text/plain"}, expected=415)
        # Reject from the headers, before requiring the browser to send the oversized file.
        address = urlsplit(app)
        large_request = http.client.HTTPConnection(address.hostname, address.port, timeout=10)
        try:
            large_request.putrequest("POST", "/api/imports")
            large_request.putheader("Content-Type", "application/xml")
            large_request.putheader("Content-Length", str(20 * 1024 * 1024 + 1))
            large_request.endheaders()
            assert large_request.getresponse().status == 413
        finally:
            large_request.close()
        assert json.loads(request(app, "/api/imports"))["imports"] == [], "Rejected uploads left visible jobs"
        print("Input size, XML/DTD, format and cross-origin rejection passed.", flush=True)

        first_pending = upload(app, fixture)
        for kind in ("graph", "capabilities"):
            view(app, first_pending, kind, expected=409)
        first = wait_job(app, first_pending)
        assert first["validation"]["status"] == "conforms", first
        first_semantic = retained(first, "semantic-manifest.json")
        first_manifest = json.loads(first_semantic)
        assert first_manifest["bundleSha256"] == initial_bundle
        (evidence / "first-semantic-manifest.json").write_text(first_semantic)
        expected_counts = {"statements": FIXTURE_STATEMENTS, "elements": 5, "relationships": 4, "capabilities": 4, "views": 1, "graphs": 4}
        assert all(first["counts"][key] == value for key, value in expected_counts.items()), first
        assert request(app, first["links"]["source"]) == fixture
        canonical = request(app, first["links"]["rdf"])
        (evidence / "model.trig").write_bytes(canonical)
        assert b"reifies" in canonical and len(canonical) > 100
        assert int(request(rdf, "/rdf4j-server/repositories/linked-archi/size")) == FIXTURE_STATEMENTS

        labels = {
            "commerce": "Commerce", "billing": "Billing", "fulfilment": "Order fulfilment",
            "customer-data": "Customer information management", "portal": "Commerce portal",
        }
        first_graph, first_capabilities = check_views(app, first, labels)
        first_snapshot = snapshot(app, first)
        assert len(first_snapshot["nodes"]) == 5
        assert len(first_snapshot["views"]) == 1
        assert first_snapshot["views"][0]["occurrences"], "Converted ArchiMate coordinates must reach the snapshot"
        found = view(app, first, "search", "?q=commerce")
        assert found["total"] == 2
        assert all("commerce" in n["label"].lower() for n in found["nodes"])
        view(app, first, "search", "?q=", expected=400)
        view(app, first, "search", expected=400)
        commerce = next(node["id"] for node in first_graph["nodes"] if node["sourceId"] == "commerce")
        for suffix in ("?graph=urn:other", "?query=SELECT", "?endpoint=http://example.org", "?depth=1",
                       "?root=", "?root=not-an-iri", "?root=" + quote(commerce, safe="") + "&depth=0",
                       "?root=" + quote(commerce, safe="") + "&depth=4",
                       "?root=" + quote(commerce, safe="") + "&depth=1&depth=2"):
            view(app, first, "graph", suffix, expected=400)
        view(app, first, "graph", "?root=urn%3Amissing", expected=404)
        view(app, first, "capabilities", "?root=" + quote(commerce, safe=""), expected=400)
        view(app, {"id": "00000000-0000-0000-0000-000000000000"}, "graph", expected=404)
        view(app, {"id": "00000000-0000-0000-0000-000000000000"}, "capabilities", expected=404)

        revised_labels = {source: "Revised " + label for source, label in labels.items()}
        revised_fixture = fixture.replace(b">Commerce capabilities</name>", b">Revised commerce capabilities</name>")
        for source, label in labels.items():
            revised_fixture = revised_fixture.replace(
                (">" + label + "</name>").encode(), (">" + revised_labels[source] + "</name>").encode())
        # A harmless source change exercises hot refresh while the same app keeps running.
        changed_asset = "core/core-shapes.ttl"
        with (semantic_source / changed_asset).open("a") as source:
            source.write("\n# Synthetic hot-refresh proof.\n")
        refreshed_bundle = prepare.refresh_semantic_assets(semantic_source, semantic_bundles)
        assert refreshed_bundle != initial_bundle
        second = wait_job(app, upload(app, revised_fixture, "another-import.xml"))
        second_semantic = retained(second, "semantic-manifest.json")
        second_manifest = json.loads(second_semantic)
        (evidence / "second-semantic-manifest.json").write_text(second_semantic)
        assert second_manifest["bundleSha256"] == refreshed_bundle
        assert second_manifest["files"][changed_asset] != first_manifest["files"][changed_asset]
        assert retained(first, "semantic-manifest.json") == first_semantic
        assert hashlib.sha256(retained(first, "semantic-assets/" + changed_asset).encode()).hexdigest() == first_manifest["files"][changed_asset]
        assert hashlib.sha256(retained(second, "semantic-assets/" + changed_asset).encode()).hexdigest() == second_manifest["files"][changed_asset]
        print("Semantic refresh without restart and retained import asset isolation passed.", flush=True)
        assert second["id"] != first["id"]
        assert second["counts"] == first["counts"]
        assert int(request(rdf, "/rdf4j-server/repositories/linked-archi/size")) == 2 * FIXTURE_STATEMENTS
        assert request(app, first["links"]["rdf"]) == canonical, "Re-import changed the first artifact"
        second_graph, second_capabilities = check_views(app, second, revised_labels)
        assert second_graph["modelId"] == first_graph["modelId"]
        assert {node["id"] for node in second_graph["nodes"]} == {node["id"] for node in first_graph["nodes"]}
        assert {edge["id"] for edge in second_capabilities["edges"]} == {edge["id"] for edge in first_capabilities["edges"]}
        assert view(app, first, "graph") == first_graph, "Re-import changed the first graph projection"
        assert view(app, first, "capabilities") == first_capabilities, "Re-import changed the first capability projection"
        print("Conversion, validation, scoped graph/map projections and renamed re-import isolation passed.", flush=True)

        invalid_model = fixture.replace(b'source="commerce" target="billing"', b'source="portal" target="billing"')
        findings = wait_job(app, upload(app, invalid_model, "validation-findings.xml"))
        assert findings["validation"]["status"] == "nonconforming", findings
        assert len(request(app, findings["links"]["report"])) > 100
        assert len(view(app, findings, "graph")["nodes"]) == 5
        assert len(view(app, findings, "capabilities")["nodes"]) == 4
        print("Nonconforming models remain explorable with their validation report.", flush=True)

        without_capabilities = fixture.replace(b'xsi:type="Capability"', b'xsi:type="BusinessActor"')
        empty = wait_job(app, upload(app, without_capabilities, "no-capabilities.xml"))
        empty_map = view(app, empty, "capabilities")
        assert empty_map["nodes"] == [] and empty_map["edges"] == [] and empty_map["roots"] == [], empty_map
        assert empty_map["emptyMessage"], empty_map
        assert len(view(app, empty, "graph")["nodes"]) == 5

        cycle_relationship = (b'<relationship identifier="customer-commerce" xsi:type="Composition" '
                              b'source="customer-data" target="commerce"/>')
        cyclic = wait_job(app, upload(app, fixture.replace(b"</relationships>", cycle_relationship + b"</relationships>"),
                                     "cyclic-capabilities.xml"))
        cycle_map = view(app, cyclic, "capabilities")
        assert len(cycle_map["nodes"]) == 4 and len(cycle_map["edges"]) == 5, cycle_map
        assert cycle_map["cycles"], cycle_map
        assert {node["id"] for node in cycle_map["nodes"]} == {
            identifier for component in cycle_map["cycles"] for identifier in component
        }, cycle_map
        print("Converter-backed empty capability maps and cyclic hierarchy diagnostics passed.", flush=True)

        relationship_endpoint = (b'<relationship identifier="relationship-annotation" xsi:type="Association" '
                                 b'source="commerce-billing" target="portal"/>')
        annotated = wait_job(app, upload(app, fixture.replace(
            b"</relationships>", relationship_endpoint + b"</relationships>"), "relationship-endpoint.xml"))
        assert annotated["counts"]["relationships"] == 5
        assert annotated["counts"]["elements"] == 5
        annotated_graph = view(app, annotated, "graph")
        assert len(annotated_graph["nodes"]) == 5 and len(annotated_graph["edges"]) == 4
        assert annotated_graph["warnings"], "Element-only view must disclose excluded relationship endpoints"
        assert len(view(app, annotated, "capabilities")["nodes"]) == 4
        print("Converter-backed relationship endpoints remain in the published RDF without weakening completeness checks.", flush=True)

        formats = json.loads(request(app, "/api/import-formats"))
        assert {f["id"] for f in formats["formats"]} == {"archimate-exchange", "bpmn", "plantuml"}
        additional = []
        for kind, name, media, expected_labels in (
                ("bpmn", "process-demo.bpmn", "application/xml", {"Review order", "Order received", "Order completed"}),
                ("plantuml", "component-demo.puml", "text/plain", {"Customer portal", "Order service"})):
            payload = (PROJECT / "fixtures" / name).read_bytes()
            pending = json.loads(request(app, "/api/imports", payload,
                {"Content-Type": media, "X-Filename": quote(name), "X-Input-Format": kind}, expected=202))
            imported = wait_job(app, pending)
            assert imported["inputFormat"] == kind
            assert imported["validation"]["status"] in ("conforms", "nonconforming")
            assert imported["conversion"]["coverage"] == "converter-subset"
            assert request(app, imported["links"]["source"]) == payload
            projected = view(app, imported, "graph")
            assert expected_labels <= {node["label"] for node in projected["nodes"]}, projected
            assert projected["edges"], projected
            assert projected["warnings"], "Converter coverage limitations must be visible"
            assert view(app, imported, "capabilities")["nodes"] == []
            converted_snapshot = snapshot(app, imported)
            assert expected_labels <= {n["label"] for n in converted_snapshot["nodes"]}
            assert converted_snapshot["evidence"]["warnings"], "Snapshot must retain converter coverage warnings"
            additional.append((imported, projected, request(app, imported["links"]["rdf"])))
        unsupported = json.loads(request(app, "/api/imports", b"@startuml\ninvalid unsupported syntax\n@enduml\n",
            {"Content-Type": "text/plain", "X-Input-Format": "plantuml", "X-Filename": "bad.puml"}, expected=202))
        wait_job(app, unsupported, expected="failed")
        request(app, "/api/imports", b"@startuml\n!includeurl https://example.org/file\n@enduml\n",
            {"Content-Type": "text/plain", "X-Input-Format": "plantuml"}, expected=400)
        print("BPMN and PlantUML conversion, offline validation, artifact downloads and RDF4J graph views passed.", flush=True)

        size_before_failure = int(request(rdf, "/rdf4j-server/repositories/linked-archi/size"))
        missing_endpoint = fixture.replace(b'source="commerce" target="billing"', b'source="missing" target="billing"')
        failed = wait_job(app, upload(app, missing_endpoint, "missing-endpoint.xml"), expected="failed")
        for kind in ("graph", "capabilities"):
            view(app, failed, kind, expected=409)
        assert int(request(rdf, "/rdf4j-server/repositories/linked-archi/size")) == size_before_failure
        before_restart = json.loads(request(app, "/api/imports"))["imports"]
        # Simulate a pre-snapshot import in this isolated proof volume. Canonical RDF stays untouched.
        command("exec", "-T", "app", "/opt/linked-archi/python/bin/python", "-c",
                "import pathlib,shutil,sys; shutil.rmtree(pathlib.Path('/var/linked-archi/imports')/sys.argv[1]/'graph-snapshot-v1')", first["id"])
        command("restart", "app")
        command("up", "--detach", "--wait", "--wait-timeout", "300", "app")
        app = service_url("app")
        after_restart = json.loads(request(app, "/api/imports"))["imports"]
        assert {j["id"]: j["status"] for j in before_restart} == {j["id"]: j["status"] for j in after_restart}
        assert request(app, first["links"]["rdf"]) == canonical
        assert snapshot(app, first) == first_snapshot, "Backfill must reproduce the immutable pair from retained RDF"
        assert view(app, first, "graph") == first_graph
        assert view(app, first, "capabilities") == first_capabilities
        check_views(app, second, revised_labels)
        for imported, projected, converted in additional:
            assert view(app, imported, "graph") == projected
            assert request(app, imported["links"]["rdf"]) == converted
        print("Failed conversion isolation and import/artifact/view persistence across app restart passed.", flush=True)

        # Model a crash after RDF commit but before publication metadata was persisted.
        command("exec", "-T", "app", "sed", "-i", "s/^status=ready$/status=loading/",
                f'/var/linked-archi/imports/{second["id"]}/job.properties')
        command("restart", "app")
        command("up", "--detach", "--wait", "--wait-timeout", "300", "app")
        app = service_url("app")
        interrupted = json.loads(request(app, "/api/imports/" + second["id"]))
        assert interrupted["status"] == "failed", interrupted
        assert int(request(rdf, "/rdf4j-server/repositories/linked-archi/size")) == size_before_failure - FIXTURE_STATEMENTS
        assert json.loads(request(app, "/api/imports/" + first["id"]))["status"] == "ready"
        assert request(app, first["links"]["rdf"]) == canonical
        for kind in ("graph", "capabilities"):
            view(app, interrupted, kind, expected=409)
        assert view(app, first, "graph") == first_graph
        assert view(app, first, "capabilities") == first_capabilities
        print("Interrupted publication recovery removes only that import's graphs.", flush=True)
        (evidence / "app-url.txt").write_text(app + "\n")
        # Optional browser verification can inspect this isolated project before cleanup.
        if os.environ.get("KEEP_UPLOAD_PROOF") == "1":
            print(f"Retaining isolated test project {project_name} at {app}", flush=True)
        passed = True
    finally:
        with (evidence / "server.log").open("w") as log:
            try:
                subprocess.run([*compose, "logs", "--no-color"], env=env, cwd=PROJECT,
                               stdout=log, stderr=subprocess.STDOUT, timeout=20)
            except subprocess.TimeoutExpired:
                log.write("Log collection timed out.\n")
        if passed and os.environ.get("KEEP_UPLOAD_PROOF") != "1":
            command("down", "--volumes", "--remove-orphans", timeout=60)
        elif not passed:
            try:
                subprocess.run([*compose, "stop"], env=env, cwd=PROJECT, timeout=55)
            except subprocess.TimeoutExpired:
                print(f"Stopping test resources timed out: {project_name}", file=sys.stderr)
            print(f"Failure evidence and stopped test resources retained: {evidence}", file=sys.stderr)
    (evidence / "result.txt").write_text(
        "PASS: upload, conversion, validation, versioned RDF, graph/capability views, input boundaries, "
        "version/failure isolation, empty/cyclic capabilities, automatic snapshot pairs/backfill, search and restart.\n")
    print((evidence / "result.txt").read_text(), end="")


if __name__ == "__main__":
    main()
