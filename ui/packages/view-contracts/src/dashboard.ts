import type { GraphData } from './index';

/**
 * Model-health dashboard prototype.
 * Question metadata mirrors linked-archi-meta/core/core-questions.ttl (titles, arch:doesNotProve,
 * arch:findingSeverity). Answers are computed from the GraphData display projection as a stand-in
 * for running each question's sh:select on the server; the method of each answer is stated.
 */
export type QuestionId = 'model-inventory' | 'missing-definitions' | 'orphans' | 'not-in-any-view' | 'duplicate-labels' | 'relationship-integrity';
export type Severity = 'info' | 'warning' | 'violation';
export interface QuestionInfo { id: QuestionId; title: string; doesNotProve: string; finding: boolean; severity?: Severity; method: string }
export const coreQuestions: Record<QuestionId, QuestionInfo> = {
  'model-inventory': { id: 'model-inventory', title: 'What does the model contain?', finding: false,
    doesNotProve: 'That the model is complete. The counts describe what was modelled, not what exists in the enterprise.',
    method: 'Elements grouped by type in the graph projection.' },
  'missing-definitions': { id: 'missing-definitions', title: 'Which elements have no definition?', finding: true, severity: 'info',
    doesNotProve: 'That the element is unclear to its readers. A self-explanatory name may need no definition.',
    method: 'Elements whose projected description is empty.' },
  orphans: { id: 'orphans', title: 'Which elements take part in no relationship?', finding: true, severity: 'warning',
    doesNotProve: 'That the element is unused or safe to delete. It may be context drawn on a diagram, or its relationships may be in a model that is not loaded.',
    method: 'Elements that are neither source nor target of a projected relationship.' },
  'not-in-any-view': { id: 'not-in-any-view', title: 'Which elements appear in no view?', finding: true, severity: 'info',
    doesNotProve: 'That the element is irrelevant. Much of a model is only ever queried; this matters where a deliverable is read as complete.',
    method: 'Elements not listed in any projected source view. Unavailable when the projection carries no views.' },
  'duplicate-labels': { id: 'duplicate-labels', title: 'Which elements share a name with another of the same type?', finding: true, severity: 'warning',
    doesNotProve: 'That they are the same thing. A shared name makes two elements candidates for a person to compare, never a merge.',
    method: 'Same type and same case-insensitive label.' },
  'relationship-integrity': { id: 'relationship-integrity', title: 'Which relationships are out of step with their direct triple?', finding: true, severity: 'violation',
    doesNotProve: 'That a query over the direct triples is wrong everywhere: it misses or misreports exactly these relationships.',
    method: 'Projection proxy: relationships whose source or target is not a projected element. The full qualified/direct comparison needs server execution.' }
};

export interface DashboardWidget { id: string; question: QuestionId; renderer: 'kpi' | 'bar' | 'table'; title?: string; select?: boolean }
export interface DashboardDefinition { schemaVersion: 1; kind: 'dashboard'; title: string; widgets: DashboardWidget[] }
export interface QuestionRow { iri?: string; label: string; type?: string; value?: number; detail?: string }
export interface QuestionResult {
  question: QuestionInfo;
  status: 'answered' | 'unavailable';
  reason?: string;
  /** Matching rows; for model-inventory, number of elements. */
  count: number;
  /** Explicit denominator: elements (or relationships) in the selected projection. */
  population: number;
  populationLabel: string;
  rows: QuestionRow[];
}

export const modelHealthDashboard: DashboardDefinition = {
  schemaVersion: 1, kind: 'dashboard', title: 'Architecture model health',
  widgets: [
    { id: 'k-missing', question: 'missing-definitions', renderer: 'kpi' },
    { id: 'k-orphans', question: 'orphans', renderer: 'kpi' },
    { id: 'k-noview', question: 'not-in-any-view', renderer: 'kpi' },
    { id: 'k-dupes', question: 'duplicate-labels', renderer: 'kpi' },
    { id: 'k-integrity', question: 'relationship-integrity', renderer: 'kpi' },
    { id: 'inventory', question: 'model-inventory', renderer: 'bar', title: 'Composition by type' },
    { id: 't-orphans', question: 'orphans', renderer: 'table', select: true },
    { id: 't-missing', question: 'missing-definitions', renderer: 'table', select: true },
    { id: 't-dupes', question: 'duplicate-labels', renderer: 'table', select: true }
  ]
};

const text = (v: unknown) => typeof v === 'string' ? v.trim() : '';
export function evaluateQuestion(id: QuestionId, data: GraphData): QuestionResult {
  const question = coreQuestions[id];
  const elements = data.nodes, population = elements.length;
  const base = { question, status: 'answered' as const, population, populationLabel: 'elements' };
  const row = (n: GraphData['nodes'][number]): QuestionRow => ({ iri: n.iri, label: n.label || n.iri, type: n.type });
  switch (id) {
    case 'model-inventory': {
      const counts = new Map<string, number>();
      for (const n of elements) counts.set(n.type || 'Untyped', (counts.get(n.type || 'Untyped') ?? 0) + 1);
      const rows = [...counts].sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0])).map(([type, value]) => ({ label: type, value }));
      return { ...base, count: population, rows };
    }
    case 'missing-definitions': {
      const rows = elements.filter(n => !text(n.description)).map(row);
      return { ...base, count: rows.length, rows };
    }
    case 'orphans': {
      const linked = new Set(data.edges.flatMap(e => [e.source, e.target]));
      const rows = elements.filter(n => !linked.has(n.iri)).map(row);
      return { ...base, count: rows.length, rows };
    }
    case 'not-in-any-view': {
      if (!data.views?.length) return { ...base, status: 'unavailable', reason: 'This projection carries no source views, so view membership is unknown, not zero.', count: 0, rows: [] };
      const shown = new Set(data.views.flatMap(v => v.nodeIris));
      const rows = elements.filter(n => !shown.has(n.iri)).map(row);
      return { ...base, count: rows.length, rows };
    }
    case 'duplicate-labels': {
      const groups = new Map<string, GraphData['nodes']>();
      for (const n of elements) {
        const key = `${n.type}\u0000${text(n.label).toLowerCase()}`;
        if (!text(n.label)) continue;
        groups.set(key, [...(groups.get(key) ?? []), n]);
      }
      const rows = [...groups.values()].filter(g => g.length > 1).flatMap(g => g.map(n => ({ ...row(n), detail: `${g.length} share this name` })));
      return { ...base, count: rows.length, rows };
    }
    case 'relationship-integrity': {
      const known = new Set(elements.map(n => n.iri));
      const rows = data.edges.filter(e => !known.has(e.source) || !known.has(e.target))
        .map(e => ({ iri: e.iri, label: e.label || e.iri, type: e.type, detail: !known.has(e.source) ? 'Source not loaded' : 'Target not loaded' }));
      return { ...base, population: data.edges.length, populationLabel: 'relationships', count: rows.length, rows };
    }
  }
}

export function parseDashboardDefinition(input: unknown): DashboardDefinition {
  if (!input || typeof input !== 'object' || Array.isArray(input)) throw new Error('Expected a dashboard definition object.');
  const d = input as Record<string, unknown>;
  if (Object.keys(d).some(k => !['schemaVersion', 'kind', 'title', 'widgets'].includes(k))) throw new Error('The dashboard contains unsupported fields.');
  if (d.schemaVersion !== 1 || d.kind !== 'dashboard') throw new Error('Unsupported dashboard kind or schema version.');
  if (typeof d.title !== 'string' || !d.title.trim() || d.title.length > 120) throw new Error('Title must contain 1–120 characters.');
  if (!Array.isArray(d.widgets) || !d.widgets.length || d.widgets.length > 24) throw new Error('A dashboard needs 1–24 widgets.');
  const ids = new Set<string>();
  const widgets = d.widgets.map((w): DashboardWidget => {
    if (!w || typeof w !== 'object' || Array.isArray(w)) throw new Error('Each widget must be an object.');
    const x = w as Record<string, unknown>;
    if (Object.keys(x).some(k => !['id', 'question', 'renderer', 'title', 'select'].includes(k))) throw new Error('A widget contains unsupported fields.');
    if (typeof x.id !== 'string' || !/^[\w-]{1,60}$/.test(x.id) || ids.has(x.id)) throw new Error('Widget ids must be unique word identifiers.');
    ids.add(x.id);
    if (typeof x.question !== 'string' || !(x.question in coreQuestions)) throw new Error(`Unknown question: ${String(x.question)}`);
    if (!['kpi', 'bar', 'table'].includes(String(x.renderer))) throw new Error('Unsupported widget renderer.');
    if (x.title !== undefined && (typeof x.title !== 'string' || x.title.length > 120)) throw new Error('Invalid widget title.');
    if (x.select !== undefined && typeof x.select !== 'boolean') throw new Error('Widget select must be true or false.');
    return { id: x.id, question: x.question as QuestionId, renderer: x.renderer as DashboardWidget['renderer'], ...(x.title ? { title: x.title as string } : {}), ...(x.select ? { select: true } : {}) };
  });
  return { schemaVersion: 1, kind: 'dashboard', title: d.title.trim(), widgets };
}
