import type { Capability, CapabilityData, GraphData, ViewDataSource, ViewBundle } from '@linked.archi/view-contracts';
import { overviewReport } from './report';
const base = 'https://example.org/architecture/';
const definitions: [string, string, string[], number | null, string, string[]][] = [
  ['engage', 'Customer engagement', [], 3, 'Invest', []],
  ['discover', 'Understand needs', ['engage'], 2, 'Invest', ['Insight studio']],
  ['reach', 'Connect with customers', ['engage'], 3, 'Maintain', ['Contact hub']],
  ['support', 'Resolve requests', ['engage'], 4, 'Maintain', ['Contact hub']],
  ['deliver', 'Product delivery', [], 2, 'Invest', []],
  ['design', 'Design products', ['deliver'], 3, 'Invest', ['Product studio']],
  ['fulfil', 'Fulfil orders', ['deliver'], 2, 'Transform', ['Order desk']],
  ['quality', 'Assure quality', ['deliver'], null, 'Assess', []],
  ['enable', 'Enterprise enablement', [], 4, 'Maintain', []],
  ['people', 'Develop people', ['enable'], 3, 'Invest', ['People space']],
  ['finance', 'Manage finances', ['enable'], 4, 'Maintain', ['Finance desk']],
  ['insight', 'Decision intelligence', ['engage', 'enable'], 0, 'Assess', ['Insight studio']]
];
function bundle(): ViewBundle {
  const evidence = { datasetId: 'synthetic-studio', revision: 'example-v1', synthetic: true, truncated: false, warnings: [] };
  const capabilities: Capability[] = definitions.map(([id, label, parents, maturity, disposition, applications]) => ({
    iri: base + id, label, description: `Illustrative capability: ${label.toLowerCase()}. This is synthetic demonstration content.`, parentIds: parents.map(p => base + p),
    values: { ...(maturity === null ? {} : { maturity }), disposition, applications }
  }));
  const capData: CapabilityData = { capabilities, evidence, overlays: [
    { id: 'maturity', label: 'Maturity', kind: 'numeric', min: 0, max: 5 },
    { id: 'disposition', label: 'Investment direction', kind: 'categorical', colors: { Invest: '#cce7dd', Maintain: '#e5edf3', Transform: '#f4dfbf', Assess: '#ede4f1' } },
    { id: 'applications', label: 'Supporting applications', kind: 'list' }
  ] };
  const applications = [...new Set(definitions.flatMap(d => d[5]))];
  const applicationIri = (label: string) => base + 'application/' + label.toLowerCase().replaceAll(' ', '-');
  const graph: GraphData = { evidence, relationshipTypes: [
    { iri: 'Composition', label: 'Composition', dependency: 'none', containment: { whole: 'source', priority: 1 } },
    { iri: 'Supports', label: 'Supports', dependency: 'target-to-source' }
  ], nodes: [
    ...capabilities.map(c => ({ iri: c.iri, label: c.label, type: 'Capability', description: c.description })),
    ...applications.map(label => ({ iri: applicationIri(label), label, type: 'Application', description: 'Synthetic application used to demonstrate coverage.' }))
  ], edges: [
    ...capabilities.flatMap(c => c.parentIds.map(parent => ({ iri: `${c.iri}/part-of/${parent.split('/').pop()}`, source: parent, target: c.iri, label: 'Composition', type: 'Composition' }))),
    ...capabilities.flatMap(c => (c.values.applications as string[]).map(app => ({ iri: `${c.iri}/supported-by/${applicationIri(app).split('/').pop()}`, source: applicationIri(app), target: c.iri, label: 'Supports', type: 'Supports' })))
  ] };
  return { capabilities: capData, graph, report: overviewReport(capData, graph) };
}
export class SyntheticDataSource implements ViewDataSource {
  async listDatasets(signal?: AbortSignal) { signal?.throwIfAborted(); const example = bundle(); return [{ id: 'synthetic-studio', label: 'Example enterprise', status: 'ready', counts: { capabilities: example.capabilities.capabilities.length, elements: example.graph.nodes.length, relationships: example.graph.edges.length } }]; }
  async load(id: string, signal?: AbortSignal) { signal?.throwIfAborted(); if (id !== 'synthetic-studio') throw new Error('Unknown example dataset.'); return bundle(); }
}
