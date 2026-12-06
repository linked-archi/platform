import { expect, it, vi } from 'vitest';
import { fromCapabilityBindings, fromDeliverableContext, fromPrototypeProjection, PrototypeDataSource, SyntheticDataSource } from '@linked.archi/view-adapters';
import type { Evidence } from '@linked.archi/view-contracts';
const evidence: Evidence = { datasetId: 'example', revision: 'v1', synthetic: true, truncated: false, warnings: [] };
const projection = { importId: 'example', nodes: [{ id: 'urn:a', label: 'A', type: 'Capability', documentation: 'Text' }, { id: 'urn:b', label: 'B', type: 'Capability' }], edges: [{ id: 'urn:ab', source: 'urn:a', target: 'urn:b', label: 'Composition' }], truncated: false, warnings: [] };
it('adapts declared capability query bindings, parents, zero and list overlays', () => {
  const result = fromCapabilityBindings([
    { iri: { type: 'uri', value: 'urn:a' }, label: { type: 'literal', value: 'A' }, parentIri: 'urn:p1' },
    { iri: 'urn:a', label: 'A', parentIri: 'urn:p2' }
  ], evidence, [
    { definition: { id: 'score', label: 'Score', kind: 'numeric' }, rows: [{ capabilityIri: 'urn:a', value: '0' }] },
    { definition: { id: 'apps', label: 'Apps', kind: 'list' }, rows: [{ capabilityIri: 'urn:a', value: 'one' }, { capabilityIri: 'urn:a', value: 'two' }, { capabilityIri: 'urn:unknown', value: 'three' }] }
  ]);
  expect(result.capabilities[0].parentIds).toEqual(['urn:p1', 'urn:p2']);
  expect(result.capabilities[0].values).toMatchObject({ score: 0, apps: ['one', 'two'] });
  expect(result.evidence.warnings.join()).toContain('outside');
});
it('rejects conflicting query rows and unsupported RDF terms', () => {
  expect(() => fromCapabilityBindings([{ iri: 'urn:a', label: 'A' }, { iri: 'urn:a', label: 'B' }], evidence)).toThrow('Conflicting');
  expect(() => fromCapabilityBindings([{ iri: { type: 'bnode', value: 'a' }, label: 'A' }], evidence)).toThrow('IRI');
  expect(() => fromCapabilityBindings([{ iri: 'urn:a', label: 'A' }], evidence, [{ definition: { id: 'n', label: 'N', kind: 'numeric' }, rows: [{ capabilityIri: 'urn:a', value: 'no' }] }])).toThrow('non-numeric');
});
it('adapts ordered la-generate scalar sections without evaluating templates', () => {
  const result = fromDeliverableContext({ meta: { title: 'Example' }, sections: [{ order: 2, title: 'Second', resultKey: 'second' }, { order: 1, title: 'First', resultKey: 'first' }], data: { first: [{ Name: 'A', Value: null }], second: [] } }, evidence);
  expect(result.sections.map(s => s.id)).toEqual(['first', 'second']);
  expect(result.sections[0].rows[0].Value).toBe('');
  expect(() => fromDeliverableContext({ meta: {}, sections: [{ order: 1, title: 'Bad', resultKey: 'bad' }], data: { bad: [{ nested: { value: 'unsupported' } }] } }, evidence)).toThrow('text');
});
it('checks projection identity, uniqueness, endpoints and evidence', () => {
  expect(fromPrototypeProjection(projection, 'example').nodes[0].description).toBe('Text');
  expect(() => fromPrototypeProjection(projection, 'different')).toThrow('different import');
  expect(() => fromPrototypeProjection({ ...projection, nodes: projection.nodes.slice(0, 1) }, 'example')).toThrow('missing endpoint');
  expect(() => fromPrototypeProjection({ ...projection, nodes: [projection.nodes[0], projection.nodes[0]] }, 'example')).toThrow('Duplicate');
  expect(() => fromPrototypeProjection({ ...projection, truncated: 'false' }, 'example')).toThrow('boolean');
});
const snapshot = { schemaVersion: 1, snapshotId: 'test-pair', ...fromPrototypeProjection(projection, 'example'), views: [] };
const details = { schemaVersion: 1, snapshotId: 'test-pair', nodeCount: 2, edgeCount: 1, nodes: [], edges: [] };
it('loads a matching snapshot pair sequentially and does not invent overlays', async () => {
  let active = false;
  const fetcher = vi.fn(async (url: string) => {
    expect(active).toBe(false); active = true;
    await new Promise(resolve => setTimeout(resolve, 2)); active = false;
    return Response.json(url.endsWith("/snapshot") ? { importId: "example", status: "ready" } : url.endsWith("/graph.json") ? snapshot : url.endsWith("/details.json") ? details : projection);
  }) as unknown as typeof fetch;
  const result = await new PrototypeDataSource(fetcher).load('example');
  expect(vi.mocked(fetcher).mock.calls.map(c => c[0])).toEqual(['/api/imports/example/capabilities', '/api/imports/example/snapshot', '/api/imports/example/graph.json', '/api/imports/example/details.json']);
  expect(result.capabilities.capabilities[1].parentIds).toEqual(['urn:a']);
  expect(result.capabilities.overlays).toEqual([]); expect(result.graph.evidence.synthetic).toBe(false);
});
it('uses relationship types for source-ID fallback labels while preserving authored text', () => {
  const edges = [
    { ...projection.edges[0], id: 'https://example.org/id-1', label: 'id-1', sourceId: 'id-1', type: 'https://meta.linked.archi/archimate3/onto#Serving' },
    { ...projection.edges[0], id: 'https://example.org/id-2', label: 'Provides customer support', type: 'https://meta.linked.archi/archimate3/onto#Serving' }
  ];
  const result = fromPrototypeProjection({ ...projection, edges }, 'example');
  expect(result.edges.map(e => e.label)).toEqual(['Serving', 'Provides customer support']);
  expect(result.edges[0].iri).toBe(edges[0].id);
  expect(result.edges[0].type).toBe(edges[0].type);
});
it('fails on errors, non-JSON and unsafe IDs without substituting synthetic data', async () => {
  await expect(new PrototypeDataSource(async () => new Response('', { status: 503 })).load('example')).rejects.toThrow('503');
  await expect(new PrototypeDataSource(async () => new Response('<html>')).listDatasets()).rejects.toThrow('JSON');
  const fetcher = vi.fn();
  await expect(new PrototypeDataSource(fetcher).load('../secret')).rejects.toThrow('identifier'); expect(fetcher).not.toHaveBeenCalled();
});
it('rejects oversize responses and duplicate dataset identities', async () => {
  await expect(new PrototypeDataSource(async () => new Response(' '.repeat(8 * 1024 * 1024 + 1), { headers: { 'content-type': 'application/json' } })).listDatasets()).rejects.toThrow('8 MiB');
  const job = { id: 'example', filename: 'example.xml', status: 'ready', counts: {} };
  await expect(new PrototypeDataSource(async () => Response.json({ imports: [job, job] })).listDatasets()).rejects.toThrow('Duplicate');
});
it('ships consistent synthetic evidence and independent instances', async () => {
  const source = new SyntheticDataSource(), list = await source.listDatasets(), data = await source.load(list[0].id);
  expect(list[0].counts.elements).toBe(data.graph.nodes.length);
  expect(list[0].counts.relationships).toBe(data.graph.edges.length);
  expect(data.graph.nodes.every(n => n.iri.startsWith('https://example.org/'))).toBe(true);
  data.capabilities.capabilities[0].label = 'Changed';
  expect((await source.load(list[0].id)).capabilities.capabilities[0].label).not.toBe('Changed');
});

it('rejects a stale snapshot pair and an unrelated import revision', async () => {
  for (const wrongRevision of [false, true]) {
    const source = new PrototypeDataSource(async url => Response.json(String(url).endsWith('/capabilities') ? projection
      : String(url).endsWith('/snapshot') ? { importId: 'example', status: 'ready' }
      : String(url).endsWith('/graph.json') ? { ...snapshot, evidence: { ...snapshot.evidence, revision: wrongRevision ? 'old' : snapshot.evidence.revision } }
      : { ...details, snapshotId: 'old-pair' }));
    await expect(source.load('example')).rejects.toThrow(wrongRevision ? 'revision' : 'different snapshot');
  }
});
it('reports snapshot failure and cancels pending snapshot polling', async () => {
  const source = new PrototypeDataSource(async url => Response.json(String(url).endsWith('/capabilities') ? projection : { importId: 'example', status: 'failed', message: 'Projector unavailable' }));
  await expect(source.load('example')).rejects.toThrow('Projector unavailable');
  const controller = new AbortController();
  const pending = new PrototypeDataSource(async url => {
    if (String(url).endsWith('/snapshot')) setTimeout(() => controller.abort(), 5);
    return Response.json(String(url).endsWith('/capabilities') ? projection : { importId: 'example', status: 'pending' });
  });
  await expect(pending.load('example', controller.signal)).rejects.toThrow();
});
it('uses import-scoped search and encoded neighbourhood parameters', async () => {
  const calls: string[] = [];
  const source = new PrototypeDataSource(async url => { calls.push(String(url)); return Response.json(projection); });
  expect((await source.search('example', 'Capability & A'))[0].iri).toBe('urn:a');
  expect((await source.neighbourhood('example', 'urn:a?x=1&y=2', 2)).nodes).toHaveLength(2);
  expect(calls).toEqual(['/api/imports/example/search?q=Capability%20%26%20A', '/api/imports/example/graph?root=urn%3Aa%3Fx%3D1%26y%3D2&depth=2']);
});
