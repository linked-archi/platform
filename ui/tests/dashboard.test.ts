import { describe, expect, it } from 'vitest';
import { evaluateQuestion, modelHealthDashboard, parseDashboardDefinition, type Evidence, type GraphData } from '@linked.archi/view-contracts';
const evidence: Evidence = { datasetId: 'example', revision: 'v1', synthetic: true, truncated: false, warnings: [] };
const node = (iri: string, label = iri, type = 'Component', description = '') => ({ iri, label, type, description });
const data: GraphData = {
  evidence,
  nodes: [node('a', 'Alpha', 'Component', 'Defined'), node('b', 'Beta'), node('c', 'alpha', 'Component', 'x'), node('d', 'Alpha', 'Service', 'y')],
  edges: [{ iri: 'e1', source: 'a', target: 'b', label: 'uses' }, { iri: 'e2', source: 'a', target: 'zz', label: 'dangling' }]
};
describe('model-health dashboard', () => {
  it('answers core quality questions with explicit populations', () => {
    expect(evaluateQuestion('model-inventory', data).rows).toEqual([{ label: 'Component', value: 3 }, { label: 'Service', value: 1 }]);
    expect(evaluateQuestion('missing-definitions', data).rows.map(r => r.iri)).toEqual(['b']);
    const orphans = evaluateQuestion('orphans', data);
    expect(orphans.rows.map(r => r.iri)).toEqual(['c', 'd']);
    expect(orphans.population).toBe(4);
    expect(evaluateQuestion('duplicate-labels', data).rows.map(r => r.iri)).toEqual(['a', 'c']);
    const integrity = evaluateQuestion('relationship-integrity', data);
    expect(integrity.rows.map(r => r.iri)).toEqual(['e2']);
    expect(integrity.populationLabel).toBe('relationships');
  });
  it('reports unknown view membership instead of zero', () => {
    const r = evaluateQuestion('not-in-any-view', data);
    expect(r.status).toBe('unavailable');
    const withViews = evaluateQuestion('not-in-any-view', { ...data, views: [{ iri: 'v', label: 'V', nodeIris: ['a', 'b'], edgeIris: [], occurrences: [], connections: [] }] });
    expect(withViews.rows.map(r => r.iri)).toEqual(['c', 'd']);
  });
  it('carries what each answer does not prove', () => {
    for (const w of modelHealthDashboard.widgets) expect(evaluateQuestion(w.question, data).question.doesNotProve.length).toBeGreaterThan(20);
  });
  it('validates dashboard definitions strictly', () => {
    expect(parseDashboardDefinition(JSON.parse(JSON.stringify(modelHealthDashboard)))).toEqual(modelHealthDashboard);
    expect(() => parseDashboardDefinition({ ...modelHealthDashboard, script: 'x' })).toThrow();
    expect(() => parseDashboardDefinition({ ...modelHealthDashboard, widgets: [{ id: 'a', question: 'drop-graph', renderer: 'kpi' }] })).toThrow('Unknown question');
    expect(() => parseDashboardDefinition({ ...modelHealthDashboard, widgets: [{ id: 'a', question: 'orphans', renderer: 'kpi' }, { id: 'a', question: 'orphans', renderer: 'kpi' }] })).toThrow();
  });
});
