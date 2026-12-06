<script setup lang="ts">
import { computed, defineAsyncComponent, onBeforeUnmount, ref, watch } from 'vue';
import { CapabilityMap } from '@linked.archi/capability-map';
import { DashboardView, ReportView, renderReportHtml, renderReportImage } from '@linked.archi/report-view';
import { PrototypeDataSource, SyntheticDataSource, SnapshotDataSource } from '@linked.archi/view-adapters';
import { displayValue, modelHealthDashboard, parseMapDefinition, type Dataset, type MapDefinition, type ViewBundle } from '@linked.archi/view-contracts';
import { catalogKey, parseSavedViews, type SavedView } from './catalog';
import ImportPanel from './ImportPanel.vue';

const GraphView = defineAsyncComponent(() => import('@linked.archi/graph-view').then(module => module.GraphView));
type Tab = 'workspace' | 'health' | 'capabilities' | 'graph' | 'reports' | 'catalog';
const tabs: { id: Tab; label: string; icon: string }[] = [
  { id: 'workspace', label: 'Workspace', icon: '◫' },
  { id: 'health', label: 'Model health', icon: '◔' },
  { id: 'capabilities', label: 'Capability maps', icon: '▦' },
  { id: 'graph', label: 'Relationship graph', icon: '⌘' },
  { id: 'reports', label: 'Reports', icon: '▤' },
  { id: 'catalog', label: 'Saved views', icon: '▱' }
];
const navigationKey = 'linked-archi.navigation-collapsed.v1';
const navigationCollapsed = ref(false);
try { navigationCollapsed.value = localStorage.getItem(navigationKey) === 'true'; } catch { /* Navigation works when browser storage is unavailable. */ }
function toggleNavigation() {
  navigationCollapsed.value = !navigationCollapsed.value;
  try { localStorage.setItem(navigationKey, String(navigationCollapsed.value)); } catch { /* Keep the preference for this session. */ }
}
const tab = ref<Tab>('workspace'), source = ref<'synthetic' | 'prototype' | 'snapshot'>('synthetic');
const datasetId = ref(''), datasets = ref<Dataset[]>([]), bundle = ref<ViewBundle | null>(null);
const listLoading = ref(false), loading = ref(false), error = ref(''), notice = ref(''), search = ref(''), selected = ref('');
const definition = ref<MapDefinition>({ schemaVersion: 1, kind: 'capability-map', title: 'Capability landscape', layout: 'landscape', overlayId: null });
const draft = ref(''), savedViews = ref<SavedView[]>([]);
const fileInput = ref<HTMLInputElement>(), viewRoot = ref<HTMLElement>();
const graphView = ref<{ exportSvg(): string; exportPng(): Promise<Blob> }>();
let listController: AbortController | undefined, loadController: AbortController | undefined;
let snapshotAdapter: SnapshotDataSource | undefined;
const snapshotInput = ref<HTMLInputElement>();
const prototype = new PrototypeDataSource();
const graphSearch = computed(() => { const id = datasetId.value; return source.value === 'prototype' ? (query: string, signal: AbortSignal) => prototype.search(id, query, signal) : undefined; });
const graphNeighbourhood = computed(() => { const id = datasetId.value; return source.value === 'prototype' ? (iri: string, depth: number, signal: AbortSignal) => prototype.neighbourhood(id, iri, depth, signal) : undefined; });
const sourceAdapter = () => source.value === 'snapshot' && snapshotAdapter ? snapshotAdapter : source.value === 'synthetic' ? new SyntheticDataSource() : new PrototypeDataSource();
async function importSnapshot(event: Event) {
  const input = event.target as HTMLInputElement;
  try {
    const files = [...(input.files ?? [])];
    if (!files.length) return;
    if (files.length > 2 || files.some(f => f.size > 64 * 1024 * 1024)) throw new Error('Choose graph.json and optional details.json, each up to 64 MiB.');
    const parsed = await Promise.all(files.map(async file => JSON.parse(await file.text())));
    const graph = parsed.find(p => Array.isArray(p.nodes) && p.evidence);
    const details = parsed.find(p => p.nodeCount !== undefined);
    if (!graph || (files.length === 2 && !details)) throw new Error('Choose one graph snapshot and, optionally, its matching details file.');
    const next = new SnapshotDataSource(graph, details);
    snapshotAdapter = next;
    if (source.value === 'snapshot') await refreshDatasets(); else source.value = 'snapshot';
    tab.value = 'graph';
  } catch (reason) { error.value = message(reason); }
  finally { input.value = ''; }
}
const currentDataset = computed(() => datasets.value.find(d => d.id === datasetId.value));
const selectedCapability = computed(() => bundle.value?.capabilities.capabilities.find(c => c.iri === selected.value));
const selectedNode = computed(() => bundle.value?.graph.nodes.find(c => c.iri === selected.value));
const detail = computed(() => selectedCapability.value ?? selectedNode.value);
const title = computed(() => ({ workspace: 'Your architecture workspace', health: modelHealthDashboard.title, capabilities: definition.value.title, graph: 'Explore relationships', reports: 'Architecture reports', catalog: 'Your saved views' })[tab.value]);
const evidence = computed(() => tab.value === 'capabilities' ? bundle.value?.capabilities.evidence : tab.value === 'reports' ? bundle.value?.report.evidence : bundle.value?.graph.evidence);
const canExportSvg = computed(() => !!bundle.value && (tab.value === 'graph' || (tab.value === 'capabilities' && definition.value.layout === 'treemap')));

async function refreshDatasets() {
  listController?.abort(); loadController?.abort();
  const controller = listController = new AbortController();
  datasetId.value = ''; datasets.value = []; bundle.value = null; selected.value = ''; error.value = ''; notice.value = ''; listLoading.value = true;
  try {
    const available = await sourceAdapter().listDatasets(controller.signal);
    if (controller.signal.aborted) return;
    datasets.value = available;
    datasetId.value = available.find(d => d.status === 'ready')?.id ?? '';
  } catch (reason) { if (!controller.signal.aborted) error.value = message(reason); }
  finally { if (!controller.signal.aborted) listLoading.value = false; }
}
async function loadDataset(id: string) {
  loadController?.abort(); const controller = loadController = new AbortController();
  bundle.value = null; selected.value = ''; search.value = ''; loading.value = !!id;
  if (!id) return;
  error.value = '';
  try {
    const result = await sourceAdapter().load(id, controller.signal);
    if (!controller.signal.aborted) bundle.value = result;
  } catch (reason) { if (!controller.signal.aborted) error.value = message(reason); }
  finally { if (!controller.signal.aborted) loading.value = false; }
}
/** Dashboard drill-through: keep the same IRI and open it in the relationship graph (VIS-05). */
function openInGraph(iri: string) { tab.value = 'graph'; search.value = ''; notice.value = ''; selected.value = iri; }
function message(reason: unknown) { return reason instanceof Error ? reason.message : 'The operation could not be completed.'; }
function navigate(next: Tab) { tab.value = next; search.value = ''; selected.value = ''; notice.value = ''; if (next === 'catalog') draft.value = JSON.stringify(definition.value, null, 2); }
function download(content: string | Blob, type: string, name: string) {
  const url = URL.createObjectURL(new Blob([content], { type }));
  const link = document.createElement('a'); link.href = url; link.download = name; link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}
function exportDefinition() { download(JSON.stringify(definition.value, null, 2) + '\n', 'application/json', 'capability-view.json'); notice.value = 'View definition exported. Dataset content is not included.'; }
function exportSvg() {
  if (tab.value === 'graph') {
    try { if (!graphView.value) throw new Error('The graph is still loading.'); download(graphView.value.exportSvg(), 'image/svg+xml', 'relationship-graph.svg'); }
    catch (reason) { notice.value = message(reason); }
    return;
  }
  const svg = viewRoot.value?.querySelector('svg');
  const run = evidence.value;
  if (!svg || !run) return;
  try {
    const image = renderReportImage(svg, {
      title: definition.value.title, evidence: run,
      captions: [`${run.datasetId} · Revision ${run.revision}`, ...run.warnings],
    });
    download(image.svg, 'image/svg+xml', `${tab.value}.svg`);
  } catch (reason) { notice.value = message(reason); }
}
async function exportGraphPng() {
  try { if (!graphView.value) throw new Error('The graph is still loading.'); download(await graphView.value.exportPng(), 'image/png', 'relationship-graph.png'); }
  catch (reason) { notice.value = message(reason); }
}
async function importDefinition(event: Event) {
  const input = event.target as HTMLInputElement, file = input.files?.[0];
  if (!file) return;
  try {
    if (file.size > 65536) throw new Error('A view definition must be smaller than 64 KiB.');
    definition.value = parseMapDefinition(JSON.parse(await file.text()));
    tab.value = 'capabilities'; notice.value = 'View imported. Save it to keep a local copy.';
  } catch (reason) { notice.value = message(reason); }
  finally { input.value = ''; }
}
function applyDraft() {
  try { definition.value = parseMapDefinition(JSON.parse(draft.value)); notice.value = 'Definition applied. Open Capability maps to view it.'; }
  catch (reason) { notice.value = message(reason); }
}
function saveView() {
  try {
    const clean = parseMapDefinition(definition.value);
    if (savedViews.value.length >= 100) throw new Error('The local catalog is full (100 views). Remove a view first.');
    const next = [...savedViews.value, { id: crypto.randomUUID(), definition: clean }];
    localStorage.setItem(catalogKey, JSON.stringify(next)); savedViews.value = next;
    notice.value = 'View saved in this browser. Dataset content and credentials are not stored.';
  } catch (reason) { notice.value = message(reason); }
}
function removeView(id: string) {
  try { const next = savedViews.value.filter(v => v.id !== id); localStorage.setItem(catalogKey, JSON.stringify(next)); savedViews.value = next; notice.value = 'Saved view removed.'; }
  catch (reason) { notice.value = message(reason); }
}
function openView(view: SavedView) { definition.value = { ...view.definition }; navigate('capabilities'); }
function openImport(id: string) { datasetId.value = id; navigate('graph'); }
watch(source, refreshDatasets, { immediate: true });
watch(datasetId, loadDataset);
onBeforeUnmount(() => { listController?.abort(); loadController?.abort(); });
try { savedViews.value = parseSavedViews(localStorage.getItem(catalogKey)); } catch (reason) { notice.value = message(reason); }
</script>

<template>
  <div class="app-shell" :class="{ 'navigation-collapsed': navigationCollapsed }">
    <aside class="sidebar">
      <div class="sidebar-heading">
      <a href="#" class="brand" aria-label="Linked.Archi workspace" @click.prevent="navigate('workspace')"><span class="brand-mark">l<span>·</span>a</span><span class="brand-name">linked<span class="brand-dot">.</span>archi<small>ARCHITECTURE WORKSPACE</small></span></a>
      <button class="navigation-toggle" :aria-label="navigationCollapsed ? 'Expand navigation' : 'Collapse navigation'" :title="navigationCollapsed ? 'Expand navigation' : 'Collapse navigation'" :aria-expanded="!navigationCollapsed" aria-controls="workspace-navigation" @click="toggleNavigation">
        <svg viewBox="0 0 20 20" width="18" height="18" aria-hidden="true"><rect x="2" y="3" width="16" height="14" rx="2"/><path d="M7 3v14"/><path :d="navigationCollapsed ? 'm11 7 3 3-3 3' : 'm14 7-3 3 3 3'"/></svg>
      </button></div>
      <div class="workspace-switch"><span class="workspace-avatar">LA</span><div>Local workspace<small>{{ source === 'synthetic' ? 'Example collection' : source === 'snapshot' ? 'Portable snapshot' : 'Platform imports' }}</small></div></div>
      <p class="nav-caption">EXPLORE</p>
      <nav id="workspace-navigation" aria-label="Workspace navigation"><button v-for="item in tabs" :key="item.id" :aria-label="item.label" :title="navigationCollapsed ? item.label : undefined" :class="{ active: tab === item.id }" :aria-current="tab === item.id ? 'page' : undefined" @click="navigate(item.id)"><span class="nav-icon" aria-hidden="true">{{ item.icon }}</span><span class="nav-label">{{ item.label }}</span><span v-if="item.id === 'catalog' && savedViews.length" class="nav-count">{{ savedViews.length }}</span></button></nav>
      <div class="sidebar-bottom"><span class="status-dot"></span> Vue workspace <span class="version">0.1</span><p>Connected ideas.<br>Clearer architecture.</p></div>
    </aside>
    <main>
      <header class="topbar"><div class="breadcrumb">Local workspace <span>/</span> {{ tabs.find(t => t.id === tab)?.label }}</div><div class="source-control"><span :class="['source-dot', { live: source === 'prototype' }]"></span><select v-model="source" aria-label="Data source"><option value="synthetic">Synthetic examples</option><option value="prototype">Local platform API</option><option v-if="snapshotAdapter" value="snapshot">Portable graph snapshot</option></select></div></header>
      <div class="page-content">
        <div class="page-heading"><div><p class="eyebrow">{{ tab === 'workspace' ? 'EXPLORE YOUR KNOWLEDGE' : 'ARCHITECTURE COLLECTION' }}</p><h1>{{ title }}</h1><p class="subtitle">{{ tab === 'workspace' ? 'From connected datasets to useful perspectives.' : tab === 'catalog' ? 'Reusable presentation definitions, saved in this browser.' : 'Explore the selected dataset. Every entity retains its source identity.' }}</p></div><div class="heading-actions"><template v-if="tab === 'workspace'"><button class="button" @click="snapshotInput?.click()">Open graph snapshot</button><button v-if="source === 'synthetic'" class="button primary" @click="source = 'prototype'">Import model</button><button class="button" :disabled="listLoading" @click="refreshDatasets">↻ Refresh datasets</button></template><template v-else-if="tab === 'capabilities' || tab === 'catalog'"><button class="button" @click="fileInput?.click()">Import view</button><button class="button" @click="exportDefinition">Export definition</button></template></div></div>
        <input v-if="tab === 'workspace'" ref="snapshotInput" type="file" accept=".json,application/json" multiple hidden aria-label="Open graph snapshot" @change="importSnapshot">
        <input ref="fileInput" type="file" accept=".json,application/json" hidden aria-label="Import view definition" @change="importDefinition">
        <div v-if="source === 'prototype'" class="info-banner">Local imports use server-side conversion and RDF4J storage. This prototype has no sign-in or tenant isolation.</div>
        <div v-if="notice" class="notice-banner" role="status">{{ notice }}<button aria-label="Dismiss message" @click="notice = ''">×</button></div>
        <div v-if="error" class="error-banner" role="alert">{{ error }} <button class="text-button" @click="refreshDatasets">Retry</button></div>

        <template v-if="tab === 'workspace'">
          <ImportPanel v-if="source === 'prototype'" @changed="refreshDatasets" @open="openImport" />
          <p v-else-if="source === 'snapshot'" class="fine-print">This snapshot is loaded in browser memory. Reloading the page clears it.</p>
          <p v-else class="fine-print">The synthetic example is generated in browser memory. Choose Import model to convert and store your own files in the local backend.</p>
          <div class="section-heading"><h2>Datasets <span class="count-pill">{{ datasets.length }}</span></h2><span>{{ source === 'synthetic' ? 'Synthetic content only' : source === 'snapshot' ? 'Portable graph snapshot' : 'Existing platform imports' }}</span></div>
          <p v-if="listLoading" class="empty-state" role="status">Loading datasets…</p>
          <div v-else-if="!datasets.length && !error" class="empty-state"><h3>No datasets yet</h3><p>{{ source === 'prototype' ? 'Upload a model above. It becomes available after conversion, validation and storage finish.' : 'No example datasets are available.' }}</p></div>
          <div v-else class="dataset-grid"><article v-for="dataset in datasets" :key="dataset.id" class="dataset-card" :class="{ selected: datasetId === dataset.id }"><div class="dataset-card-top"><span class="dataset-symbol">◈</span><span class="tag" :class="{ muted: dataset.status !== 'ready' }">{{ dataset.status }}</span></div><h3>{{ dataset.label }}</h3><p>{{ source === 'synthetic' ? 'A small, fictional architecture for exploring the workspace.' : source === 'snapshot' ? 'Portable graph loaded in this browser.' : 'Converted architecture model from the local platform.' }}</p><div class="dataset-stats"><span><strong>{{ dataset.counts.elements ?? '—' }}</strong> entities</span><span><strong>{{ dataset.counts.capabilities ?? '—' }}</strong> capabilities</span></div><footer><span>{{ source === 'synthetic' ? 'SYNTHETIC EXAMPLE' : source === 'snapshot' ? 'PORTABLE SNAPSHOT' : 'LOCAL IMPORT' }}</span><button :disabled="dataset.status !== 'ready'" class="text-button" @click="datasetId = dataset.id; navigate((dataset.counts.capabilities ?? 0) > 0 ? 'capabilities' : 'graph')">Explore dataset <span aria-hidden="true">↗</span></button></footer></article></div>
          <div class="section-heading views-heading"><h2>Choose a perspective</h2><span>Independent visualization modules</span></div>
          <div class="perspectives">
            <button class="perspective-card" :disabled="!bundle" @click="navigate('capabilities')"><div class="mini-map" aria-hidden="true"><i></i><i></i><i></i><i></i><i></i><i></i></div><h3>Capability maps <span>↗</span></h3><p>Understand hierarchy, compare overlays and explore shared capabilities.</p><span class="perspective-footer">Landscape · Treemap · Matrix</span></button>
            <button class="perspective-card" :disabled="!bundle" @click="navigate('graph')"><svg class="mini-graph" viewBox="0 0 200 80" aria-hidden="true"><path d="M30 40L100 20L165 45L100 65L30 40M100 20V65" fill="none" stroke="#a9bdb3"/><rect x="10" y="29" width="40" height="22" rx="4"/><rect x="80" y="9" width="40" height="22" rx="4"/><rect x="80" y="54" width="40" height="22" rx="4"/><rect x="145" y="34" width="40" height="22" rx="4"/></svg><h3>Relationship graph <span>↗</span></h3><p>Drag, filter and explore connections. Follow neighbourhoods and trace paths between entities.</p><span class="perspective-footer">Cytoscape · Neighbours · Paths</span></button>
            <button class="perspective-card" :disabled="!bundle" @click="navigate('reports')"><div class="mini-report" aria-hidden="true"><i></i><i></i><i></i><i></i></div><h3>Architecture reports <span>↗</span></h3><p>Read dataset summaries and inventories, then export a standalone report.</p><span class="perspective-footer">Section tables · HTML export</span></button>
          </div>
          <div class="workspace-note"><span>↳</span><p>Views are perspectives on a dataset. Save their presentation settings and reuse them with another compatible dataset.</p><button class="text-button" @click="navigate('catalog')">Open saved views →</button></div>
        </template>

        <template v-else-if="tab === 'catalog'">
          <div class="catalog-grid"><section class="panel"><div class="section-heading"><h2>Saved in this browser</h2><span>{{ savedViews.length }} views</span></div><p v-if="!savedViews.length" class="empty-state">Save a capability-map definition to start your collection.</p><article v-for="view in savedViews" :key="view.id" class="saved-view"><div><h3>{{ view.definition.title }}</h3><p>{{ view.definition.layout }} · {{ view.definition.overlayId ?? 'No overlay' }}</p></div><button class="text-button" @click="openView(view)">Open</button><button class="icon-button" :aria-label="`Remove ${view.definition.title}`" @click="removeView(view.id)">×</button></article><p class="fine-print">This local collection is the first editing slice. Shared catalogs, revisions and package imports are planned.</p></section><section class="panel definition-editor"><div class="section-heading"><h2>Edit current definition</h2></div><label for="definition-json">Capability map · schema version 1</label><textarea id="definition-json" v-model="draft" spellcheck="false" rows="13"></textarea><div class="editor-actions"><button class="button" @click="applyDraft">Apply definition</button><button class="button primary" @click="saveView">Save applied view</button></div></section></div>
        </template>

        <template v-else>
          <div class="view-controls"><label>Dataset<select aria-label="Dataset" v-model="datasetId" :disabled="listLoading"><option v-if="!datasetId" value="">Select a ready dataset</option><option v-for="dataset in datasets" :key="dataset.id" :value="dataset.id" :disabled="dataset.status !== 'ready'">{{ dataset.label }}</option></select></label><label v-if="tab === 'capabilities'" class="search-control">Search<input aria-label="Search" v-model="search" type="search" placeholder="Find an entity…"></label><template v-if="tab === 'capabilities'"><label>Layout<select aria-label="Layout" v-model="definition.layout"><option value="landscape">Landscape</option><option value="treemap">Treemap</option><option value="matrix">Matrix</option></select></label><label>Overlay<select aria-label="Overlay" v-model="definition.overlayId"><option :value="null">No overlay</option><option v-for="overlay in bundle?.capabilities.overlays ?? []" :key="overlay.id" :value="overlay.id">{{ overlay.label }}</option></select></label></template></div>
          <div v-if="loading || listLoading" class="empty-state" role="status">{{ source === 'prototype' ? 'Loading the dataset and preparing its graph snapshot…' : 'Loading dataset…' }}</div>
          <div v-else-if="!bundle && !error" class="empty-state">Select a ready dataset to open this view.</div>
          <template v-else-if="bundle">
            <div class="view-meta"><span><span class="status-dot"></span>{{ evidence?.synthetic ? 'Synthetic example' : currentDataset?.label }} <span class="meta-divider">/</span> {{ evidence?.revision }}<strong v-if="evidence?.truncated"> · Partial projection</strong></span><div><button v-if="tab === 'capabilities'" class="text-button" @click="saveView">Save view</button><button v-if="canExportSvg" class="text-button" @click="exportSvg">Export SVG ↗</button><button v-if="tab === 'graph'" class="text-button" @click="exportGraphPng">Export PNG ↗</button><button v-if="tab === 'reports'" class="text-button" @click="download(renderReportHtml(bundle.report), 'text/html', 'architecture-report.html')">Export HTML ↗</button></div></div>
            <p v-for="warning in evidence?.warnings" :key="warning" class="info-banner">{{ warning }}</p>
            <div class="explore-grid" :class="{ 'with-detail': detail && tab !== 'reports' }"><section ref="viewRoot" class="view-canvas"><CapabilityMap v-if="tab === 'capabilities'" :data="bundle.capabilities" :definition="definition" :search="search" :selected="selected" @select="selected = $event" /><GraphView ref="graphView" v-else-if="tab === 'graph'" :data="bundle.graph" :search-entities="graphSearch" :load-neighbourhood="graphNeighbourhood" :search="search" :selected="selected" @select="selected = $event" /><DashboardView v-else-if="tab === 'health'" :data="bundle.graph" :definition="modelHealthDashboard" :selected="selected" @select="openInGraph" /><ReportView v-else :data="bundle.report" /></section><aside v-if="detail && tab !== 'reports'" class="detail-panel"><div class="detail-heading"><span class="eyebrow">ENTITY DETAILS</span><button class="icon-button" aria-label="Close entity details" @click="selected = ''">×</button></div><h2>{{ detail.label }}</h2><p>{{ detail.description || 'No description provided.' }}</p><h3>Source IRI</h3><code>{{ detail.iri }}</code><template v-if="selectedCapability"><h3>Parent capabilities</h3><p>{{ selectedCapability.parentIds.length ? selectedCapability.parentIds.map(id => bundle!.capabilities.capabilities.find(c => c.iri === id)?.label ?? id).join(', ') : 'Root capability' }}</p><template v-for="overlay in bundle.capabilities.overlays" :key="overlay.id"><h3>{{ overlay.label }}</h3><p>{{ displayValue(selectedCapability.values[overlay.id]) }}</p></template></template><template v-else-if="selectedNode"><h3>Type</h3><p>{{ selectedNode.type }}</p></template></aside></div>
          </template>
        </template>
        <footer class="page-footer"><span>linked.archi <span class="meta-divider">/</span> Architecture, connected.</span><span>{{ source === 'synthetic' ? 'Example data · browser memory' : 'Local API · persistent imports' }}</span></footer>
      </div>
    </main>
  </div>
</template>
