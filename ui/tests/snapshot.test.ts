import { describe, expect, it } from 'vitest';
import { parseGraphSnapshot, parseGraphDetails, attachGraphDetails, type GraphSnapshot } from '@linked.archi/view-contracts';
import { graphElements, projectGraph } from '@linked.archi/graph-core';
import { SnapshotDataSource } from '@linked.archi/view-adapters';
const am = 'https://meta.linked.archi/archimate3/onto#';
function fixture(): GraphSnapshot {
  return { schemaVersion: 1, snapshotId: 'example-v1', evidence: { datasetId: 'example', revision: 'v1', synthetic: true, truncated: false, warnings: [] },
    nodes: ['group', 'a', 'b', 'client'].map(iri => ({ iri, label: iri, type: 'Application', description: '', facets: { owner: [iri === 'client' ? 'external' : 'internal'] }, measures: { cost: iri === 'client' ? 100 : 1 } })),
    edges: [
      { iri: 'contains-a', source: 'group', target: 'a', type: am+'Composition', label: 'Composition' },
      { iri: 'contains-b', source: 'group', target: 'b', type: am+'Composition', label: 'Composition' },
      { iri: 'serves-a', source: 'a', target: 'client', type: am+'Serving', label: 'Serving' },
      { iri: 'serves-b', source: 'b', target: 'client', type: am+'Serving', label: 'Serving' }
    ], views: [{ iri: 'diagram', label: 'Diagram', nodeIris: ['a','client'], edgeIris: ['serves-a'],
      occurrences: [{id:'left',elementIri:'a',x:0,y:0,width:100,height:50}, {id:'right',elementIri:'a',x:400,y:0,width:100,height:50}, {id:'bottom',elementIri:'client',x:200,y:200,width:100,height:50}],
      connections: [{id:'link1',relationshipIri:'serves-a',sourceId:'left',targetId:'bottom'}, {id:'link2',relationshipIri:'serves-a',sourceId:'right',targetId:'bottom'}] }]
  };
}
describe('portable graph contract and exploration', () => {
  it('rejects dangling semantic endpoints, duplicate identities and invalid geometry', () => {
    const data = fixture(); data.edges[0].target = 'missing'; expect(() => parseGraphSnapshot(data)).toThrow(/endpoint/);
    const duplicate = fixture(); duplicate.nodes.push(duplicate.nodes[0]); expect(() => parseGraphSnapshot(duplicate)).toThrow(/Duplicate/);
    const geometry = fixture(); geometry.views![0].occurrences[0].width = NaN; expect(() => parseGraphSnapshot(geometry)).toThrow(/number/);
  });
  it('rejects diagram cycles and connections that conflate semantic identities', () => {
    const data = fixture(); data.views![0].occurrences[0].parentId = 'right'; data.views![0].occurrences[1].parentId = 'left'; expect(() => parseGraphSnapshot(data)).toThrow(/cycle/);
    const bad = fixture(); bad.views![0].connections[0].targetId = 'right'; expect(() => parseGraphSnapshot(bad)).toThrow(/semantic endpoints/);
  });
  it('loads paired details without mutating graph and rejects stale pairs', () => {
    const graph = parseGraphSnapshot(fixture());
    const details = { schemaVersion: 1, snapshotId: graph.snapshotId, nodeCount: 4, edgeCount: 4, nodes: [{ iri:'a',description:'A description',attributes:{} }], edges: [] };
    expect(attachGraphDetails(graph,details).nodes.find(n=>n.iri==='a')?.description).toBe('A description');
    expect(graph.nodes.find(n=>n.iri==='a')?.description).toBe('');
    expect(() => attachGraphDetails(graph,{...details,snapshotId:'old'})).toThrow(/different snapshot/);
  });
  it('retains valid empty RDF literal attributes without allowing empty identities', () => {
    const graph = parseGraphSnapshot(fixture());
    const details = { schemaVersion: 1, snapshotId: graph.snapshotId, nodeCount: 4, edgeCount: 4,
      nodes: [{ iri: 'a', description: '', attributes: { 'urn:attribute': ['', 'value'] } }], edges: [] };
    expect(parseGraphDetails(details, graph).nodes[0].attributes['urn:attribute']).toEqual(['', 'value']);
    expect(() => parseGraphDetails({ ...details, nodes: [{ ...details.nodes[0], iri: '' }] }, graph)).toThrow(/text/);
  });
  it('preserves multiple occurrences and explicit connections without inventing edges', () => {
    const data = parseGraphSnapshot(fixture()); const p = projectGraph(data,{viewId:'diagram',diagram:true});
    expect(p.nodes.map(n=>n.iri)).toEqual(['a','a','client']); expect(p.edges.map(e=>e.iri)).toEqual(['serves-a','serves-a']);
    const elements = graphElements(p); expect(new Set(elements.map(e=>e.data.id)).size).toBe(5);
    expect(elements.at(-1)?.data).toMatchObject({source:'n:right',target:'n:bottom'});
    const capped = projectGraph(data,{viewId:'diagram',diagram:true,maxEdges:1}); expect(capped.edges).toHaveLength(1); expect(capped.limited).toBe(true);
  });
  it('collapses containment and retains all aggregated relationship IRIs', () => {
    const p = projectGraph(fixture(),{nest:true,collapsed:['group']});
    expect(p.nodes.map(n=>n.iri)).toEqual(['group','client']); expect(p.nodes[0].collapsedCount).toBe(2);
    expect(p.edges).toHaveLength(1); expect(p.edges[0]).toMatchObject({source:'group',target:'client',members:['serves-a','serves-b']});
  });
  it('breaks containment cycles deterministically while retaining non-tree relationships', () => {
    const data = fixture(); data.edges.push({iri:'cycle',source:'a',target:'group',type:am+'Composition',label:'Composition'});
    const p = projectGraph(data,{nest:true}); expect(p.warnings.join(' ')).toMatch(/cyclic/);
    const parents = new Map(p.nodes.map(n=>[n.iri,n.parentId]));
    for (const n of p.nodes) { const seen = new Set<string>(); let id: string|undefined = n.iri; while(id) {expect(seen.has(id)).toBe(false); seen.add(id); id = parents.get(id); } }
    expect(p.edges.some(e=>e.type===am+'Composition')).toBe(true);
  });
  it('follows dependency rules while retaining original relationship arrow direction', () => {
    const deps = projectGraph(fixture(),{focusIri:'client',mode:'dependencies'});
    expect(deps.nodes.map(n=>n.iri).sort()).toEqual(['a','b','client']); expect(deps.edges[0].source).toBe('a');
    expect(projectGraph(fixture(),{focusIri:'a',mode:'impact'}).nodes.map(n=>n.iri).sort()).toEqual(['a','client']);
    expect(projectGraph(fixture(),{focusIri:'a',mode:'dependencies'}).nodes.map(n=>n.iri)).toEqual(['a']);
  });
  it('applies source view/facet filters before caps and uses measure ranking for overview seeds', () => {
    expect(projectGraph(fixture(),{viewId:'diagram'}).nodes.map(n=>n.iri)).toEqual(['a','client']);
    expect(projectGraph(fixture(),{facet:{id:'owner',value:'external'}}).nodes.map(n=>n.iri)).toEqual(['client']);
    expect(projectGraph(fixture(),{rankBy:'cost',maxNodes:1}).nodes[0].iri).toBe('client');
  });
  it('adapts a snapshot into a workspace without inventing capability mappings', async () => {
    const source = new SnapshotDataSource(fixture()); expect((await source.listDatasets())[0].id).toBe('example');
    const bundle = await source.load('example'); expect(bundle.graph.nodes).toHaveLength(4); expect(bundle.capabilities.capabilities).toEqual([]);
    await expect(source.load('other')).rejects.toThrow(/Unknown/);
  });
});
