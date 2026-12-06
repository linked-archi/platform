<script setup lang="ts">
import EntitySearch from './EntitySearch.vue';
import { computed, nextTick, onBeforeUnmount, onMounted, ref, useId, watch } from 'vue';
import { createGraphRenderer, type GraphRenderer } from '@linked.archi/graph-engine';
import { nodeColour, shortType } from '@linked.archi/graph-core';
import type { GraphData } from '@linked.archi/view-contracts';
import { projectGraph, type Direction } from '@linked.archi/graph-core';


const props = defineProps<{ data: GraphData; search?: string; selected?: string; searchEntities?: (query: string, signal: AbortSignal) => Promise<GraphData['nodes']>; loadNeighbourhood?: (iri: string, depth: number, signal: AbortSignal) => Promise<GraphData> }>();
const emit = defineEmits<{ select: [iri: string] }>();
const container = ref<HTMLElement>(), moduleRoot = ref<HTMLElement>(), fullscreenTrigger = ref<HTMLElement>();
const filtersOpen = ref(true), filterText = ref(''), entitySearch = ref<{ focus(): void }>();
let normalFiltersOpen = true;
let nativeFullscreen = false, previousOverflow: string | undefined, previousFocus: HTMLElement | null = null;
function fullscreenChanged() {
  if (document.fullscreenElement === moduleRoot.value) nativeFullscreen = true;
  else if (nativeFullscreen) { nativeFullscreen = false; expanded.value = false; }
  requestAnimationFrame(() => { cy?.resize(); fit(); cy?.forceRender(); });
}
function enterFullscreen() {
  previousFocus = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  normalFiltersOpen = filtersOpen.value; filtersOpen.value = false; expanded.value = true;
  // A viewport-filling fallback also works when native fullscreen is unavailable.
  void moduleRoot.value?.requestFullscreen?.({ navigationUI: 'hide' }).catch(() => {});
}
function exitFullscreen() {
  expanded.value = false;
  if (document.fullscreenElement === moduleRoot.value) void document.exitFullscreen().catch(() => {});
}
function expandedKeys(event: KeyboardEvent) {
  if (!expanded.value) return;
  if (event.key === 'Escape' && (event.target as HTMLElement)?.getAttribute('aria-expanded') === 'true' && (event.target as HTMLElement)?.getAttribute('role') === 'combobox') return;
  if (event.key === 'Escape') { event.preventDefault(); event.stopPropagation(); exitFullscreen(); return; }
  if (event.key !== 'Tab') return;
  const targets = [...(moduleRoot.value?.querySelectorAll<HTMLElement>('button,select,input,summary,[tabindex="0"]') ?? [])]
    .filter(el => el.getClientRects().length && !el.hasAttribute('disabled'));
  const first = targets[0], last = targets.at(-1);
  if (event.shiftKey && document.activeElement === first) { event.preventDefault(); last?.focus(); }
  else if (!event.shiftKey && document.activeElement === last) { event.preventDefault(); first?.focus(); }
}
const layoutName = ref('fcose'), nodeType = ref(''), relationshipType = ref('');
const viewQuery = ref(''), sourceViewListId = useId();
const catalogViews = computed(() => (props.data.views ?? []).filter(v => `${v.label} ${v.iri} ${v.viewpoint ?? ''}`.toLowerCase().includes(viewQuery.value.trim().toLowerCase())));
const viewId = ref(''), nest = ref(false), collapsed = ref<string[]>([]), mode = ref<'neighbourhood' | 'dependencies' | 'impact'>('neighbourhood');
const modelIri = ref(''), facetId = ref(''), facetValue = ref(''), rankBy = ref('');
const facetValues = computed(() => [...new Set(props.data.nodes.flatMap(n => n.facets?.[facetId.value] ?? []))].sort());
function toggleGroup() { if (props.selected) collapsed.value = collapsed.value.includes(props.selected) ? collapsed.value.filter(id => id !== props.selected) : [...collapsed.value, props.selected]; }
const direction = ref<Direction>('both'), depth = ref(1), focusIri = ref(''), pathTarget = ref('');
const showLabels = ref(true), zoom = ref(1), manualLayout = ref(false), error = ref('');
let renderer: GraphRenderer | undefined;
let cy: GraphRenderer['cy'] | undefined;
const display = ref('auto'), labelMode = ref('auto'), maxNodes = ref(100), hideIsolated = ref(false), expanded = ref(false);
const compact = computed(() => display.value === 'compact' || (display.value === 'auto' && projection.value.nodes.length > 40));
const types = computed(() => [...new Set(props.data.nodes.map(n => n.type))].sort());
const relationships = computed(() => [...new Set(props.data.edges.map(e => e.type || e.label))].sort());
const legend = computed(() => [...new Map(projection.value.nodes.map(n => { const c = nodeColour(n.type); return [c.name, c]; })).values()]);
const remoteGraph = ref<GraphData>(), neighbourhoodLoading = ref(false), neighbourhoodError = ref('');
let neighbourhoodRequest: AbortController | undefined;
const projectionData = computed(() => remoteGraph.value && mode.value === 'neighbourhood' && focusIri.value && !viewId.value && !pathTarget.value
  ? { ...props.data, nodes: remoteGraph.value.nodes, edges: remoteGraph.value.edges, evidence: remoteGraph.value.evidence } : props.data);
watch([focusIri, depth, mode, viewId, pathTarget, () => props.data, () => props.loadNeighbourhood], async () => {
  neighbourhoodRequest?.abort(); remoteGraph.value = undefined; neighbourhoodError.value = ''; neighbourhoodLoading.value = false;
  if (!props.loadNeighbourhood || !focusIri.value || mode.value !== 'neighbourhood' || viewId.value || pathTarget.value) return;
  const controller = neighbourhoodRequest = new AbortController(); neighbourhoodLoading.value = true;
  try { const graph = await props.loadNeighbourhood(focusIri.value, depth.value, controller.signal); if (!controller.signal.aborted) remoteGraph.value = graph; }
  catch (reason) { if (!controller.signal.aborted) neighbourhoodError.value = reason instanceof Error ? reason.message : 'Neighbourhood unavailable.'; }
  finally { if (!controller.signal.aborted) neighbourhoodLoading.value = false; }
});
const projection = computed(() => projectGraph(projectionData.value, {
  viewId: viewId.value, diagram: layoutName.value === 'original', nest: nest.value, collapsed: collapsed.value, mode: mode.value,
  modelIri: modelIri.value, facet: facetId.value && facetValue.value ? { id: facetId.value, value: facetValue.value } : undefined, rankBy: rankBy.value,
  search: props.search || filterText.value, nodeType: nodeType.value, relationshipType: relationshipType.value,
  focusIri: focusIri.value, depth: depth.value, direction: direction.value, pathTarget: pathTarget.value, maxNodes: maxNodes.value, hideIsolated: hideIsolated.value
}));
const occurrenceView = computed(() => projection.value.nodes.some(n => n.displayId));
const uniqueEntityCount = computed(() => new Set(projection.value.nodes.map(n => n.iri)).size);
const selectedNode = computed(() => props.data.nodes.find(n => n.iri === props.selected));
const focusLabel = computed(() => props.data.nodes.find(n => n.iri === focusIri.value)?.label);
const selectedEdges = computed(() => projection.value.edges.filter(e => e.source === props.selected || e.target === props.selected));
const exportEvidence = computed(() => ({
  ...projectionData.value.evidence,
  truncated: projectionData.value.evidence.truncated || projection.value.limited
    || uniqueEntityCount.value < props.data.nodes.length || new Set(projection.value.edges.map(e => e.iri)).size < props.data.edges.length,
  warnings: [...projectionData.value.evidence.warnings, ...projection.value.warnings,
    `Displayed view: ${projection.value.nodes.length} entities, ${projection.value.edges.length} relationships; layout ${layoutName.value}; direction ${direction.value}.`]
}));

function fit() { renderer?.fit(); }
function zoomBy(factor: number) { renderer?.zoomBy(factor); }
function setZoomOne() { renderer?.setZoomOne(); }
function readable() { renderer?.readable(); }
function applyLabels() { renderer?.setLabels(labelMode.value, showLabels.value); }
function runLayout() { manualLayout.value = false; renderer?.setLayout(layoutName.value); }
function syncSelection() { renderer?.setSelection(props.selected ?? ''); }
async function select(iri: string, center = false) {
  emit('select', iri);
  if (center) {
    await nextTick();
    requestAnimationFrame(() => {
      if (!cy || cy.destroyed()) return;
      const node = cy.nodes().filter(n => n.data('iri') === iri);
      if (node.length) { cy.resize(); cy.zoom(Math.max(cy.zoom(), 0.85)); cy.center(node); }
    });
  }
}
function focusSelected() { if (props.selected) { focusIri.value = props.selected; pathTarget.value = ''; } }
function overview() { focusIri.value = ''; pathTarget.value = ''; mode.value = 'neighbourhood'; }
function choosePath(iri: string) { if (props.selected) { pathTarget.value = iri; focusIri.value = props.selected; } }
function liveEntitySearch() {
  // The toolbar searches the dataset; remove the previous focus/context so the
  // canvas and the displayed entity list show matches while the user types.
  overview(); nodeType.value = ''; relationshipType.value = ''; modelIri.value = ''; hideIsolated.value = false; collapsed.value = [];
  viewId.value = ''; facetId.value = ''; facetValue.value = ''; emit('select', '');
  if (layoutName.value === 'original') layoutName.value = 'fcose';
}
function searchFocus(iri: string) {
  // Search spans the dataset or the host-provided import index. Explicitly choosing a result resets filters
  // so its neighbourhood is visible even when the old context excluded it.
  nodeType.value = ''; relationshipType.value = ''; filterText.value = ''; modelIri.value = ''; viewId.value = ''; facetId.value = ''; facetValue.value = '';
  if (layoutName.value === 'original') layoutName.value = 'fcose';
  mode.value = 'neighbourhood'; focusIri.value = iri; pathTarget.value = ''; void select(iri, true);
}
function searchShortcut(event: KeyboardEvent) {
  if (event.key === '/' && !(event.target as HTMLElement).closest('input,textarea,select,[contenteditable=true]')) { event.preventDefault(); entitySearch.value?.focus(); }
}
function rebuild() {
  renderer?.update(projection.value, { layout: layoutName.value, compact: compact.value, selected: props.selected ?? '', nodeLabels: labelMode.value, relationshipLabels: showLabels.value });
}
function keydown(event: KeyboardEvent) {
  if (!cy) return;
  const shift: Record<string, { x: number; y: number }> = { ArrowLeft: { x: 40, y: 0 }, ArrowRight: { x: -40, y: 0 }, ArrowUp: { x: 0, y: 40 }, ArrowDown: { x: 0, y: -40 } };
  if (shift[event.key]) { cy.panBy(shift[event.key]); event.preventDefault(); }
  else if (event.key === '+' || event.key === '=') { zoomBy(1.25); event.preventDefault(); }
  else if (event.key === '-') { zoomBy(0.8); event.preventDefault(); }
  else if (event.key === 'Home') { fit(); event.preventDefault(); }
  else if (event.key === 'Escape') emit('select', '');
}
function exportSvg() { if (!renderer) throw new Error('The graph is still loading.'); return renderer.exportSvg(exportEvidence.value); }
function exportPng() { if (!renderer) throw new Error('The graph is still loading.'); return renderer.exportPng(exportEvidence.value); }
defineExpose({ exportSvg, exportPng });

watch([projection, display], rebuild);
watch(layoutName, runLayout);
watch(viewId, () => { if (viewId.value) { overview(); emit('select', ''); } layoutName.value = props.data.views?.find(v => v.iri === viewId.value)?.occurrences.length ? 'original' : 'fcose'; });
watch(facetId, () => { facetValue.value = ''; });
watch(() => props.selected, syncSelection);
watch([showLabels, labelMode], applyLabels);
watch(filtersOpen, async () => {
  await nextTick();
  requestAnimationFrame(() => { cy?.resize(); fit(); cy?.forceRender(); });
});
watch(expanded, async value => {
  if (value) { previousOverflow = document.body.style.overflow; document.body.style.overflow = 'hidden'; }
  else if (previousOverflow !== undefined) { document.body.style.overflow = previousOverflow; previousOverflow = undefined; filtersOpen.value = normalFiltersOpen; }
  await nextTick(); cy?.resize(); fit();
  if (value) moduleRoot.value?.querySelector<HTMLElement>('.fullscreen-header button')?.focus();
  else (previousFocus?.isConnected ? previousFocus : fullscreenTrigger.value)?.focus();
});
watch(() => props.data, () => {
  renderer?.reset(); overview(); viewQuery.value = ''; filterText.value = ''; viewId.value = ''; nest.value = false; collapsed.value = []; modelIri.value = ''; facetId.value = ''; facetValue.value = ''; rankBy.value = ''; if (layoutName.value === 'original') layoutName.value = 'fcose'; nodeType.value = ''; relationshipType.value = ''; manualLayout.value = false;
}, { flush: 'sync' });
onMounted(() => {
  if (window.matchMedia('(max-width:760px)').matches) filtersOpen.value = false;
  document.addEventListener('fullscreenchange', fullscreenChanged);
  try {
    renderer = createGraphRenderer(container.value!, {
      select: iri => emit('select', iri),
      focus: iri => { emit('select', iri); focusIri.value = iri; pathTarget.value = ''; },
      zoom: value => { zoom.value = value; }, manual: () => { manualLayout.value = true; }, error: message => { error.value = message; }
    });
    cy = renderer.cy;
    rebuild();
  } catch (reason) { error.value = reason instanceof Error ? reason.message : 'Graph renderer could not start.'; }
});
onBeforeUnmount(() => {
  neighbourhoodRequest?.abort();
  document.removeEventListener('fullscreenchange', fullscreenChanged);
  if (previousOverflow !== undefined) document.body.style.overflow = previousOverflow;
  if (document.fullscreenElement === moduleRoot.value) void document.exitFullscreen().catch(() => {});
  renderer?.destroy(); renderer = undefined; cy = undefined; });
</script>

<template>
  <section ref="moduleRoot" class="graph-module" :class="{ 'is-expanded': expanded, 'filters-open': filtersOpen }" :role="expanded ? 'dialog' : undefined" :aria-modal="expanded ? true : undefined" aria-label="Relationship explorer" @keydown.capture="expandedKeys" @keydown="searchShortcut">
    <header class="fullscreen-header">
      <button :aria-expanded="filtersOpen" aria-controls="graph-controls" @click="filtersOpen = !filtersOpen">{{ filtersOpen ? 'Hide filters' : 'Show filters' }}</button>
      <EntitySearch ref="entitySearch" v-model="filterText" class="top-search" :nodes="data.nodes" :search-entities="searchEntities" label="Find an entity" placeholder="Search name, type or IRI   /" @search="liveEntitySearch" @choose="searchFocus" />
      <button @click="overview">Overview</button><button @click="fit">Fit graph</button><button @click="runLayout">Re-layout</button>
      <button v-if="!expanded" ref="fullscreenTrigger" @click="enterFullscreen">Full screen</button><button v-else @click="exitFullscreen">Exit full screen</button>
    </header>
    <aside v-show="filtersOpen" id="graph-controls" class="graph-controls" aria-label="Graph filters and controls">
      <details class="control-group" open><summary>Context</summary><div class="control-body">
        <div class="graph-context">
          <span v-if="focusIri"><strong>{{ pathTarget ? 'Path from' : mode === 'dependencies' ? 'Dependencies of' : mode === 'impact' ? 'Impact of' : 'Neighbourhood of' }} {{ focusLabel }}</strong><button @click="overview">Back to overview</button></span>
          <span v-else>Overview <small>Search above to explore an entity and its connections.</small></span>
          <label v-if="focusIri">Explore<select v-model="mode" aria-label="Exploration mode"><option value="neighbourhood">Neighbours</option><option value="dependencies">Dependencies</option><option value="impact">Impact</option></select></label>
          <label v-if="mode === 'neighbourhood'">Direction<select v-model="direction" aria-label="Traversal direction"><option value="both">Both directions</option><option value="outgoing">Outgoing</option><option value="incoming">Incoming</option></select></label>
          <label v-if="focusIri && !pathTarget && mode === 'neighbourhood'">Hops<select v-model.number="depth" aria-label="Neighbourhood depth"><option :value="1">1 hop</option><option :value="2">2 hops</option><option :value="3">3 hops</option></select></label>
        </div>
      <template v-if="data.views?.length">
        <label>Find a source view<input v-model="viewQuery" type="search" :aria-controls="sourceViewListId" aria-label="Find a source view" placeholder="Name, viewpoint or IRI…"></label>
        <label>Source view<select :id="sourceViewListId" v-model="viewId" class="source-view-list" :size="6" aria-label="Source view" :aria-describedby="sourceViewListId + '-count'"><option value="">All source views</option><option v-for="view in catalogViews" :key="view.iri" :value="view.iri" :title="view.label">{{ view.label }} · {{ view.nodeIris.length }} entities</option></select></label>
        <small :id="sourceViewListId + '-count'" aria-live="polite">{{ catalogViews.length }} of {{ data.views.length }} source views</small>
        <small v-if="!catalogViews.length">No source views match your search.</small>
        <small v-if="viewId">Viewing: {{ data.views.find(v => v.iri === viewId)?.label }}</small>
      </template>
      <label v-if="data.models?.length">Model<select v-model="modelIri" aria-label="Model filter"><option value="">All models</option><option v-for="model in data.models" :key="model.iri" :value="model.iri">{{ model.label }}</option></select></label>
      <label v-if="data.facets?.length">Facet<select v-model="facetId" aria-label="Facet"><option value="">No facet filter</option><option v-for="facet in data.facets" :key="facet.id" :value="facet.id">{{ facet.label }}</option></select></label>
      <label v-if="facetId">Value<select v-model="facetValue" aria-label="Facet value"><option value="">All values</option><option v-for="value in facetValues" :key="value">{{ value }}</option></select></label>
      <label v-if="data.measures?.length">Rank by<select v-model="rankBy" aria-label="Rank by"><option value="">Connections</option><option v-for="measure in data.measures" :key="measure.id" :value="measure.id">{{ measure.label }}</option></select></label>
      </div></details>
      <details class="control-group" open><summary>Filters</summary><div class="control-body">
        <label>Filter displayed entities<input v-model="filterText" type="search" aria-label="Filter displayed entities" placeholder="Keep only matching names…"></label>
      <label>Entity type<select v-model="nodeType" aria-label="Entity type"><option value="">All types</option><option v-for="type in types" :key="type" :value="type">{{ shortType(type) }}</option></select></label>
      <label>Relationship<select v-model="relationshipType" aria-label="Relationship type"><option value="">All relationships</option><option v-for="type in relationships" :key="type" :value="type">{{ shortType(type) }}</option></select></label>
      </div></details>
      <details class="control-group" open><summary>Display and nesting</summary><div class="control-body">
      <label>Graph layout<select v-model="layoutName" aria-label="Graph layout"><option v-if="data.views?.find(v => v.iri === viewId)?.occurrences.length" value="original">Source diagram positions</option><option value="fcose">Network · fCoSE</option><option value="breadthfirst">Directed hierarchy</option><option value="concentric">Concentric</option><option value="circle">Circle</option></select></label>
      <label>Display<select v-model="display" aria-label="Graph display"><option value="auto">Automatic</option><option value="compact">Compact network</option><option value="cards">Labelled cards</option></select></label>
      <label>Show up to<select v-model.number="maxNodes" aria-label="Graph entity limit"><option :value="50">50 entities</option><option :value="100">100 entities</option><option :value="250">250 entities</option><option :value="500">500 entities</option></select></label>
      <label>Entity labels<select v-model="labelMode" aria-label="Entity labels"><option value="auto">Automatic</option><option value="all">All</option><option value="none">None</option></select></label>
      <label class="labels-toggle"><input v-model="hideIsolated" type="checkbox"> Connected only</label>
      <label class="labels-toggle"><input v-model="showLabels" type="checkbox"> Relationship labels</label>
        <label class="labels-toggle"><input v-model="nest" type="checkbox" :disabled="layoutName === 'original'"> Nest containers</label>
        <button v-if="nest && collapsed.length" @click="collapsed = []">Expand all groups</button><button @click="readable">Readable zoom</button>
      </div></details>
      <details v-if="selectedNode" class="control-group" open><summary>Selection</summary><div class="control-body graph-selection">
        <strong>{{ selectedNode.label }}</strong>
        <button @click="mode = 'neighbourhood'; focusSelected()">Explore neighbours</button><button v-if="nest" @click="toggleGroup">{{ collapsed.includes(selected!) ? 'Expand selected group' : 'Collapse selected group' }}</button>
        <EntitySearch :nodes="data.nodes.filter(n => n.iri !== selected)" label="Shortest path destination" @choose="choosePath" />
        <button aria-label="Clear graph selection" @click="emit('select', '')">Clear</button><p>{{ selectedNode.description || 'No description provided.' }}</p>
      </div></details>
    </aside>
    <div class="graph-frame">
      <div ref="container" class="cytoscape-canvas" role="img" aria-label="Interactive relationship graph. Use the entity list to select nodes with a keyboard." tabindex="0" @keydown="keydown"></div>
      <div v-if="!projection.nodes.length" class="graph-empty">No entities match this view. Clear filters or return to the overview.</div>
      <div class="graph-zoom"><button aria-label="Zoom out" @click="zoomBy(0.8)">−</button><button aria-label="Reset zoom" @click="setZoomOne">{{ Math.round(zoom * 100) }}%</button><button aria-label="Zoom in" @click="zoomBy(1.25)">+</button></div>
      <span class="graph-engine">Cytoscape.js <span>· {{ manualLayout ? 'Layout adjusted' : 'Interactive network' }}</span></span>
    </div>
    <div class="graph-footer">
      <span v-if="neighbourhoodLoading" role="status">Loading import neighbourhood…</span><span v-if="neighbourhoodError" role="alert">{{ neighbourhoodError }} Showing snapshot results.</span>
      <span aria-live="polite" class="graph-counts">{{ projection.nodes.length }} {{ occurrenceView ? 'occurrences' : 'entities' }} · {{ projection.edges.length }} {{ occurrenceView ? 'connections' : 'relationships' }}<span v-if="projectionData.evidence.truncated || projection.limited"> · Partial view</span><span v-if="nodeType || relationshipType || search || filterText || viewId || modelIri || facetValue"> · Filters active</span></span>
      <span class="graph-legend"><span v-for="item in legend" :key="item.name"><i :style="{ background: item.fill, borderColor: item.line }"></i>{{ item.name }}</span></span>
      <details v-if="projectionData.evidence.truncated || projection.warnings.length || error || projection.pathLength !== null" class="scope-details"><summary><span class="graph-scope">{{ uniqueEntityCount }} of {{ data.nodes.length }} loaded entities</span> · View scope and messages</summary>
        <p v-if="projectionData.evidence.truncated" class="graph-warning">{{ remoteGraph ? 'This neighbourhood response is limited. Search still spans the selected import; reduce the hop count for a smaller context.' : 'This snapshot is a partial element projection. Traversal is limited to its contents.' }}</p>
        <p v-for="warning in projection.warnings" :key="warning" class="graph-warning">{{ warning }}</p>
        </details><p v-if="projection.pathLength !== null" class="graph-note">Shortest path: {{ projection.pathLength }} relationship{{ projection.pathLength === 1 ? '' : 's' }}. Arrows retain the original relationship direction.</p>
      <p v-if="error" class="graph-warning" role="alert">{{ error }}</p>
    </div>
    <div v-show="!expanded" class="graph-additional">
    <details class="entity-list"><summary>Entity list · {{ projection.nodes.length }} displayed <span>Keyboard navigation and details</span></summary><div class="entity-buttons"><button v-for="node in projection.nodes" :key="node.displayId ?? node.iri" :aria-pressed="node.iri === selected" @click="select(node.iri, true)">{{ node.label }}<small>{{ shortType(node.type) }}</small></button></div></details>
    <details v-if="selectedNode" class="entity-list"><summary>Relationships of {{ selectedNode.label }} · {{ selectedEdges.length }} displayed</summary><ul><li v-for="edge in selectedEdges" :key="edge.displayId ?? edge.iri"><span>{{ data.nodes.find(n => n.iri === edge.source)?.label }}</span> <strong>— {{ edge.label }} →</strong> <span>{{ data.nodes.find(n => n.iri === edge.target)?.label }}</span></li></ul></details>
    <p class="graph-note">{{ searchEntities ? 'Search spans the selected import; focused neighbourhoods are fetched from the platform.' : 'Exploration uses the loaded dataset projection.' }} Moving nodes changes this presentation only. Use the entity list for keyboard selection; on the canvas, arrow keys pan, +/− zoom and Home fits.</p>
    </div>
  </section>
</template>

<style scoped>
.source-view-list{min-height:150px;padding:4px!important;background-image:none!important}.source-view-list option{padding:7px 6px;white-space:normal;border-radius:4px}.source-view-list option:checked{background:#e6f7f3;color:#1b2c3d}

.graph-module{--graph-ink:var(--la-ink,#1b2c3d);--graph-muted:var(--la-muted,#52677b);--graph-line:var(--la-line,#e2e8f0);color:var(--graph-ink);display:grid;grid-template-columns:minmax(0,1fr);grid-template-rows:auto 680px auto auto;position:relative;border:1px solid var(--graph-line);border-radius:10px;overflow:hidden;background:#fff}
.graph-module.filters-open{grid-template-columns:265px minmax(0,1fr)}
.fullscreen-header{display:flex;align-items:center;gap:8px;padding:12px;border-bottom:1px solid var(--graph-line);grid-column:1/-1;grid-row:1;min-width:0;background:#f5f7fb;z-index:12}.top-search{width:auto;flex:1;max-width:480px;min-width:160px}.fullscreen-header>button{white-space:nowrap;flex-shrink:0}
.graph-controls{grid-column:1;grid-row:2;overflow:auto;min-height:0;border-right:1px solid var(--graph-line);background:#fff;padding:0 14px}
.control-group{border-bottom:1px solid var(--graph-line);padding:14px 0}.control-group>summary{font-size:12px;font-weight:650;cursor:pointer}.control-body{display:grid;gap:12px;padding-top:14px;min-width:0}label{display:grid;gap:5px;font-size:11px;color:var(--graph-muted)}select,button,input{font:inherit;border:1px solid var(--graph-line);border-radius:6px;background:#fff;color:var(--graph-ink);padding:8px;font-size:12px;min-height:34px;max-width:100%;box-sizing:border-box}select,input[type=search]{width:100%;min-width:0}button{cursor:pointer}button:hover{background:#e6f7f3;border-color:#80cfc2}:focus-visible{outline:2px solid #008a79;outline-offset:2px}.labels-toggle{display:flex;align-items:center;gap:7px}.labels-toggle input{accent-color:#008a79;min-height:0}.graph-context{display:grid;gap:12px;font-size:12px}.graph-context strong{overflow-wrap:anywhere}.graph-context small{display:block;line-height:1.5;margin-top:6px;color:var(--graph-muted)}.graph-context button{margin-top:8px;display:block}.graph-selection{font-size:12px;overflow-wrap:anywhere}
.graph-frame{grid-column:1;grid-row:2;position:relative;min-height:0;min-width:0;background-color:#fcfdff;background-image:radial-gradient(#d9e4ed 1px,transparent 1px);background-size:20px 20px;overflow:hidden}.filters-open .graph-frame{grid-column:2}.cytoscape-canvas{height:100%;width:100%;min-width:0;position:relative}.graph-empty{position:absolute;top:45%;left:10%;right:10%;text-align:center;font-size:13px;color:var(--graph-muted);pointer-events:none}.graph-zoom{position:absolute;right:12px;bottom:12px;display:flex;box-shadow:0 2px 10px #101f2e12;border-radius:6px;overflow:hidden}.graph-zoom button{border-radius:0;min-width:34px}.graph-engine{position:absolute;left:12px;bottom:20px;background:#ffffffdf;color:#147285;font-size:10px;padding:5px;border-radius:3px;pointer-events:none}.graph-engine span{color:var(--graph-muted)}
.graph-footer{grid-column:1/-1;grid-row:3;display:flex;align-items:center;justify-content:space-between;gap:8px;flex-wrap:wrap;padding:10px 12px;border-top:1px solid var(--graph-line);color:var(--graph-muted);font-size:11px;max-height:150px;overflow:auto}.graph-legend{display:flex;gap:10px;flex-wrap:wrap}.graph-legend>span{display:flex;align-items:center;gap:5px}.graph-legend i{width:10px;height:10px;border:1px solid;border-radius:3px}.scope-details{width:100%}.scope-details summary{cursor:pointer}.graph-warning{font-size:12px;padding:8px;background:#fff5de;color:#795715}.graph-note{font-size:11px;line-height:1.7;color:var(--graph-muted);margin:0}
.graph-additional{grid-column:1/-1;grid-row:4;padding:0 12px 12px}.entity-list{border-top:1px solid var(--graph-line);padding:12px 0;font-size:12px}.entity-list summary{cursor:pointer;color:#155060}.entity-list summary span{font-size:10px;color:var(--graph-muted);margin-left:10px}.entity-buttons{display:grid;grid-template-columns:repeat(auto-fill,minmax(170px,1fr));gap:8px;padding-top:12px}.entity-buttons button{text-align:left;overflow-wrap:anywhere;font-size:12px}.entity-buttons button[aria-pressed=true]{border-color:#d55342;background:#fff1ed}.entity-buttons small{display:block;color:var(--graph-muted);font-size:10px;margin-top:4px}.entity-list li{padding:6px 0;font-size:11px;line-height:1.6}.entity-list strong{font-weight:500;color:#155060}
.graph-module.is-expanded{position:fixed;inset:0;z-index:1000;width:100%;height:100dvh;max-width:none;max-height:none;border:0;border-radius:0;grid-template-rows:auto minmax(0,1fr) auto}.is-expanded .graph-footer{max-height:100px}.is-expanded .fullscreen-header{padding:8px 12px}
@media(max-width:1000px){.fullscreen-header{flex-wrap:wrap}.top-search{order:-1;flex-basis:100%;max-width:none}}
@media(max-width:760px){.graph-module{grid-template-rows:auto 540px auto auto}.graph-module.filters-open{grid-template-columns:minmax(0,1fr)}.filters-open .graph-frame{grid-column:1}.graph-controls{position:relative;z-index:10;width:min(265px,85vw);box-shadow:5px 0 16px #101f2e25}.fullscreen-header{padding:8px;gap:6px}.fullscreen-header>button{font-size:11px;padding:6px;min-height:32px}.graph-engine span,.graph-legend{display:none}.is-expanded .fullscreen-header .top-search{order:0;flex-basis:auto;min-width:120px}.is-expanded .graph-footer{max-height:70px}}
</style>
