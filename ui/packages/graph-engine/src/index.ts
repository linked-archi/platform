import cytoscape, { type Core, type NodeSingular, type Layouts, type LayoutOptions } from 'cytoscape';
import fcose from 'cytoscape-fcose';
import { graphElements, nodePresentation, separateBoxes, type GraphProjection } from '@linked.archi/graph-core';
import { graphSvg, graphPng } from './export';
import type { Evidence } from '@linked.archi/view-contracts';
cytoscape.use(fcose);
export interface RendererOptions { layout: string; compact: boolean; selected: string; nodeLabels: string; relationshipLabels: boolean }
export interface RendererCallbacks { select?(iri: string): void; focus?(iri: string): void; zoom?(value: number): void; manual?(): void; error?(message: string): void }
export function createGraphRenderer(container: HTMLElement, callbacks: RendererCallbacks = {}) {
  let cy: Core, activeLayout: Layouts | undefined, resizeObserver: ResizeObserver | undefined;
  let projection: GraphProjection = { nodes: [], edges: [], matchingNodes: 0, matchingEdges: 0, limited: false, warnings: [], pathLength: null };
  const options: RendererOptions = { layout: 'fcose', compact: false, selected: '', nodeLabels: 'auto', relationshipLabels: true };
  const positions = new Map<string, { x: number; y: number }>();
function fit() {
  if (!cy?.nodes().length) return;
  cy.fit(cy.elements(), 45);
  if (cy.zoom() > 1) { cy.zoom(1); cy.center(); }
}
function zoomBy(factor: number) {
  if (!cy) return;
  cy.zoom({ level: Math.max(cy.minZoom(), Math.min(cy.maxZoom(), cy.zoom() * factor)), renderedPosition: { x: cy.width() / 2, y: cy.height() / 2 } });
}
function setZoomOne() {
  if (cy) cy.zoom({ level: 1, renderedPosition: { x: cy.width() / 2, y: cy.height() / 2 } });
}
function readable() {
  if (!cy?.nodes().length) return;
  fit();
  if (cy.zoom() < 0.85) {
    const selected = cy.nodes().filter(n => n.data('iri') === options.selected);
    const hub = selected.length ? selected : cy.nodes().sort((a, b) => b.degree(false) - a.degree(false))[0];
    cy.zoom(0.85); cy.center(hub);
  }
}
function applyLabels() {
  if (!cy) return;
  const ranked = cy.nodes().sort((a, b) => b.degree(false) - a.degree(false) || a.id().localeCompare(b.id()));
  const important = new Set(ranked.slice(0, 12).map(n => n.id()));
  cy.batch(() => {
    cy!.nodes().forEach(n => {
      const visible = options.nodeLabels === 'all' || (options.nodeLabels !== 'none' &&
        (!options.compact || cy!.zoom() >= 1.3 || important.has(n.id()) || n.selected() || n.hasClass('highlight') || n.hasClass('hovered')));
      n.toggleClass('labelled', visible);
    });
    cy!.edges().forEach(e => { e.toggleClass('labels-hidden', !options.relationshipLabels ||
      (cy!.edges().length > 35 && cy!.zoom() < 1.3 && !e.hasClass('highlight') && !e.hasClass('hovered'))); });
  });
  if (options.compact && options.nodeLabels === 'auto') {
    const overlap = (a: {x1:number;y1:number;x2:number;y2:number}, b: {x1:number;y1:number;x2:number;y2:number}) => a.x1 < b.x2 + 5 && a.x2 + 5 > b.x1 && a.y1 < b.y2 + 5 && a.y2 + 5 > b.y1;
    const bodies = cy.nodes(':childless').map(n => ({ id: n.id(), box: n.boundingBox({ includeLabels: false, includeOverlays: false }) }));
    const accepted: {x1:number;y1:number;x2:number;y2:number}[] = [];
    const priority = (n: NodeSingular) => n.selected() ? 4 : n.hasClass('hovered') ? 3 : n.hasClass('highlight') ? 2 : 1;
    const candidates = cy.nodes('.labelled').sort((a,b) => priority(b) - priority(a) || b.degree(false) - a.degree(false));
    candidates.forEach(n => {
      const box = n.boundingBox({ includeNodes: false, includeLabels: true, includeOverlays: false });
      const collides = bodies.some(b => b.id !== n.id() && overlap(box, b.box)) || accepted.some(b => overlap(box, b));
      if (collides && !n.selected() && !n.hasClass('hovered')) n.removeClass('labelled'); else accepted.push(box);
    });
  }
}
function separateSiblings() {
  // Children are arranged before their containers. Moving a compound parent moves
  // its subtree, so the outer pass never destroys spacing within a group.
  const parents: NodeSingular[] = []; cy.nodes(':parent').forEach(n => { parents.push(n); });
  parents.sort((a, b) => b.ancestors().length - a.ancestors().length);
  const groups = [...parents.map(n => n.children()), cy.nodes().filter(n => !n.parent().length)];
  for (const group of groups) {
    const boxes = group.map(n => ({ id: n.id(), ...n.position(), width: n.outerWidth(), height: n.outerHeight() }));
    const separated = separateBoxes(boxes, options.compact ? 18 : 28);
    cy.batch(() => { for (const b of separated) cy.getElementById(b.id).position({ x: b.x, y: b.y }); });
  }
}
function runLayout() {
  if (!cy?.nodes().length) return;
  activeLayout?.stop(); callbacks.error?.('');
  if (projection.nodes.some(n => n.bounds)) {
    const bounds = new Map(projection.nodes.map(n => [`n:${n.displayId ?? n.iri}`, n.bounds]));
    cy.nodes().forEach(n => { const b = bounds.get(n.id()); if (b && !n.isParent()) n.position({ x: b.x + b.width / 2, y: b.y + b.height / 2 }); });
    fit(); applyLabels(); return;
  }
  const common = { name: options.layout, animate: false, fit: false, padding: 35, nodeDimensionsIncludeLabels: !options.compact };
  const layoutOptions = options.layout === 'fcose'
    ? { ...common, name: 'fcose', quality: 'default', randomize: true, nodeRepulsion: () => 6500,
        idealEdgeLength: () => options.compact ? 65 : 100, edgeElasticity: () => 0.45, gravity: 0.25,
        numIter: 2500, tile: true, tilingPaddingVertical: 22, tilingPaddingHorizontal: 22 }
    : options.layout === 'breadthfirst'
      ? { ...common, name: 'breadthfirst', directed: true, spacingFactor: 1.2, avoidOverlap: true }
      : options.layout === 'concentric'
        ? { ...common, name: 'concentric', minNodeSpacing: options.compact ? 20 : 55, avoidOverlap: true }
        : { ...common, name: 'circle', spacingFactor: 1.1, avoidOverlap: true };
  try {
    activeLayout = cy.layout(layoutOptions as LayoutOptions);
    activeLayout.one('layoutstop', () => {
      separateSiblings();
      cy?.nodes().forEach(n => { positions.set(n.id(), { ...n.position() }); });
      fit(); applyLabels();
    });
    activeLayout.run();
  } catch (reason) { callbacks.error?.(reason instanceof Error ? reason.message : 'Graph layout failed.'); }
}
function syncSelection() {
  if (!cy) return;
  cy.batch(() => {
    cy!.elements().removeClass('dimmed highlight'); cy!.nodes().unselect();
    const node = options.selected ? cy!.nodes().filter(n => n.data('iri') === options.selected) : undefined;
    if (node?.length) { node.select(); node.closedNeighborhood().addClass('highlight'); cy!.elements().difference(node.closedNeighborhood()).addClass('dimmed'); }
  });
  applyLabels();
}

function rebuild() {
  if (!cy) return;
  activeLayout?.stop();
  cy.nodes().forEach(n => { positions.set(n.id(), { ...n.position() }); });
  const elements = graphElements(projection);
  const nodeById = new Map(projection.nodes.map(n => [`n:${n.displayId ?? n.iri}`, n]));
  const allPositioned = projection.nodes.every(n => positions.has(`n:${n.displayId ?? n.iri}`));
  const wasCompact = cy.nodes().first().hasClass('compact');
  cy.batch(() => {
    cy!.elements().remove(); cy!.add(elements);
    cy!.nodes().forEach((node, i) => {
      node.data(nodePresentation(nodeById.get(node.id())!, node.degree(false), options.compact));
      const bounds = nodeById.get(node.id())!.bounds;
      node.toggleClass('compact', options.compact && !bounds && !node.isParent());
      if (bounds) node.data({ width: bounds.width, height: bounds.height });
      node.position(positions.get(node.id()) ?? { x: (i % Math.ceil(Math.sqrt(projection.nodes.length * 1.5))) * 220, y: Math.floor(i / Math.ceil(Math.sqrt(projection.nodes.length * 1.5))) * 110 });
    });
    cy!.nodes().forEach((node, i) => { const b = nodeById.get(node.id())!.bounds; if (b && !node.isParent()) node.position({ x: b.x + b.width / 2, y: b.y + b.height / 2 }); });
    cy!.edges().toggleClass('labels-hidden', !options.relationshipLabels);
  });
  if (projection.nodes.some(n => n.bounds)) { fit(); applyLabels(); } else if (allPositioned && wasCompact === options.compact) { separateSiblings(); fit(); } else runLayout();
  syncSelection();
}

    cy = cytoscape({
      container: container, elements: [], layout: { name: 'preset' }, minZoom: 0.08, maxZoom: 3,
      selectionType: 'single', boxSelectionEnabled: false,
      style: [
        { selector: 'node', style: { shape: 'round-rectangle', width: 'data(width)', height: 'data(height)', 'background-color': 'data(fill)', 'border-color': 'data(border)', 'border-width': 1.5,
          label: '', 'font-family': 'system-ui,sans-serif', 'font-size': 12, 'font-weight': 500, color: '#101f2e', 'text-valign': 'center', 'text-wrap': 'wrap', 'text-max-width': '160px', 'min-zoomed-font-size': 7, 'overlay-opacity': 0 } },
        { selector: 'node.compact', style: { shape: 'ellipse', 'text-halign': 'right', 'text-margin-x': 7,
          'text-wrap': 'none', 'font-size': 11, 'text-outline-color': '#fff', 'text-outline-width': 2 } },
        { selector: 'node.labelled', style: { label: 'data(displayLabel)' } },
        { selector: 'edge', style: { width: 1.2, opacity: 0.65, 'min-zoomed-font-size': 7, 'line-color': '#8a9bae', 'target-arrow-color': '#8a9bae', 'target-arrow-shape': 'triangle', 'curve-style': 'bezier', 'control-point-step-size': 38,
          label: 'data(label)', 'font-size': 10, 'font-family': 'system-ui,sans-serif', color: '#475569', 'text-background-color': '#ffffff', 'text-background-opacity': 0.9, 'text-background-padding': '3px', 'text-rotation': 'autorotate', 'text-margin-y': -8, 'loop-direction': '-35deg', 'loop-sweep': '-65deg' } },
        // Loop control points must clear both sides of the wide entity cards.
        { selector: 'edge:loop', style: { 'loop-direction': '-90deg', 'loop-sweep': '-90deg', 'control-point-step-size': 110 } },
        { selector: 'node:parent', style: { shape: 'round-rectangle', 'background-opacity': 0.12, padding: '24px', 'text-valign': 'top', 'text-margin-y': 8, label: 'data(displayLabel)' } },
        { selector: 'node:selected', style: { 'border-color': '#d55342', 'border-width': 3, 'background-color': '#fff0e8', 'z-index': 10 } },
        { selector: '.dimmed', style: { opacity: 0.12, 'text-opacity': 0.12 } },
        { selector: 'edge.highlight, edge.hovered', style: { opacity: 1, width: 2, 'line-color': '#008a79', 'target-arrow-color': '#008a79' } },
        { selector: 'edge.labels-hidden', style: { label: '' } }
      ]
    });
    cy.on('tap', 'node', event => { callbacks.select?.(event.target.data('iri')); });
    cy.on('dbltap', 'node', event => callbacks.focus?.(event.target.data('iri')));
    cy.on('tap', event => { if (event.target === cy) callbacks.select?.(''); });
    cy.on('dragfree', 'node', event => { positions.set(event.target.id(), { ...event.target.position() }); callbacks.manual?.(); });
    cy.on('zoom', () => { if (cy) callbacks.zoom?.(cy.zoom()); applyLabels(); });
    cy.on('mouseover', 'node, edge', event => { event.target.addClass('hovered'); applyLabels(); });
    cy.on('mouseout', 'node, edge', event => { event.target.removeClass('hovered'); applyLabels(); });
    resizeObserver = new ResizeObserver(() => { if (!cy.destroyed()) { cy.resize(); fit(); cy.forceRender(); } }); resizeObserver.observe(container);

  return {
    get cy() { return cy; },
    update(data: GraphProjection, settings: Partial<RendererOptions> = {}) { projection = data; Object.assign(options, settings); rebuild(); },
    setLayout(layout: string) { options.layout = layout; runLayout(); },
    setSelection(iri: string) { options.selected = iri; syncSelection(); },
    setLabels(nodeLabels: string, relationshipLabels: boolean) { Object.assign(options, { nodeLabels, relationshipLabels }); applyLabels(); },
    reset() { positions.clear(); cy.elements().remove(); },
    fit, readable, zoomBy, setZoomOne, runLayout,
    exportSvg(evidence: Evidence) { return graphSvg(cy, evidence, options.relationshipLabels); },
    exportPng(evidence: Evidence) { return graphPng(cy, evidence); },
    destroy() { activeLayout?.stop(); resizeObserver?.disconnect(); cy.destroy(); }
  };
}
export type GraphRenderer = ReturnType<typeof createGraphRenderer>;
export { graphSvg, graphPng } from './export';
