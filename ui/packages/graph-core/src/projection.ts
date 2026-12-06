import type { GraphData, GraphEdge, GraphNode } from '@linked.archi/view-contracts';

import { graphSearchTokens, matchesGraphSearch } from './search';
import { relationshipRules, structureProjection, type DisplayNode, type DisplayEdge } from './structure';

export type Direction = 'both' | 'outgoing' | 'incoming';
export interface GraphOptions {
  search?: string;
  nodeType?: string;
  relationshipType?: string;
  focusIri?: string;
  depth?: number;
  direction?: Direction;
  pathTarget?: string;
  maxNodes?: number;
  maxEdges?: number;
  hideIsolated?: boolean;
  viewId?: string; diagram?: boolean; nest?: boolean; collapsed?: string[];
  mode?: 'neighbourhood' | 'dependencies' | 'impact';
  modelIri?: string; source?: string; facet?: { id: string; value: string };
  rankBy?: string;
}
export interface GraphProjection {
  nodes: DisplayNode[];
  edges: DisplayEdge[];
  matchingNodes: number;
  matchingEdges: number;
  limited: boolean;
  warnings: string[];
  pathLength: number | null;
}

function adjacency(nodes: GraphNode[], edges: GraphEdge[], direction: Direction) {
  const links = new Map(nodes.map(n => [n.iri, [] as { target: string; edge: string }[]]));
  for (const edge of edges) {
    if (direction !== 'incoming') links.get(edge.source)?.push({ target: edge.target, edge: edge.iri });
    if (direction !== 'outgoing') links.get(edge.target)?.push({ target: edge.source, edge: edge.iri });
  }
  return links;
}

// Projection selection precedes display limits, so a focus node near the end of
// a dataset remains explorable. Every operation stays within the supplied data.
export function projectGraph(data: GraphData, options: GraphOptions = {}): GraphProjection {
  const warnings: string[] = [];
  const byId = new Map(data.nodes.map(n => [n.iri, n]));
  if (byId.size !== data.nodes.length || new Set(data.edges.map(e => e.iri)).size !== data.edges.length) {
    throw new Error('Graph node and relationship identifiers must each be unique.');
  }
  const view = options.viewId ? data.views?.find(v => v.iri === options.viewId) : undefined;
  if (options.viewId && !view) throw new Error('Unknown source view.');
  const viewNodes = view ? new Set(view.nodeIris) : null, viewEdges = view ? new Set(view.edgeIris) : null;
  const query = graphSearchTokens(options.search ?? '');
  let nodes = data.nodes.filter(n => (!options.nodeType || n.type === options.nodeType)
    && (!viewNodes || viewNodes.has(n.iri))
    && (!options.modelIri || n.modelIri === options.modelIri) && (!options.source || n.source === options.source)
    && (!options.facet || n.facets?.[options.facet.id]?.includes(options.facet.value))
    && matchesGraphSearch(n, query));
  const allowed = new Set(nodes.map(n => n.iri));
  const validEdges = data.edges.filter(e => byId.has(e.source) && byId.has(e.target));
  if (validEdges.length < data.edges.length) warnings.push('Relationships with unavailable endpoints were omitted.');
  let edges = validEdges.filter(e => (!viewEdges || viewEdges.has(e.iri)) && allowed.has(e.source) && allowed.has(e.target)
    && (!options.relationshipType || (e.type || e.label) === options.relationshipType));
  if (options.hideIsolated && !options.focusIri) {
    const connected = new Set(edges.flatMap(e => [e.source, e.target]));
    nodes = nodes.filter(n => connected.has(n.iri));
  }
  let pathLength: number | null = null;
  if (options.focusIri) {
    const root = options.focusIri;
    if (!allowed.has(root)) {
      nodes = []; edges = [];
      warnings.push('The focus entity is excluded by the current filters. Clear the filters or return to the overview.');
    } else {
      const dependencyMode = options.mode === 'dependencies' || options.mode === 'impact';
      const rules = relationshipRules(data);
      const traversed = dependencyMode ? edges.flatMap(e => {
        const direction = rules.get(e.type ?? '')?.dependency;
        return direction === 'source-to-target' ? [e] : direction === 'target-to-source' ? [{ ...e, source: e.target, target: e.source }] : [];
      }) : edges;
      const links = adjacency(nodes, traversed, dependencyMode ? (options.mode === 'impact' ? 'incoming' : 'outgoing') : options.direction ?? 'both');
      if (dependencyMode) warnings.push('Dependency traversal follows declared relationship-type directions within the loaded graph.');
      const reached = new Set([root]), queue = [root], distances = new Map([[root, 0]]);
      const previous = new Map<string, { node: string; edge: string }>();
      const depth = options.pathTarget || dependencyMode ? Infinity : Math.max(1, Math.min(3, options.depth ?? 1));
      for (let i = 0; i < queue.length; i++) {
        const node = queue[i], distance = distances.get(node)!;
        if (node === options.pathTarget) break;
        if (distance >= depth) continue;
        for (const link of links.get(node) ?? []) {
          if (reached.has(link.target)) continue;
          reached.add(link.target); queue.push(link.target);
          distances.set(link.target, distance + 1); previous.set(link.target, { node, edge: link.edge });
        }
      }
      if (options.pathTarget) {
        const target = options.pathTarget, pathNodes = new Set([root]), pathEdges = new Set<string>();
        if (reached.has(target)) {
          pathLength = distances.get(target)!;
          let cursor = target; pathNodes.add(cursor);
          while (cursor !== root) {
            const parent = previous.get(cursor)!;
            pathEdges.add(parent.edge); pathNodes.add(parent.node); cursor = parent.node;
          }
        } else warnings.push('No path was found in the loaded dataset with these filters and direction.');
        nodes = nodes.filter(n => pathNodes.has(n.iri)); edges = edges.filter(e => pathEdges.has(e.iri));
      } else {
        nodes = nodes.filter(n => reached.has(n.iri)); edges = edges.filter(e => reached.has(e.source) && reached.has(e.target));
      }
      // Prioritize the focus entity before applying the display cap.
      nodes.sort((a, b) => (distances.get(a.iri) ?? Infinity) - (distances.get(b.iri) ?? Infinity));
    }
  }
  const matchingNodes = nodes.length, matchingEdges = edges.length;
  const nodeLimit = Math.max(1, Math.min(500, options.maxNodes ?? 250));
  const edgeLimit = Math.max(0, Math.min(1000, options.maxEdges ?? 1000));
  // Prefer connected neighbourhoods to an arbitrary prefix of IRI-sorted data.
  // Sorting only when capped keeps uncapped input order stable.
  if (!options.focusIri && nodes.length > nodeLimit) {
    const links = adjacency(nodes, edges, 'both');
    const score = (n: GraphNode) => options.rankBy ? n.measures?.[options.rankBy] ?? -Infinity : links.get(n.iri)?.length ?? 0;
    const ranked = [...nodes].sort((a, b) => score(b) - score(a) || a.iri.localeCompare(b.iri));
    const visited = new Set<string>(), ordered: GraphNode[] = [];
    for (const seed of ranked) {
      if (visited.has(seed.iri)) continue;
      const queue = [seed.iri]; visited.add(seed.iri);
      for (let i = 0; i < queue.length && ordered.length < nodeLimit; i++) {
        ordered.push(byId.get(queue[i])!);
        const neighbours = (links.get(queue[i]) ?? []).map(l => l.target)
          .sort((a, b) => (links.get(b)?.length ?? 0) - (links.get(a)?.length ?? 0) || a.localeCompare(b));
        for (const next of neighbours) if (!visited.has(next)) { visited.add(next); queue.push(next); }
      }
      if (ordered.length === nodeLimit) break;
    }
    nodes = ordered;
  } else nodes = nodes.slice(0, nodeLimit);
  const displayed = new Set(nodes.map(n => n.iri));
  edges = edges.filter(e => displayed.has(e.source) && displayed.has(e.target)).slice(0, edgeLimit);
  const limited = matchingNodes > nodes.length || matchingEdges > edges.length;
  if (limited) warnings.push(`Display limited to ${nodeLimit} entities and ${edgeLimit} relationships. Narrow the filters or focus on an entity.`);
  return structureProjection(data, { nodes, edges, matchingNodes, matchingEdges, limited, warnings, pathLength }, options);
}

export function graphElements(graph: Pick<GraphProjection, 'nodes' | 'edges'>) {
  // Cytoscape shares a namespace for nodes and edges. Keep internal identifiers
  // separate from semantic IRIs; never build selectors from caller-supplied IRIs.
  const ids = new Map(graph.nodes.map(n => [n.iri, `n:${n.displayId ?? n.iri}`]));
  return [
    ...graph.nodes.map(n => ({ group: 'nodes' as const, data: { id: `n:${n.displayId ?? n.iri}`, iri: n.iri, label: n.label, type: n.type, description: n.description,
      ...(n.parentId ? { parent: `n:${n.parentId}` } : {}), collapsedCount: n.collapsedCount ?? 0 } })),
    ...graph.edges.map(e => ({ group: 'edges' as const, data: { id: `e:${e.displayId ?? e.iri}`, iri: e.iri,
      source: e.sourceId ? `n:${e.sourceId}` : ids.get(e.source)!, target: e.targetId ? `n:${e.targetId}` : ids.get(e.target)!, label: e.label,
      members: e.members ?? [e.iri], type: e.type ?? '' } }))
  ];
}
