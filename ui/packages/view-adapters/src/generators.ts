import type { Capability, CapabilityData, Evidence, Overlay, ReportData } from '@linked.archi/view-contracts';
import { record, array, string, unique, scalar } from './validate';

// Adapts declared query bindings; it does not execute SPARQL or open a repository.
function term(value: unknown, name: string, optional = false, iri = false): string {
  if (value === undefined || value === null || typeof value === 'string') return string(value, name, optional);
  const binding = record(value, name);
  if (iri && binding.type !== 'uri') throw new Error(`${name} must be an IRI binding.`);
  if (!['uri', 'literal', 'typed-literal'].includes(String(binding.type))) throw new Error(`Unsupported RDF term in ${name}.`);
  return string(binding.value, name, optional);
}
export function fromCapabilityBindings(input: unknown, evidence: Evidence, overlays: { definition: Overlay; rows: unknown }[] = []): CapabilityData {
  const capabilities = new Map<string, Capability>();
  for (const value of array(input, 'capability bindings')) {
    const row = record(value, 'capability binding'), iri = term(row.iri, 'iri', false, true), label = term(row.label, 'label');
    const description = term(row.description, 'description', true), parent = term(row.parentIri, 'parentIri', true, true);
    let cap = capabilities.get(iri);
    if (!cap) { cap = { iri, label, description, parentIds: [], values: Object.create(null) }; capabilities.set(iri, cap); }
    else if (cap.label !== label || (description && cap.description && cap.description !== description)) throw new Error('Conflicting labels or descriptions for one capability; select a language in the query.');
    if (!cap.description) cap.description = description;
    if (parent && !cap.parentIds.includes(parent)) cap.parentIds.push(parent);
  }
  unique(overlays.map(o => o.definition.id), 'overlay');
  const warnings = new Set(evidence.warnings);
  for (const { definition, rows } of overlays) {
    if (!definition.id || ['__proto__', 'constructor', 'prototype'].includes(definition.id)) throw new Error('Invalid overlay identifier.');
    for (const value of array(rows, 'overlay bindings')) {
      const row = record(value, 'overlay binding'), cap = capabilities.get(term(row.capabilityIri, 'capabilityIri', false, true));
      if (!cap) { warnings.add('Some overlay rows reference capabilities outside this projection.'); continue; }
      const raw = term(row.value, 'overlay value', true);
      if (raw === '') continue;
      if (definition.kind === 'list') cap.values[definition.id] = [...new Set([...(cap.values[definition.id] as string[] ?? []), raw])];
      else {
        const value = definition.kind === 'numeric' ? Number(raw) : raw;
        if (typeof value === 'number' && !Number.isFinite(value)) throw new Error('Numeric overlay contains a non-numeric value.');
        if (cap.values[definition.id] !== undefined && cap.values[definition.id] !== value) throw new Error('Scalar overlay has multiple conflicting values; aggregate them in the query.');
        cap.values[definition.id] = value;
      }
    }
  }
  return { capabilities: [...capabilities.values()], overlays: overlays.map(o => o.definition), evidence: { ...evidence, warnings: [...warnings] } };
}

// Accepts the generic la-generate RenderContext shape (meta, sections, data).
// Only scalar table sections are supported; templates and code are never evaluated.
export function fromDeliverableContext(input: unknown, evidence: Evidence): ReportData {
  const context = record(input, 'deliverable context'), meta = record(context.meta, 'meta'), data = record(context.data, 'data');
  const sections = array(context.sections, 'sections', 100).map(value => {
    const section = record(value, 'section'), id = string(section.resultKey, 'resultKey');
    if (!Object.hasOwn(data, id)) throw new Error(`Missing result section: ${id}`);
    if (typeof section.order !== 'number' || !Number.isFinite(section.order)) throw new Error('Invalid section order.');
    const rows = array(data[id], 'section rows').map(value => {
      const row = record(value, 'report row'), result: Record<string, string | number> = Object.create(null);
      for (const [key, value] of Object.entries(row)) result[key] = scalar(value, 'report cell');
      return result;
    });
    return { id, title: string(section.title, 'section title'), order: section.order, columns: [...new Set(rows.flatMap(row => Object.keys(row)))], rows };
  });
  unique(sections.map(s => s.id), 'section');
  return { title: string(meta.title ?? meta.label ?? 'Generated report', 'report title'), sections: sections.sort((a, b) => a.order - b.order).map(({ order: _, ...section }) => section), evidence };
}
