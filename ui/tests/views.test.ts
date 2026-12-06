import { describe, expect, it } from 'vitest';
import { buildForest, filterForest } from '../packages/capability-map/src/hierarchy';
import { renderReportHtml } from '../packages/report-view/src/export';
import { parseMapDefinition, displayValue, overlayColor, type Capability, type Evidence } from '@linked.archi/view-contracts';
import { parseSavedViews } from '../apps/portal/src/catalog';
const evidence: Evidence = { datasetId: 'example', revision: 'v1', synthetic: true, truncated: false, warnings: [] };
const cap = (iri: string, parentIds: string[] = []): Capability => ({ iri, label: iri, description: '', parentIds, values: {} });
describe('capability identity and hierarchy', () => {
  it('displays shared entities in both branches with separate occurrence keys', () => {
    const forest = buildForest([cap('a'), cap('b'), cap('c', ['a', 'b'])]);
    const children = forest.roots.map(r => r.children[0]);
    expect(children.map(c => c.capability.iri)).toEqual(['c', 'c']);
    expect(children[0].key).not.toEqual(children[1].key);
    expect(forest.warnings.join()).toContain('Shared');
  });
  it('keeps cycles and missing parents visible without infinite expansion', () => {
    const forest = buildForest([cap('a', ['b']), cap('b', ['a']), cap('orphan', ['missing'])]);
    expect(forest.roots.map(r => r.capability.iri)).toEqual(['orphan', 'a']);
    expect(forest.roots[1].children[0].children[0].cycle).toBe(true);
    expect(forest.warnings.join()).toMatch(/missing.*cycle/);
  });
  it('bounds expanding shared hierarchies and preserves ancestors during search', () => {
    const forest = buildForest([cap('root'), cap('branch', ['root']), cap('leaf', ['branch'])]);
    expect(filterForest(forest.roots, 'leaf')[0].children[0].children[0].capability.iri).toBe('leaf');
    expect(buildForest([cap('a'), cap('b', ['a'])], 1).warnings.join()).toContain('limit');
    expect(() => buildForest([cap('a'), cap('a')])).toThrow('unique');
  });
  it('distinguishes zero from missing values and ignores unsafe colors', () => {
    const capability = cap('a'); capability.values.score = 0;
    expect(displayValue(0)).toBe('0'); expect(displayValue(undefined)).toBe('No data');
    expect(overlayColor(capability, { id: 'score', label: 'Score', kind: 'numeric', min: 0, max: 5 })).not.toBe(overlayColor(capability, { id: 'missing', label: 'Missing', kind: 'numeric' }));
    capability.values.category = 'x';
    expect(overlayColor(capability, { id: 'category', label: 'Category', kind: 'categorical', colors: { x: 'url(https://example.org)' } })).toBe('#e7ebef');
  });
});
describe('definition portability and output safety', () => {
  const definition = { schemaVersion: 1, kind: 'capability-map', title: 'Example', layout: 'matrix', overlayId: null };
  it('round-trips definitions and rejects scripts, bindings and unknown versions', () => {
    expect(parseMapDefinition(JSON.parse(JSON.stringify(definition)))).toEqual(definition);
    for (const extra of [{ script: 'alert(1)' }, { endpoint: 'https://example.org' }, { schemaVersion: 2 }]) expect(() => parseMapDefinition({ ...definition, ...extra })).toThrow();
    expect(parseSavedViews(JSON.stringify([{ id: 'v1', definition }]))).toHaveLength(1);
    expect(() => parseSavedViews(JSON.stringify([{ id: 'a', definition }, { id: 'a', definition }]))).toThrow('Duplicate');
  });
  it('escapes all report content and retains partial-result evidence', () => {
    const html = renderReportHtml({ title: '<script>alert(1)</script>', evidence: { ...evidence, truncated: true, warnings: ['<img src=x onerror=alert(1)>'] }, sections: [{ id: 'one', title: '<unsafe>', columns: ['<column>'], rows: [{ '<column>': '<svg onload=alert(1)>' }] }] });
    expect(html).not.toContain('<script>'); expect(html).not.toContain('<img'); expect(html).not.toContain('<svg');
    expect(html).toContain('&lt;svg'); expect(html).toContain('Partial projection'); expect(html).toContain("default-src 'none'");
  });
});
