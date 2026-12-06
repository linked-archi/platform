import type { CapabilityData, Dataset, Evidence, GraphData, ViewBundle, ViewDataSource } from '@linked.archi/view-contracts';
import { attachGraphDetails, parseGraphSnapshot, type GraphNode } from '@linked.archi/view-contracts';
import { record, array, string, unique, boolean } from './validate';
import { overviewReport } from './report';

export function fromPrototypeProjection(input: unknown, importId: string): GraphData {
  const projection = record(input, 'projection');
  if (projection.importId !== importId) throw new Error('The projection belongs to a different import.');
  const nodes = array(projection.nodes, 'nodes', 500).map(value => {
    const n = record(value, 'node');
    return { iri: string(n.id, 'node IRI'), label: string(n.label, 'node label', true) || string(n.id, 'node IRI'), type: string(n.type, 'node type', true), description: string(n.documentation, 'documentation', true) };
  });
  unique(nodes.map(n => n.iri), 'node');
  const nodeIds = new Set(nodes.map(n => n.iri));
  const edges = array(projection.edges, 'edges', 1500).map(value => {
    const e = record(value, 'edge');
    const iri = string(e.id, 'edge IRI'), label = string(e.label, 'edge label', true);
    const typeIri = string(e.type, 'edge type', true);
    const type = typeIri.split(/[\/#]/).pop() || 'Relationship';
    // The prototype substitutes identifiers for absent labels. Prefer the semantic
    // relationship type in that case; preserve authored labels and edge identity.
    const fallback = !label || label === e.sourceId || label === iri || label === iri.split(/[\/#]/).pop();
    const edge = { iri, source: string(e.source, 'edge source'), target: string(e.target, 'edge target'), label: fallback ? type : label, ...(typeIri ? { type: typeIri } : {}) };
    if (!nodeIds.has(edge.source) || !nodeIds.has(edge.target)) throw new Error('Projection contains a relationship with a missing endpoint.');
    return edge;
  });
  unique(edges.map(e => e.iri), 'edge');
  const evidence: Evidence = { datasetId: importId, revision: `import:${importId}`, synthetic: false, truncated: boolean(projection.truncated, 'truncated'), warnings: array(projection.warnings, 'warnings', 100).map(w => string(w, 'warning')) };
  return { nodes, edges, evidence };
}

export class PrototypeDataSource implements ViewDataSource {
  constructor(private readonly fetcher: typeof fetch = globalThis.fetch.bind(globalThis)) {}
  private async get(path: string, signal?: AbortSignal, maxBytes = 8 * 1024 * 1024): Promise<unknown> {
    const requestSignal = signal ? AbortSignal.any([signal, AbortSignal.timeout(15000)]) : AbortSignal.timeout(15000);
    const response = await this.fetcher(`/api/imports${path}`, { signal: requestSignal, headers: { Accept: 'application/json' }, credentials: 'same-origin', redirect: 'error' });
    if (!response.ok) { await response.body?.cancel(); throw new Error(`The local platform returned HTTP ${response.status}. Check that the import is ready and the API is available.`); }
    if (!response.headers.get('content-type')?.includes('application/json')) { await response.body?.cancel(); throw new Error('The platform did not return JSON. Check the local API proxy.'); }
    if (!response.body) throw new Error('The platform returned an empty response.');
    const reader = response.body.getReader(), decoder = new TextDecoder();
    let bytes = 0, text = '';
    try {
      for (;;) {
        const { value, done } = await reader.read();
        if (done) break;
        bytes += value.byteLength;
        if (bytes > maxBytes) throw new Error(`The platform response exceeds its ${maxBytes / 1024 / 1024} MiB size limit.`);
        text += decoder.decode(value, { stream: true });
      }
      return JSON.parse(text + decoder.decode());
    } finally { await reader.cancel(); reader.releaseLock(); }
  }
  async listDatasets(signal?: AbortSignal): Promise<Dataset[]> {
    const payload = record(await this.get('', signal), 'import list');
    const datasets = array(payload.imports, 'imports').map(value => {
      const job = record(value, 'import'), counts = record(job.counts, 'counts');
      const result: Record<string, number> = Object.create(null);
      for (const [key, value] of Object.entries(counts)) if (typeof value === 'number' && Number.isFinite(value) && value >= 0) result[key] = value;
      return { id: string(job.id, 'import ID'), label: string(job.filename, 'filename'), status: string(job.status, 'status'), counts: result };
    });
    unique(datasets.map(d => d.id), 'import');
    return datasets;
  }
  async search(id: string, query: string, signal?: AbortSignal): Promise<GraphNode[]> {
    this.checkId(id);
    const result = record(await this.get(`/${id}/search?q=${encodeURIComponent(query)}`, signal), 'search');
    if (result.importId !== id) throw new Error('Search belongs to a different import.');
    return array(result.nodes, 'search results', 25).map(value => {
      const n = record(value, 'search result');
      return { iri: string(n.id, 'IRI'), label: string(n.label, 'label'), type: string(n.type, 'type', true), description: string(n.documentation, 'description', true) };
    });
  }
  async neighbourhood(id: string, iri: string, depth: number, signal?: AbortSignal): Promise<GraphData> {
    this.checkId(id);
    return fromPrototypeProjection(await this.get(`/${id}/graph?root=${encodeURIComponent(iri)}&depth=${depth}`, signal), id);
  }
  private checkId(id: string) {
    if (!/^[a-zA-Z0-9_-]{1,128}$/.test(id)) throw new Error('Invalid import identifier.');
  }
  async load(id: string, signal?: AbortSignal): Promise<ViewBundle> {
    this.checkId(id);
    // The current prototype permits one projection at a time (HTTP 503 otherwise).
    const capRaw = await this.get(`/${id}/capabilities`, signal);
    const deadline = Date.now() + 125000;
    for (;;) {
      const state = record(await this.get(`/${id}/snapshot`, signal), 'snapshot status');
      if (state.importId !== id) throw new Error('Snapshot belongs to a different import.');
      if (state.status === 'ready') break;
      if (state.status === 'failed') throw new Error(string(state.message, 'snapshot error'));
      if (state.status !== 'pending') throw new Error('Unknown snapshot state.');
      if (Date.now() >= deadline) throw new Error('The snapshot is still being prepared. Refresh the dataset shortly.');
      await new Promise<void>((resolve, reject) => {
        signal?.throwIfAborted();
        const abort = () => { clearTimeout(timer); reject(signal?.reason); };
        const timer = setTimeout(() => { signal?.removeEventListener('abort', abort); resolve(); }, 1000);
        signal?.addEventListener('abort', abort, { once: true });
      });
    }
    const snapshot = parseGraphSnapshot(await this.get(`/${id}/graph.json`, signal, 64 * 1024 * 1024));
    if (snapshot.evidence.datasetId !== id || snapshot.evidence.revision !== `import:${id}` || snapshot.evidence.synthetic) throw new Error('Snapshot belongs to a different import revision.');
    const graph = attachGraphDetails(snapshot, await this.get(`/${id}/details.json`, signal, 64 * 1024 * 1024));
    const hierarchy = fromPrototypeProjection(capRaw, id);
    const capabilities: CapabilityData = {
      capabilities: hierarchy.nodes.map(n => ({ iri: n.iri, label: n.label, description: n.description, parentIds: [...new Set(hierarchy.edges.filter(e => e.target === n.iri).map(e => e.source))], values: {} })),
      overlays: [], evidence: hierarchy.evidence
    };
    return { capabilities, graph, report: overviewReport(capabilities, graph) };
  }
}
