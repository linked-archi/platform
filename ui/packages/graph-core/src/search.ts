import type { GraphNode } from '@linked.archi/view-contracts';
const fold = (value: string) => value.normalize('NFKD').replace(/\p{M}/gu, '').toLocaleLowerCase();
export const graphSearchTokens = (query: string) => fold(query.trim()).split(/\s+/).filter(Boolean);
export function matchesGraphSearch(node: GraphNode, tokens: string[]): boolean {
  const text = fold(`${node.label} ${node.iri} ${node.type}`);
  return tokens.every(token => text.includes(token));
}
/** Search all loaded entities without reducing the surrounding graph to name matches. */
export function searchGraphNodes(nodes: GraphNode[], query: string, limit = 20): GraphNode[] {
  const q = fold(query.trim()); if (!q) return [];
  const tokens = graphSearchTokens(query);
  return nodes.flatMap(node => {
    const label = fold(node.label), iri = fold(node.iri);
    if (!matchesGraphSearch(node, tokens)) return [];
    return [{ node, score: iri === q ? 4 : label === q ? 3 : label.startsWith(q) ? 2 : 1 }];
  }).sort((a,b) => b.score - a.score || a.node.label.localeCompare(b.node.label) || a.node.iri.localeCompare(b.node.iri)).slice(0, limit).map(r => r.node);
}
