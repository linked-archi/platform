import { describe, expect, it } from 'vitest';
import cytoscape from 'cytoscape';
import { graphElements, projectGraph } from '../packages/graph-view/src/projection';
import { nodeColour, nodePresentation } from '../packages/graph-view/src/presentation';
import type { GraphData, GraphEdge, GraphNode } from '@linked.archi/view-contracts';
const node = (iri: string, type = 'Capability'): GraphNode => ({ iri, label: iri, type, description: '' });
const edge = (iri: string, source: string, target: string, label = 'Connects'): GraphEdge => ({ iri, source, target, label });
const graph = (nodes: GraphNode[], edges: GraphEdge[]): GraphData => ({ nodes, edges, evidence: { datasetId: 'test', revision: 'v1', synthetic: true, truncated: false, warnings: [] } });

describe('graph exploration scope', () => {
  const data = graph([node('a'), node('b'), node('c'), node('d'), node('isolated')], [edge('ab', 'a', 'b'), edge('ab2', 'a', 'b'), edge('bc', 'b', 'c'), edge('db', 'd', 'b'), edge('aa', 'a', 'a')]);
  it('preserves directed parallel relationships, loops and isolated nodes', () => {
    const projection = projectGraph(data);
    expect(projection.nodes.map(n => n.iri)).toContain('isolated');
    expect(projection.edges.map(e => e.iri)).toEqual(['ab', 'ab2', 'bc', 'db', 'aa']);
    expect(projectGraph(data, { focusIri: 'isolated' }).nodes.map(n => n.iri)).toEqual(['isolated']);
  });
  it('traverses incoming and outgoing edges without reversing stored arrows', () => {
    const incoming = projectGraph(data, { focusIri: 'b', direction: 'incoming' });
    expect(new Set(incoming.nodes.map(n => n.iri))).toEqual(new Set(['a', 'b', 'd']));
    expect(incoming.edges.find(e => e.iri === 'ab')).toMatchObject({ source: 'a', target: 'b' });
    expect(projectGraph(data, { focusIri: 'b', direction: 'outgoing' }).nodes.map(n => n.iri)).toEqual(['b', 'c']);
  });
  it('expands bounded hop counts through cycles', () => {
    const cyclic = graph(data.nodes, [...data.edges, edge('ca', 'c', 'a')]);
    expect(projectGraph(cyclic, { focusIri: 'a', direction: 'outgoing', depth: 1 }).nodes).toHaveLength(2);
    expect(projectGraph(cyclic, { focusIri: 'a', direction: 'outgoing', depth: 3 }).nodes).toHaveLength(3);
  });
  it('finds a shortest path and discloses when no path exists in scope', () => {
    const path = projectGraph(data, { focusIri: 'a', pathTarget: 'c', direction: 'outgoing' });
    expect(path.pathLength).toBe(2); expect(path.edges.map(e => e.iri)).toEqual(['ab', 'bc']);
    const missing = projectGraph(data, { focusIri: 'c', pathTarget: 'a', direction: 'outgoing' });
    expect(missing.pathLength).toBeNull(); expect(missing.edges).toEqual([]); expect(missing.warnings.join()).toContain('No path');
    expect(projectGraph(data, { focusIri: 'c', pathTarget: 'a', direction: 'both' }).pathLength).toBe(2);
  });
  it('applies filters before traversal and never reintroduces filtered endpoints', () => {
    const filtered = projectGraph(data, { focusIri: 'a', search: 'isolated' });
    expect(filtered.nodes).toEqual([]); expect(filtered.warnings.join()).toContain('excluded');
    expect(projectGraph(data, { relationshipType: 'Missing' }).edges).toEqual([]);
    const types = graph([node('a', 'App'), node('b')], [edge('ab', 'a', 'b')]);
    expect(projectGraph(types, { nodeType: 'App' }).nodes.map(n => n.iri)).toEqual(['a']);
    expect(projectGraph(types, { nodeType: 'App' }).edges).toEqual([]);
  });
  it('filters authored relationships by their semantic type rather than their label', () => {
    const data = graph([node('a'), node('b')], [
      { ...edge('one', 'a', 'b', 'Provides customer support'), type: 'urn:Serving' },
      { ...edge('two', 'b', 'a', 'Serves reporting'), type: 'urn:Serving' },
      { ...edge('three', 'a', 'b', 'Provides customer support'), type: 'urn:Association' }
    ]);
    expect(projectGraph(data, { relationshipType: 'urn:Serving' }).edges.map(e => e.iri)).toEqual(['one', 'two']);
  });
  it('focuses beyond the default display cap and removes all dangling display edges', () => {
    const large = graph(Array.from({ length: 300 }, (_, i) => node(`n${i}`)), Array.from({ length: 299 }, (_, i) => edge(`e${i}`, `n${i}`, `n${i + 1}`)));
    const result = projectGraph(large);
    expect(result.nodes).toHaveLength(250); expect(result.limited).toBe(true);
    expect(result.edges.every(e => result.nodes.some(n => n.iri === e.source) && result.nodes.some(n => n.iri === e.target))).toBe(true);
    expect(projectGraph(large, { focusIri: 'n299', direction: 'incoming' }).nodes.map(n => n.iri)).toEqual(['n299', 'n298']);
  });
  it('reports edge caps and invalid endpoints separately from isolated entities', () => {
    const result = projectGraph(graph(data.nodes, [...data.edges, edge('bad', 'a', 'missing')]), { maxEdges: 1 });
    expect(result.edges).toHaveLength(1); expect(result.nodes).toHaveLength(5);
    expect(result.warnings.join()).toContain('unavailable endpoints'); expect(result.limited).toBe(true);
  });
  it('caps the overview around connected entities even after an isolated IRI prefix', () => {
    const data = graph([...Array.from({ length: 270 }, (_, i) => node(`a${i}`)), node('hub'), node('leaf'), node('end')],
      [edge('one', 'hub', 'leaf'), edge('two', 'hub', 'end')]);
    const result = projectGraph(data, { maxNodes: 3 });
    expect(new Set(result.nodes.map(n => n.iri))).toEqual(new Set(['hub', 'leaf', 'end']));
    expect(result.edges).toHaveLength(2);
    expect(result.matchingNodes).toBe(273);
    expect(result.limited).toBe(true);
    expect(projectGraph(data, { hideIsolated: true }).nodes).toHaveLength(3);
    expect(projectGraph(data, { hideIsolated: true, focusIri: 'a1' }).nodes.map(n => n.iri)).toEqual(['a1']);
    expect(projectGraph(data, { maxNodes: 500 }).nodes).toHaveLength(273);
  });
  it('keeps near neighbours ahead of earlier input nodes when a focused view is capped', () => {
    const data = graph([node('far'), node('middle'), node('root')], [edge('a', 'root', 'middle'), edge('b', 'middle', 'far')]);
    expect(projectGraph(data, { focusIri: 'root', depth: 3, maxNodes: 2 }).nodes.map(n => n.iri)).toEqual(['root', 'middle']);
  });
  it('rejects duplicate identities', () => {
    expect(() => projectGraph(graph([node('a'), node('a')], []))).toThrow('unique');
    expect(() => projectGraph(graph([node('a')], [edge('e', 'a', 'a'), edge('e', 'a', 'a')]))).toThrow('unique');
  });
});

describe('notation presentation', () => {
  it('uses stable layer colours and bounded labels without mutating semantic labels', () => {
    const n = { ...node('app', 'https://meta.linked.archi/archimate3/onto#ApplicationComponent'), label: 'A very long application name '.repeat(10) };
    expect(nodeColour(n.type).name).toBe('Application');
    expect(nodeColour('https://meta.linked.archi/uml#Node').name).toBe('UML');
    const card = nodePresentation(n, 4, false), compact = nodePresentation(n, 1000, true);
    expect(card.displayLabel.split('\n').length).toBeLessThanOrEqual(3);
    expect(compact.width).toBeLessThanOrEqual(42);
    expect(compact.displayLabel.length).toBeLessThanOrEqual(32);
    expect(n.label.length).toBeGreaterThan(100);
  });
});

describe('Cytoscape data boundary', () => {
  it('keeps node and relationship IRIs distinct even when they share a value', () => {
    const data = graph([node('urn:shared'), node('urn:other')], [edge('urn:shared', 'urn:shared', 'urn:other')]);
    const cy = cytoscape({ headless: true, elements: graphElements(projectGraph(data)), layout: { name: 'preset' } });
    try {
      expect(cy.nodes()).toHaveLength(2); expect(cy.edges()).toHaveLength(1);
      expect(cy.edges()[0].source().data('iri')).toBe('urn:shared');
      expect(cy.edges()[0].target().data('iri')).toBe('urn:other');
    } finally { cy.destroy(); }
  });
  it('does not mutate semantic data when nodes are moved or selected', () => {
    const data = graph([node('urn:a[1]'), node('urn:b')], [edge('urn:ab', 'urn:a[1]', 'urn:b')]);
    const before = JSON.stringify(data);
    const cy = cytoscape({ headless: true, elements: graphElements(projectGraph(data)), layout: { name: 'preset' } });
    try {
      cy.getElementById('n:urn:a[1]').position({ x: 120, y: -50 }).select();
      expect(cy.getElementById('n:urn:a[1]').position()).toEqual({ x: 120, y: -50 });
      expect(JSON.stringify(data)).toBe(before);
    } finally { cy.destroy(); }
  });
});
