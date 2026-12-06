import copy
import json
from pathlib import Path
import tempfile
import unittest
import pyoxigraph as ox
from linked_archi_graph import build, profile, write

ROOT = Path(__file__).resolve().parents[3]
EX = 'https://example.org/portable/'

class ProjectorTest(unittest.TestCase):
    def setUp(self):
        self.store = ox.Store()
        self.store.load(path=str(ROOT / 'fixtures/portable-graph.ttl'), format=ox.RdfFormat.TURTLE)
    def project(self, **kwargs):
        return build(self.store, dataset_id='portable-example', revision='v1', synthetic=True, **kwargs)
    def test_identity_and_restatements(self):
        graph, details = self.project()
        self.assertEqual(4, len(graph['nodes']))
        self.assertEqual(5, len(graph['edges']))
        serving = [e for e in graph['edges'] if e['source'] == EX+'catalog' and e['target'] == EX+'portal']
        self.assertEqual({EX+'serving', EX+'parallel'}, {e['iri'] for e in serving})
        self.assertEqual(graph['snapshotId'], details['snapshotId'])
        self.assertEqual(graph, self.project()[0])
    def test_duplicate_occurrences_keep_connections(self):
        graph, _ = self.project()
        view = graph['views'][0]
        self.assertEqual(3, len(view['occurrences']))
        self.assertEqual(2, len([o for o in view['occurrences'] if o['elementIri'] == EX+'catalog']))
        self.assertEqual({EX+'link-left', EX+'link-right'}, {c['id'] for c in view['connections']})
        self.assertEqual([EX+'serving'], view['edgeIris'])
    def test_details_change_fingerprint(self):
        before, _ = self.project()
        self.store.add(ox.Quad(ox.NamedNode(EX+'catalog'), ox.NamedNode('http://www.w3.org/2004/02/skos/core#definition'), ox.Literal('Changed description')))
        after, _ = self.project()
        self.assertNotEqual(before['snapshotId'], after['snapshotId'])
    def test_named_graph_duplicates_do_not_duplicate_entities(self):
        graph, _ = self.project()
        for quad in list(self.store):
            self.store.add(ox.Quad(quad.subject, quad.predicate, quad.object, ox.NamedNode(EX+'graph')))
        self.assertEqual(graph, self.project()[0])
    def test_invalid_endpoint_disclosed(self):
        self.store.add(ox.Quad(ox.NamedNode(EX+'serving'), ox.NamedNode('https://meta.linked.archi/core#target'), ox.NamedNode(EX+'missing')))
        graph, _ = self.project()
        self.assertTrue(graph['evidence']['truncated'])
        self.assertTrue(graph['evidence']['warnings'])
        self.assertNotIn(EX+'serving', {e['iri'] for e in graph['edges']})
    def test_custom_profile(self):
        rules = copy.deepcopy(profile())
        rules['facets'] = [{'id': 'label', 'label': 'Label', 'predicate': 'http://www.w3.org/2000/01/rdf-schema#label'}]
        graph, _ = self.project(rules=rules)
        self.assertEqual(['Catalog'], next(n for n in graph['nodes'] if n['iri'] == EX+'catalog')['facets']['label'])
    def test_empty_views_and_geometry_free_members_are_retained(self):
        self.store.load(input='''@prefix c: <https://meta.linked.archi/core#> .
          @prefix v: <https://meta.linked.archi/core-vis#> .
          <urn:empty> a c:View .
          <urn:geometry-free> a c:View .
          <urn:occurrence> v:view <urn:geometry-free>; v:archElement <https://example.org/portable/catalog> .
        ''', format=ox.RdfFormat.TURTLE)
        graph, _ = self.project()
        views = {v['iri']: v for v in graph['views']}
        self.assertEqual([], views['urn:empty']['nodeIris'])
        self.assertEqual([EX+'catalog'], views['urn:geometry-free']['nodeIris'])
        self.assertEqual([], views['urn:geometry-free']['occurrences'])

    def test_write_pair(self):
        graph, details = self.project()
        with tempfile.TemporaryDirectory() as temp:
            write(graph, details, temp)
            self.assertEqual(graph, json.loads((Path(temp)/'graph.json').read_text()))
            self.assertEqual(details, json.loads((Path(temp)/'details.json').read_text()))

if __name__ == '__main__': unittest.main()
