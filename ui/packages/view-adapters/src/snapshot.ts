import { attachGraphDetails, parseGraphSnapshot, type GraphSnapshot, type ViewDataSource, type CapabilityData } from '@linked.archi/view-contracts';
import { overviewReport } from './report';

/** A portable snapshot is browser memory only; loading it never writes to a platform. */
export class SnapshotDataSource implements ViewDataSource {
  readonly graph: GraphSnapshot;
  constructor(graph: unknown, details?: unknown) {
    const parsed = parseGraphSnapshot(graph);
    this.graph = details === undefined ? parsed : attachGraphDetails(parsed, details);
  }
  async listDatasets(signal?: AbortSignal) {
    signal?.throwIfAborted();
    return [{ id: this.graph.evidence.datasetId, label: this.graph.evidence.datasetId, status: 'ready', counts: { elements: this.graph.nodes.length, relationships: this.graph.edges.length } }];
  }
  async load(id: string, signal?: AbortSignal) {
    signal?.throwIfAborted();
    if (id !== this.graph.evidence.datasetId) throw new Error('Unknown snapshot dataset.');
    const capabilities: CapabilityData = { capabilities: [], overlays: [], evidence: { ...this.graph.evidence, warnings: [...this.graph.evidence.warnings, 'This snapshot supplies a relationship graph. Capability mappings are not inferred.'] } };
    return { graph: this.graph, capabilities, report: overviewReport(capabilities, this.graph) };
  }
}
