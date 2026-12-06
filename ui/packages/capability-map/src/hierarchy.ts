import type { Capability } from '@linked.archi/view-contracts';
export interface Occurrence { key: string; capability: Capability; children: Occurrence[]; cycle: boolean }
export function buildForest(capabilities: Capability[], maxOccurrences = 1500): { roots: Occurrence[]; warnings: string[] } {
  const byId = new Map(capabilities.map(c => [c.iri, c]));
  if (byId.size !== capabilities.length) throw new Error('Capability identifiers must be unique.');
  const children = new Map<string, Capability[]>();
  const roots: Capability[] = [], warnings = new Set<string>(), reached = new Set<string>();
  let count = 0;
  for (const cap of capabilities) {
    const parents = [...new Set(cap.parentIds)].filter(id => byId.has(id));
    if (parents.length < cap.parentIds.length) warnings.add('Some parent references are missing or duplicated.');
    if (parents.length > 1) warnings.add('Shared capabilities appear under each parent; they retain one semantic identity.');
    if (!parents.length) roots.push(cap);
    for (const parent of parents) children.set(parent, [...(children.get(parent) ?? []), cap]);
  }
  function visit(cap: Capability, trail: string[]): Occurrence | null {
    if (count >= maxOccurrences || trail.length >= 20) { warnings.add('Hierarchy display limit reached. Narrow the input to see more.'); return null; }
    count++; reached.add(cap.iri);
    const cycle = trail.includes(cap.iri);
    if (cycle) warnings.add('A hierarchy cycle was detected; recursive expansion stops at the repeated capability.');
    const path = [...trail, cap.iri];
    return { key: JSON.stringify(path), capability: cap, cycle, children: cycle ? [] : (children.get(cap.iri) ?? []).map(c => visit(c, path)).filter((c): c is Occurrence => c !== null) };
  }
  const forest: Occurrence[] = [];
  for (const cap of roots) { const node = visit(cap, []); if (node) forest.push(node); }
  for (const cap of capabilities) if (!reached.has(cap.iri)) { const node = visit(cap, []); if (node) forest.push(node); }
  return { roots: forest, warnings: [...warnings] };
}
export function filterForest(roots: Occurrence[], search: string): Occurrence[] {
  const query = search.trim().toLowerCase();
  if (!query) return roots;
  return roots.flatMap(node => {
    const children = filterForest(node.children, query);
    return node.capability.label.toLowerCase().includes(query) || children.length ? [{ ...node, children }] : [];
  });
}
