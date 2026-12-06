export interface Evidence {
  datasetId: string;
  revision: string;
  synthetic: boolean;
  truncated: boolean;
  warnings: string[];
}
export interface Capability {
  iri: string;
  label: string;
  description: string;
  parentIds: string[];
  values: Record<string, number | string | string[]>;
}
export interface Overlay {
  id: string;
  label: string;
  kind: 'numeric' | 'categorical' | 'list';
  min?: number;
  max?: number;
  colors?: Record<string, string>;
}
export interface CapabilityData { capabilities: Capability[]; overlays: Overlay[]; evidence: Evidence }
export interface MapDefinition {
  schemaVersion: 1;
  kind: 'capability-map';
  title: string;
  layout: 'landscape' | 'treemap' | 'matrix';
  overlayId: string | null;
}
export interface GraphNode {
  iri: string; label: string; type: string; description: string;
  modelIri?: string; source?: string; layer?: string;
  facets?: Record<string, string[]>; measures?: Record<string, number>;
}
export interface GraphEdge { iri: string; source: string; target: string; label: string; type?: string; derived?: boolean }
export interface GraphBounds { x: number; y: number; width: number; height: number }
export interface GraphOccurrence extends GraphBounds { id: string; elementIri: string; parentId?: string }
export interface GraphConnection {
  id: string; relationshipIri: string; sourceId: string; targetId: string;
  bendpoints?: { x: number; y: number }[];
}
export interface GraphSourceView {
  iri: string; label: string; modelIri?: string; viewpoint?: string;
  nodeIris: string[]; edgeIris: string[];
  occurrences: GraphOccurrence[]; connections: GraphConnection[];
}
export interface GraphRelationshipType {
  iri: string; label: string;
  dependency: 'source-to-target' | 'target-to-source' | 'none';
  containment?: { whole: 'source' | 'target'; priority: number };
}
export interface GraphData {
  nodes: GraphNode[]; edges: GraphEdge[]; evidence: Evidence;
  views?: GraphSourceView[]; relationshipTypes?: GraphRelationshipType[];
  models?: { iri: string; label: string; source?: string }[];
  facets?: { id: string; label: string }[]; measures?: { id: string; label: string; unit?: string }[];
}
export interface GraphSnapshot extends GraphData { schemaVersion: 1; snapshotId: string }
export interface GraphDetails {
  schemaVersion: 1; snapshotId: string; nodeCount: number; edgeCount: number;
  nodes: { iri: string; description: string; attributes: Record<string, string[]> }[];
  edges: { iri: string; description: string; attributes: Record<string, string[]> }[];
}
export { parseGraphSnapshot, parseGraphDetails, attachGraphDetails } from './snapshot';
export { coreQuestions, evaluateQuestion, parseDashboardDefinition, modelHealthDashboard, type QuestionId, type QuestionInfo, type QuestionResult, type QuestionRow, type DashboardDefinition, type DashboardWidget, type Severity } from './dashboard';
export interface ReportSection { id: string; title: string; columns: string[]; rows: Record<string, string | number>[] }
export interface ReportData { title: string; sections: ReportSection[]; evidence: Evidence }
export interface Dataset { id: string; label: string; status: string; counts: Record<string, number> }
export interface ViewBundle { capabilities: CapabilityData; graph: GraphData; report: ReportData }
export interface ViewDataSource {
  listDatasets(signal?: AbortSignal): Promise<Dataset[]>;
  load(id: string, signal?: AbortSignal): Promise<ViewBundle>;
}

export function parseMapDefinition(input: unknown): MapDefinition {
  if (!input || typeof input !== 'object' || Array.isArray(input)) throw new Error('Expected a visualization definition object.');
  const d = input as Record<string, unknown>;
  const allowed = new Set(['schemaVersion', 'kind', 'title', 'layout', 'overlayId']);
  if (Object.keys(d).some(k => !allowed.has(k))) throw new Error('The definition contains unsupported fields.');
  if (d.schemaVersion !== 1 || d.kind !== 'capability-map') throw new Error('Unsupported definition kind or schema version.');
  if (typeof d.title !== 'string' || !d.title.trim() || d.title.length > 120) throw new Error('Title must contain 1–120 characters.');
  if (!['landscape', 'treemap', 'matrix'].includes(String(d.layout))) throw new Error('Unsupported map layout.');
  if (d.overlayId !== null && (typeof d.overlayId !== 'string' || d.overlayId.length > 120)) throw new Error('Invalid overlay identifier.');
  return { schemaVersion: 1, kind: 'capability-map', title: d.title.trim(), layout: d.layout as MapDefinition['layout'], overlayId: d.overlayId as string | null };
}

export function escapeHtml(value: unknown): string {
  return String(value ?? '').replace(/[&<>"']/g, char => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[char]!);
}
export function safeColor(value: string | undefined, fallback = '#e7ebef'): string {
  return value && /^#[0-9a-f]{6}$/i.test(value) ? value : fallback;
}
export function displayValue(value: Capability['values'][string] | undefined): string {
  return value === undefined ? 'No data' : Array.isArray(value) ? value.join(', ') || 'No data' : String(value);
}
export function overlayColor(capability: Capability, overlay?: Overlay): string {
  if (!overlay) return '#f4f8fb';
  const value = capability.values[overlay.id];
  if (value === undefined) return '#e7ebef';
  if (overlay.kind === 'numeric') {
    if (typeof value !== 'number' || !Number.isFinite(value)) return '#e7ebef';
    const min = overlay.min ?? 0, max = overlay.max ?? 1;
    const fraction = max > min ? Math.max(0, Math.min(1, (value - min) / (max - min))) : 0;
    return ['#edf5f3', '#d7ebe2', '#b9ddcd', '#93cbb6', '#76b99f'][Math.min(4, Math.floor(fraction * 5))];
  }
  if (overlay.kind === 'categorical') return safeColor(overlay.colors?.[String(value)]);
  return Array.isArray(value) && !value.length ? '#e7ebef' : '#e3edf7';
}
