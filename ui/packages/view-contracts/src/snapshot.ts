import type { GraphDetails, GraphSnapshot, GraphNode, GraphEdge, GraphSourceView, GraphRelationshipType, GraphOccurrence } from './index';
const object = (v: unknown): Record<string, unknown> => {
  if (!v || typeof v !== 'object' || Array.isArray(v)) throw new Error('Expected a graph object.');
  return v as Record<string, unknown>;
};
const text = (v: unknown, empty = false): string => {
  if (typeof v !== 'string' || (!empty && !v.trim()) || v.length > 65536) throw new Error('Invalid graph text.');
  return v;
};
const list = (v: unknown, max = 100000): unknown[] => {
  if (!Array.isArray(v) || v.length > max) throw new Error('Invalid or oversized graph array.');
  return v;
};
const finite = (v: unknown): number => {
  if (typeof v !== 'number' || !Number.isFinite(v) || Math.abs(v) > 1e12) throw new Error('Invalid graph number.');
  return v;
};
const bool = (v: unknown): boolean => { if (typeof v !== 'boolean') throw new Error('Invalid graph flag.'); return v; };
const strings = (v: unknown) => list(v).map(x => text(x));
function unique(ids: string[]) { if (new Set(ids).size !== ids.length) throw new Error('Duplicate graph identity.'); }
function stringMap(v: unknown, allowEmpty = false): Record<string, string[]> {
  return Object.fromEntries(Object.entries(object(v)).map(([k, values]) => [k, list(values).map(x => text(x, allowEmpty))]));
}
function optionalText(o: Record<string, unknown>, key: string) { return o[key] === undefined ? {} : { [key]: text(o[key]) }; }

export function parseGraphSnapshot(input: unknown): GraphSnapshot {
  const s = object(input), evidence = object(s.evidence);
  if (s.schemaVersion !== 1) throw new Error('Unsupported graph snapshot schema version.');
  const nodes: GraphNode[] = list(s.nodes).map(value => {
    const n = object(value);
    return { iri: text(n.iri), label: text(n.label, true), type: text(n.type, true), description: text(n.description ?? '', true),
      ...optionalText(n, 'modelIri'), ...optionalText(n, 'source'), ...optionalText(n, 'layer'),
      ...(n.facets === undefined ? {} : { facets: stringMap(n.facets) }),
      ...(n.measures === undefined ? {} : { measures: Object.fromEntries(Object.entries(object(n.measures)).map(([k, v]) => [k, finite(v)])) }) };
  });
  unique(nodes.map(n => n.iri)); const nodeIds = new Set(nodes.map(n => n.iri));
  const edges: GraphEdge[] = list(s.edges, 300000).map(value => {
    const e = object(value);
    const edge = { iri: text(e.iri), source: text(e.source), target: text(e.target), label: text(e.label, true),
      ...optionalText(e, 'type'), ...(e.derived === undefined ? {} : { derived: bool(e.derived) }) };
    if (!nodeIds.has(edge.source) || !nodeIds.has(edge.target)) throw new Error('Relationship endpoint is outside the snapshot.');
    return edge;
  });
  unique(edges.map(e => e.iri)); const edgeById = new Map(edges.map(e => [e.iri, e]));
  const relationshipTypes: GraphRelationshipType[] = list(s.relationshipTypes ?? [], 10000).map(value => {
    const t = object(value);
    if (!['source-to-target', 'target-to-source', 'none'].includes(String(t.dependency))) throw new Error('Invalid dependency direction.');
    let containment: GraphRelationshipType['containment'];
    if (t.containment !== undefined) {
      const c = object(t.containment);
      if (c.whole !== 'source' && c.whole !== 'target') throw new Error('Invalid containment direction.');
      containment = { whole: c.whole, priority: finite(c.priority) };
    }
    return { iri: text(t.iri), label: text(t.label), dependency: t.dependency as GraphRelationshipType['dependency'], ...(containment ? { containment } : {}) };
  });
  unique(relationshipTypes.map(t => t.iri));
  const views: GraphSourceView[] = list(s.views ?? [], 10000).map(value => {
    const v = object(value), nodeIris = strings(v.nodeIris), edgeIris = strings(v.edgeIris);
    unique(nodeIris); unique(edgeIris);
    if (nodeIris.some(id => !nodeIds.has(id)) || edgeIris.some(id => !edgeById.has(id))) throw new Error('View member is outside the snapshot.');
    const members = new Set(nodeIris), rels = new Set(edgeIris);
    if (edgeIris.some(id => { const e = edgeById.get(id)!; return !members.has(e.source) || !members.has(e.target); })) throw new Error('View relationship has an endpoint outside the view.');
    const occurrences: GraphOccurrence[] = list(v.occurrences ?? []).map(value => {
      const o = object(value), width = finite(o.width), height = finite(o.height), elementIri = text(o.elementIri);
      if (width <= 0 || height <= 0 || !members.has(elementIri)) throw new Error('Invalid diagram occurrence.');
      return { id: text(o.id), elementIri, x: finite(o.x), y: finite(o.y), width, height, ...optionalText(o, 'parentId') };
    });
    unique(occurrences.map(o => o.id)); const byId = new Map(occurrences.map(o => [o.id, o]));
    for (const o of occurrences) {
      let id: string | undefined = o.parentId; const seen = new Set([o.id]);
      while (id) {
        if (!byId.has(id) || seen.has(id)) throw new Error('Invalid diagram parent or parent cycle.');
        seen.add(id); id = byId.get(id)!.parentId;
      }
    }
    const connections = list(v.connections ?? [], 300000).map(value => {
      const c = object(value), relationshipIri = text(c.relationshipIri), sourceId = text(c.sourceId), targetId = text(c.targetId);
      const edge = edgeById.get(relationshipIri);
      if (!edge || !rels.has(relationshipIri) || byId.get(sourceId)?.elementIri !== edge.source || byId.get(targetId)?.elementIri !== edge.target) throw new Error('Diagram connection does not match semantic endpoints.');
      return { id: text(c.id), relationshipIri, sourceId, targetId, ...(c.bendpoints === undefined ? {} : { bendpoints: list(c.bendpoints, 1000).map(value => { const p = object(value); return { x: finite(p.x), y: finite(p.y) }; }) }) };
    });
    unique(connections.map(c => c.id));
    return { iri: text(v.iri), label: text(v.label), nodeIris, edgeIris, occurrences, connections, ...optionalText(v, 'modelIri'), ...optionalText(v, 'viewpoint') };
  });
  unique(views.map(v => v.iri));
  const models = list(s.models ?? [], 10000).map(value => { const m = object(value); return { iri: text(m.iri), label: text(m.label), ...optionalText(m, 'source') }; });
  unique(models.map(m => m.iri));
  const modelIds = new Set(models.map(m => m.iri));
  if ([...nodes, ...views].some(n => n.modelIri && !modelIds.has(n.modelIri))) throw new Error('Unknown model identity.');
  const definitions = (value: unknown) => list(value ?? [], 1000).map(value => { const d = object(value); return { id: text(d.id), label: text(d.label), ...optionalText(d, 'unit') }; });
  const facets = definitions(s.facets), measures = definitions(s.measures); unique(facets.map(f => f.id)); unique(measures.map(m => m.id));
  return { schemaVersion: 1, snapshotId: text(s.snapshotId), nodes, edges, views, models, relationshipTypes, facets, measures,
    evidence: { datasetId: text(evidence.datasetId), revision: text(evidence.revision), synthetic: bool(evidence.synthetic), truncated: bool(evidence.truncated), warnings: strings(evidence.warnings) } };
}
export function parseGraphDetails(input: unknown, graph: GraphSnapshot): GraphDetails {
  const d = object(input);
  if (d.schemaVersion !== 1 || d.snapshotId !== graph.snapshotId || d.nodeCount !== graph.nodes.length || d.edgeCount !== graph.edges.length) throw new Error('Graph details belong to a different snapshot.');
  const entries = (value: unknown, ids: Set<string>) => {
    const rows = list(value, 300000).map(value => { const r = object(value), iri = text(r.iri); if (!ids.has(iri)) throw new Error('Detail identity is outside the snapshot.'); return { iri, description: text(r.description, true), attributes: stringMap(r.attributes, true) }; });
    unique(rows.map(r => r.iri)); return rows;
  };
  return { schemaVersion: 1, snapshotId: graph.snapshotId, nodeCount: graph.nodes.length, edgeCount: graph.edges.length,
    nodes: entries(d.nodes, new Set(graph.nodes.map(n => n.iri))), edges: entries(d.edges, new Set(graph.edges.map(e => e.iri))) };
}
export function attachGraphDetails(graph: GraphSnapshot, input: unknown): GraphSnapshot {
  const details = parseGraphDetails(input, graph), byId = new Map(details.nodes.map(n => [n.iri, n]));
  return { ...graph, nodes: graph.nodes.map(n => ({ ...n, description: byId.get(n.iri)?.description ?? n.description })) };
}
