import { attachGraphDetails, parseGraphDetails, parseGraphSnapshot, type GraphDetails } from '@linked.archi/view-contracts';
import { projectGraph, shortType } from '@linked.archi/graph-core';
import { createGraphRenderer } from '@linked.archi/graph-engine';
import './style.css';
const el = <T extends HTMLElement = HTMLElement>(id: string) => document.getElementById(id) as T;
const value = (id: string) => el<HTMLSelectElement>(id).value;
const checked = (id: string) => el<HTMLInputElement>(id).checked;
function options(id: string, entries: [string, string][]) {
  const select = el<HTMLSelectElement>(id); while (select.options.length > 1) select.remove(1);
  for (const [key, label] of entries) select.add(new Option(label, key));
}
async function readJson(path: string, optional = false) {
  const response = await fetch(new URL(path, location.href), { cache: 'no-cache', credentials: 'same-origin' });
  if (optional && response.status === 404) return undefined;
  if (!response.ok) throw new Error(`${path}: HTTP ${response.status}`);
  const reader = response.body?.getReader(); if (!reader) throw new Error(`${path}: no response body`);
  const chunks: Uint8Array[] = []; let size = 0;
  try {
    while (true) { const next = await reader.read(); if (next.done) break; size += next.value.length;
      if (size > 64 * 1024 * 1024) throw new Error(`${path}: exceeds 64 MiB`); chunks.push(next.value); }
  } finally { await reader.cancel(); }
  return JSON.parse(await new Blob(chunks as BlobPart[]).text());
}
function message(reason: unknown) { return reason instanceof Error ? reason.message : 'Unable to display graph.'; }
async function start() {
  let graph = parseGraphSnapshot(await readJson('graph.json')), details: GraphDetails | undefined, selected = '';
  const collapsed = new Set<string>();
  const renderer = createGraphRenderer(el('canvas'), { select: select, focus: iri => { el<HTMLSelectElement>('focus').value = iri; select(iri); render(); }, error: text => { el('error').textContent = text; } });
  function select(iri: string) {
    selected = iri; renderer.setSelection(iri);
    const node = graph.nodes.find(n => n.iri === iri);
    el('selection').textContent = node?.label ?? 'Select an entity'; el('description').textContent = node?.description ?? ''; el('iri').textContent = iri;
    el<HTMLButtonElement>('collapse').disabled = !iri || !checked('nest');
    el('collapse').textContent = collapsed.has(iri) ? 'Expand selected group' : 'Collapse selected group';
    el('attributes').replaceChildren();
    for (const [predicate, values] of Object.entries(details?.nodes.find(n => n.iri === iri)?.attributes ?? {})) {
      const dt = document.createElement('dt'), dd = document.createElement('dd'); dt.textContent = shortType(predicate); dd.textContent = values.join(', '); el('attributes').append(dt, dd);
    }
  }
  function projection() {
    return projectGraph(graph, { search: value('search'), viewId: value('view'), diagram: value('layout') === 'original', nest: checked('nest'), collapsed: [...collapsed],
      nodeType: value('type'), relationshipType: value('relationship'), modelIri: value('model'), rankBy: value('rank'),
      facet: value('facet') && value('facet-value') ? { id: value('facet'), value: value('facet-value') } : undefined,
      focusIri: value('focus'), mode: value('mode') as 'neighbourhood' | 'dependencies' | 'impact', depth: Number(value('depth')), maxNodes: Number(value('limit')) });
  }
  function render() {
    const p = projection(); renderer.update(p, { layout: value('layout'), selected, compact: p.nodes.length > 40 });
    el('status').textContent = `${graph.evidence.synthetic ? 'Synthetic example' : graph.evidence.datasetId} · ${p.nodes.length} displayed ${p.nodes.some(n => n.displayId) ? 'occurrences' : 'entities'} · ${p.edges.length} ${p.nodes.some(n => n.displayId) ? 'connections' : 'relationships'}${graph.evidence.truncated || p.limited ? ' · Partial projection' : ''}. ${[...graph.evidence.warnings, ...p.warnings].join(' ')}`;
    select(selected);
  }
  options('view', (graph.views ?? []).map(v => [v.iri, v.label]));
  options('type', [...new Set(graph.nodes.map(n => n.type))].sort().map(t => [t, shortType(t)]));
  options('relationship', [...new Set(graph.edges.map(e => e.type || e.label))].sort().map(t => [t, shortType(t)]));
  options('model', (graph.models ?? []).map(m => [m.iri, m.label]));
  options('facet', (graph.facets ?? []).map(f => [f.id, f.label]));
  options('rank', (graph.measures ?? []).map(m => [m.id, m.label]));
  options('focus', graph.nodes.map(n => [n.iri, n.label]));
  el('facet').addEventListener('change', () => options('facet-value', [...new Set(graph.nodes.flatMap(n => n.facets?.[value('facet')] ?? []))].sort().map(v => [v, v])));
  el('controls').addEventListener('change', render); el('search').addEventListener('input', render);
  el('collapse').onclick = () => { if (collapsed.has(selected)) collapsed.delete(selected); else collapsed.add(selected); render(); };
  el('expand').onclick = () => { collapsed.clear(); render(); };
  el('fit').onclick = () => renderer.fit();
  el('filters').onclick = () => { const hidden = el('controls').hidden = !el('controls').hidden; el('filters').textContent = hidden ? 'Show filters' : 'Hide filters'; el('filters').setAttribute('aria-expanded', String(!hidden)); };
  el('fullscreen').onclick = async () => { try { if (document.fullscreenElement) await document.exitFullscreen(); else await document.documentElement.requestFullscreen(); } catch { el('error').textContent = 'Browser full screen is unavailable. Hide filters to enlarge the view.'; } };
  document.addEventListener('fullscreenchange', () => { el('fullscreen').textContent = document.fullscreenElement ? 'Exit full screen' : 'Full screen'; });
  el('canvas').onkeydown = event => { if (event.key === 'Home') renderer.fit(); else if (event.key === '+') renderer.zoomBy(1.25); else if (event.key === '-') renderer.zoomBy(0.8); else return; event.preventDefault(); };
  el('svg').onclick = () => {
    const p = projection(), evidence = { ...graph.evidence, truncated: graph.evidence.truncated || p.limited || new Set(p.nodes.map(n => n.iri)).size < graph.nodes.length || new Set(p.edges.map(e => e.iri)).size < graph.edges.length, warnings: [...graph.evidence.warnings, ...p.warnings] };
    try { const url = URL.createObjectURL(new Blob([renderer.exportSvg(evidence)], { type: 'image/svg+xml' })); const a = document.createElement('a'); a.href = url; a.download = 'architecture-graph.svg'; a.click(); setTimeout(() => URL.revokeObjectURL(url), 1000); }
    catch (reason) { el('error').textContent = message(reason); }
  };
  window.addEventListener('pagehide', () => renderer.destroy(), { once: true });
  render();
  // Optional details are loaded only after the structural graph is usable.
  try { const payload = await readJson('details.json', true); if (payload !== undefined) { details = parseGraphDetails(payload, graph); graph = attachGraphDetails(graph, payload); select(selected); } }
  catch (reason) { el('error').textContent = `Details were not loaded: ${message(reason)}`; }
}
void start().catch(reason => { el('status').textContent = ''; el('error').textContent = message(reason); });
