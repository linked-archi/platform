import type { GraphBounds, GraphData, GraphEdge, GraphNode, GraphRelationshipType } from '@linked.archi/view-contracts';
import type { GraphProjection } from './projection';
export interface DisplayNode extends GraphNode { displayId?: string; parentId?: string; bounds?: GraphBounds; collapsedCount?: number }
export interface DisplayEdge extends GraphEdge { displayId?: string; sourceId?: string; targetId?: string; members?: string[]; bendpoints?: { x: number; y: number }[] }
const am = 'https://meta.linked.archi/archimate3/onto#';
export const defaultRelationshipTypes: GraphRelationshipType[] = [
  { iri: am + 'Composition', label: 'Composition', dependency: 'none', containment: { whole: 'source', priority: 1 } },
  { iri: am + 'Aggregation', label: 'Aggregation', dependency: 'none', containment: { whole: 'source', priority: 2 } },
  { iri: am + 'Serving', label: 'Serving', dependency: 'target-to-source' },
  { iri: am + 'Realization', label: 'Realization', dependency: 'source-to-target' },
  { iri: am + 'Access', label: 'Access', dependency: 'source-to-target' }
];
export function relationshipRules(data: GraphData) {
  return new Map([...defaultRelationshipTypes, ...(data.relationshipTypes ?? [])].map(t => [t.iri, t]));
}

export function structureProjection(data: GraphData, projection: GraphProjection, options: { viewId?: string; diagram?: boolean; nest?: boolean; collapsed?: string[]; maxNodes?: number; maxEdges?: number }): GraphProjection {
  const result = { ...projection, warnings: [...projection.warnings] };
  const view = data.views?.find(v => v.iri === options.viewId);
  if (options.diagram && view?.occurrences.length) {
    const nodes = new Map(projection.nodes.map(n => [n.iri, n])), edges = new Map(projection.edges.map(e => [e.iri, e]));
    const matchingOccurrences = view.occurrences.filter(o => nodes.has(o.elementIri));
    const occurrences = matchingOccurrences.slice(0, Math.max(1, Math.min(500, options.maxNodes ?? 250)));
    const ids = new Set(occurrences.map(o => o.id));
    result.nodes = occurrences.map(o => ({ ...nodes.get(o.elementIri)!, displayId: o.id, bounds: { x: o.x, y: o.y, width: o.width, height: o.height }, ...(o.parentId && ids.has(o.parentId) ? { parentId: o.parentId } : {}) }));
    // Explicit drawing identities prevent two occurrences of the same entity from
    // silently becoming one node or producing an invented Cartesian set of edges.
    const matchingConnections = view.connections.filter(c => edges.has(c.relationshipIri) && ids.has(c.sourceId) && ids.has(c.targetId));
    result.edges = matchingConnections.slice(0, Math.max(0, Math.min(1000, options.maxEdges ?? 1000))).map(c => ({
      ...edges.get(c.relationshipIri)!, displayId: c.id, sourceId: c.sourceId, targetId: c.targetId, bendpoints: c.bendpoints
    }));
    if (result.edges.some(e => e.bendpoints?.length)) result.warnings.push('Connection routes are generated; recorded bendpoints are retained in the snapshot but not drawn.');
    if (result.nodes.some(n => n.parentId)) result.warnings.push('Container bounds are fitted around their children; leaf occurrence positions use the source diagram.');
    const shownEntities = new Set(result.nodes.map(n => n.iri)), shownEdges = new Set(result.edges.map(e => e.iri));
    if (shownEntities.size < nodes.size || shownEdges.size < edges.size || occurrences.length < matchingOccurrences.length || result.edges.length < matchingConnections.length) {
      result.limited = true; result.warnings.push('Original diagram displays available occurrences and explicit connections only; some model members have no displayed geometry.');
    }
    return result;
  }
  if (options.diagram) result.warnings.push('This source view has no recorded geometry; a generated layout is used.');
  if (!options.nest) return result;
  const rules = relationshipRules(data), ids = new Set(projection.nodes.map(n => n.iri));
  const parent = new Map<string, string>(), parentEdge = new Map<string, string>();
  let rejected = 0;
  for (const node of [...projection.nodes].sort((a, b) => a.iri.localeCompare(b.iri))) {
    const candidates = projection.edges.flatMap(edge => {
      const rule = rules.get(edge.type ?? '')?.containment;
      if (!rule) return [];
      const whole = rule.whole === 'source' ? edge.source : edge.target, part = rule.whole === 'source' ? edge.target : edge.source;
      return part === node.iri && ids.has(whole) ? [{ whole, edge: edge.iri, priority: rule.priority }] : [];
    }).sort((a, b) => a.priority - b.priority || a.whole.localeCompare(b.whole) || a.edge.localeCompare(b.edge));
    for (const candidate of candidates) {
      let cursor: string | undefined = candidate.whole; const seen = new Set([node.iri]); let cycle = false;
      while (cursor) { if (seen.has(cursor)) { cycle = true; break; } seen.add(cursor); cursor = parent.get(cursor); }
      if (cycle) { rejected++; continue; }
      parent.set(node.iri, candidate.whole); parentEdge.set(node.iri, candidate.edge); break;
    }
  }
  if (rejected) result.warnings.push(`${rejected} cyclic containment candidates remain relationships instead of nesting.`);
  const collapsed = new Set(options.collapsed ?? []), representative = new Map<string, string>();
  for (const id of ids) {
    let cursor: string | undefined = id, rep = id;
    while (cursor) { if (collapsed.has(cursor)) rep = cursor; cursor = parent.get(cursor); }
    representative.set(id, rep);
  }
  const hidden = projection.nodes.filter(n => representative.get(n.iri) !== n.iri).length;
  result.nodes = projection.nodes.filter(n => representative.get(n.iri) === n.iri).map(n => ({ ...n,
    ...(parent.has(n.iri) ? { parentId: representative.get(parent.get(n.iri)!)! } : {}),
    collapsedCount: [...representative.values()].filter(rep => rep === n.iri).length - 1
  }));
  const representedContainment = new Set(parentEdge.values()), buckets = new Map<string, DisplayEdge>();
  result.edges = [];
  for (const e of projection.edges) {
    if (representedContainment.has(e.iri)) continue;
    const source = representative.get(e.source)!, target = representative.get(e.target)!;
    const remapped = source !== e.source || target !== e.target;
    if (!remapped) { result.edges.push(e); continue; }
    if (source === target) continue;
    const key = JSON.stringify([source, target, e.type ?? e.label]);
    let item = buckets.get(key);
    if (!item) { item = { ...e, displayId: `aggregate:${key}`, source, target, members: [] }; buckets.set(key, item); }
    item.members!.push(e.iri);
  }
  for (const item of buckets.values()) {
    item.members!.sort(); item.label = `${item.type?.split(/[\/#]/).pop() || item.label} ×${item.members!.length}`; result.edges.push(item);
  }
  if (hidden) result.warnings.push(`${hidden} entities represented by collapsed groups. Aggregated edges retain their member relationship IRIs.`);
  return result;
}
