import assert from 'node:assert/strict';
import { mkdir } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';
const root = fileURLToPath(new URL('..', import.meta.url));
const port = 5185, origin = `http://127.0.0.1:${port}`;
const server = spawn(process.execPath, ['node_modules/vite/bin/vite.js', '--config', 'apps/portal/vite.config.ts', '--port', String(port)], { cwd: root,
  env: { ...process.env, LINKED_ARCHI_VITE_CACHE_DIR: `${root}/node_modules/.vite-browser-test` }, stdio: ['ignore', 'pipe', 'pipe'] });
let serverLog = ''; server.stdout.on('data', value => { serverLog += value; }); server.stderr.on('data', value => { serverLog += value; });
let browser, page;
async function downloadedBytes(download) { const stream = await download.createReadStream(); const chunks = []; for await (const chunk of stream) chunks.push(chunk); return Buffer.concat(chunks); }
async function downloaded(download) { return (await downloadedBytes(download)).toString('utf8'); }
async function paintedGraph() {
  // Canvas painting is asynchronous even after DOM layout and graph data settle.
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  await page.waitForFunction(() => {
    const el = document.querySelector('.cytoscape-canvas'), cy = el?._cyreg?.cy;
    if (!cy?.nodes().length) return false;
    return cy.nodes().some(n => {
      const point = n.renderedPosition();
      if (point.x < 0 || point.y < 0 || point.x >= cy.width() || point.y >= cy.height()) return false;
      return [...el.querySelectorAll('canvas')].some(canvas => {
        const context = canvas.getContext('2d'), box = canvas.getBoundingClientRect();
        return box.width && box.height && context?.getImageData(Math.floor(point.x * canvas.width / box.width), Math.floor(point.y * canvas.height / box.height), 1, 1).data[3] > 0;
      });
    });
  });
}
try {
  let started = false;
  for (let i = 0; i < 100; i++) {
    if (server.exitCode !== null) throw new Error(serverLog);
    try { if ((await fetch(origin)).ok) { started = true; break; } } catch {}
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  assert(started, 'Vite did not start');
  const systemChrome = '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
  const executablePath = process.env.BROWSER_EXECUTABLE ?? (existsSync(systemChrome) ? systemChrome : undefined);
  browser = await chromium.launch({ headless: true, executablePath });
  const context = await browser.newContext({ viewport: { width: 1440, height: 1100 }, acceptDownloads: true });
  page = await context.newPage();
  const errors = [], apiRequests = [];
  page.on('pageerror', error => errors.push(error.message));
  let apiMode = 'normal';
  const projection = { importId: 'example', nodes: [{ id: 'urn:example:parent', label: 'Fixture parent', type: 'Capability', documentation: 'Synthetic HTTP fixture.' }, { id: 'urn:example:child', label: 'Fixture child', type: 'Capability' }], edges: [{ id: 'urn:example:edge', source: 'urn:example:parent', target: 'urn:example:child', label: 'Composition' }], truncated: true, warnings: ['Synthetic partial-projection warning.'] };
  const hostileLabel = '<script>alert(1)</script> & "quoted"';
  const graphProjection = { ...projection, nodes: projection.nodes.map((n, i) => i ? { ...n, label: hostileLabel } : n), edges: [...projection.edges,
    { id: 'urn:example:parallel', source: 'urn:example:parent', target: 'urn:example:child', label: 'Parallel & "quoted"' },
    { id: 'urn:example:loop', source: 'urn:example:parent', target: 'urn:example:parent', label: 'Self relationship' }
  ] };
  // Generated workload only: isolated IRI prefix, a connected tail, long labels,
  // three notation layers. Never load reference-repository data into test artifacts.
  const denseProjection = { ...projection, nodes: Array.from({ length: 500 }, (_, i) => ({
    id: `https://example.org/stress/entity-${i}`, label: `Example ${i} · ${['customer capability', 'business process', 'application component'][i % 3]}`,
    type: `https://meta.linked.archi/archimate3/onto#${['Capability', 'BusinessProcess', 'ApplicationComponent'][i % 3]}`
  })), edges: Array.from({ length: 119 }, (_, i) => ({ id: `https://example.org/stress/edge-${i}`,
    source: `https://example.org/stress/entity-${380 + Math.floor(i / 3)}`, target: `https://example.org/stress/entity-${381 + i}`,
    label: 'Serving' })), truncated: true, warnings: ['Generated large-graph fixture; API scope is partial.'] };
  denseProjection.edges.push(...Array.from({ length: 240 }, (_, i) => ({
    id: `https://example.org/stress/cross-${i}`,
    source: `https://example.org/stress/entity-${380 + i * 13 % 120}`,
    target: `https://example.org/stress/entity-${380 + (i * 37 + 19) % 120}`, label: 'Association'
  })));
  const fixtureJob = (id, filename, status) => ({ id, filename, status, counts: { elements: 2, capabilities: 2 },
    inputFormat: 'archimate-exchange', message: 'Synthetic import fixture.', validation: { status: 'pending', message: '' }, links: {} });
  await page.route('**/api/import-formats', route => route.fulfill({ contentType: 'application/json', body: JSON.stringify({
    maxBytes: 20 * 1024 * 1024, formats: [{ id: 'archimate-exchange', label: 'ArchiMate Model Exchange XML', mediaType: 'application/xml', extensions: ['.xml'] }]
  }) }));
  await page.route('**/api/imports**', async route => {
    const path = new URL(route.request().url()).pathname; apiRequests.push(path);
    if (apiMode === 'slow') await new Promise(resolve => setTimeout(resolve, 350));
    if (apiMode === 'error') return route.fulfill({ status: 503, contentType: 'application/json', body: '{}' });
    const data = apiMode === 'dense' ? denseProjection : graphProjection;
    const snapshot = { schemaVersion: 1, snapshotId: 'fixture-pair',
      nodes: data.nodes.map(n => ({ iri: n.id, label: n.label, type: n.type || '', description: n.documentation || '' })),
      edges: data.edges.map(e => ({ iri: e.id, source: e.source, target: e.target, label: e.label, ...(e.type ? { type: e.type } : {}) })),
      views: apiMode === 'dense' ? [] : [{ iri: 'urn:source-view', label: 'Source example', nodeIris: data.nodes.map(n => n.id), edgeIris: data.edges.map(e => e.id), occurrences: [], connections: [] }],
      evidence: { datasetId: 'example', revision: 'import:example', synthetic: false, truncated: data.truncated, warnings: data.warnings }
    };
    let payload = path === '/api/imports' ? { imports: [fixtureJob('example', 'Synthetic HTTP fixture.xml', 'ready'), fixtureJob('pending', 'Pending fixture.xml', 'converting')] } : projection;
    if (path.endsWith('/snapshot')) payload = { importId: 'example', status: 'ready' };
    if (path.endsWith('/graph.json')) payload = snapshot;
    if (path.endsWith('/details.json')) payload = { schemaVersion: 1, snapshotId: 'fixture-pair', nodeCount: data.nodes.length, edgeCount: data.edges.length, nodes: [], edges: [] };
    if (path.endsWith('/search')) { const q = new URL(route.request().url()).searchParams.get('q').toLowerCase(); payload = { importId: 'example', nodes: data.nodes.filter(n => `${n.id} ${n.label} ${n.type}`.toLowerCase().includes(q)).slice(0, 25) }; }
    if (path.endsWith('/graph')) payload = data;
    return route.fulfill({ contentType: 'application/json', body: JSON.stringify(payload) });
  });
  await page.goto(origin);
  await page.getByRole('heading', { name: 'Your architecture workspace' }).waitFor();
  await page.waitForFunction(() => !document.querySelector('.perspective-card')?.disabled);
  assert.equal(apiRequests.length, 0, 'Default examples must not access a backend');
  assert.equal(await page.locator('.sidebar').evaluate(el => getComputedStyle(el).backgroundColor), 'rgb(16, 31, 46)');
  assert.equal(await page.evaluate(() => getComputedStyle(document.documentElement).getPropertyValue('--la-teal').trim()), '#00baa3');
  await mkdir(`${root}/test-results`, { recursive: true });
  await page.screenshot({ path: `${root}/test-results/workspace.png`, fullPage: true });
  await page.getByRole('button', { name: 'Collapse navigation', exact: true }).click();
  assert.equal(await page.locator('.sidebar').evaluate(el => el.getBoundingClientRect().width), 72);
  await page.reload();
  await page.getByRole('button', { name: 'Expand navigation', exact: true }).waitFor();
  assert.equal(await page.getByRole('navigation', { name: 'Workspace navigation' }).getByRole('button').count(), 6);
  await page.getByRole('navigation', { name: 'Workspace navigation' }).getByRole('button', { name: 'Model health', exact: true }).waitFor();
  await page.getByRole('button', { name: 'Expand navigation', exact: true }).focus();
  await page.keyboard.press('Enter');
  assert.equal(await page.getByRole('button', { name: 'Collapse navigation', exact: true }).getAttribute('aria-expanded'), 'true');

  await page.locator('.perspective-card').filter({ hasText: 'Capability maps' }).click();
  const landscape = page.locator('.capability-module .landscape');
  await landscape.waitFor();
  assert.equal(await landscape.evaluate(element => getComputedStyle(element).display), 'grid');
  await page.getByLabel('Overlay', { exact: true }).selectOption('maturity');
  await page.getByRole('button', { name: 'Resolve requests 4', exact: true }).click();
  await page.locator('.detail-panel').getByRole('heading', { name: 'Resolve requests' }).waitFor();
  assert.match(await page.locator('.detail-panel code').innerText(), /example\.org/);
  await page.getByLabel('Close entity details').click();
  await page.getByLabel('Search', { exact: true }).fill('intelligence');
  assert.equal(await page.locator('.cap-label').filter({ hasText: 'Decision intelligence' }).count(), 2);
  await page.getByLabel('Search', { exact: true }).fill('');
  await page.screenshot({ path: `${root}/test-results/capabilities.png`, fullPage: true });
  await page.getByLabel('Layout', { exact: true }).selectOption('treemap');
  await page.locator('.capability-svg').waitFor();
  const svgDownload = page.waitForEvent('download'); await page.getByRole('button', { name: 'Export SVG' }).click();
  const svg = await downloaded(await svgDownload); assert(svg.includes('<metadata>')); assert(svg.includes('example-v1'));
  await page.getByLabel('Layout', { exact: true }).selectOption('matrix');
  await page.getByRole('cell', { name: 'No data', exact: true }).first().waitFor();
  await page.getByRole('button', { name: 'Save view', exact: true }).click();
  const viewDownload = page.waitForEvent('download'); await page.getByRole('button', { name: 'Export definition' }).click();
  const definition = JSON.parse(await downloaded(await viewDownload));
  assert.equal(definition.layout, 'matrix'); assert(!('dataset' in definition));
  definition.title = 'Imported test view'; definition.layout = 'landscape';
  await page.locator('input[type=file]').setInputFiles({ name: 'view.json', mimeType: 'application/json', buffer: Buffer.from(JSON.stringify(definition)) });
  await page.getByRole('heading', { name: 'Imported test view', exact: true }).waitFor();
  await page.getByRole('navigation').getByRole('button', { name: /Saved views/ }).click();
  await page.getByLabel('Capability map · schema version 1').fill(JSON.stringify({ ...definition, title: 'Edited test view' }, null, 2));
  await page.getByRole('button', { name: 'Apply definition' }).click();
  await page.getByRole('button', { name: 'Save applied view' }).click();
  await page.reload();
  await page.getByRole('navigation').getByRole('button', { name: /Saved views/ }).click();
  assert.equal(await page.locator('.saved-view').count(), 2);
  await page.locator('.saved-view').filter({ hasText: 'Edited test view' }).getByRole('button', { name: 'Open', exact: true }).click();
  await page.getByRole('heading', { name: 'Edited test view', exact: true }).waitFor();
  await page.getByRole('navigation').getByRole('button', { name: /Relationship graph/ }).click();
  await page.locator('.cytoscape-canvas canvas').first().waitFor();
  assert.equal(await page.locator('.graph-module').evaluate(element => getComputedStyle(element).display), 'grid');
  assert.equal(await page.getByRole('button', { name: 'Export definition' }).count(), 0, 'Graph must not export a capability-map definition');
  assert.match(await page.locator('.graph-counts').innerText(), /18 entities/);
  await page.screenshot({ path: `${root}/test-results/graph.png`, fullPage: true });
  // Read the renderer's state only for assertions; interactions use actual pointer/keyboard events.
  const state = () => page.locator('.cytoscape-canvas').evaluate(el => {
    const cy = el._cyreg.cy;
    return { pan: cy.pan(), zoom: cy.zoom(), nodes: cy.nodes().map(n => ({ iri: n.data('iri'), position: n.position(), rendered: n.renderedPosition() })) };
  });
  const originalGraph = await state(), originalWidth = await page.locator('.cytoscape-canvas').evaluate(el => el.clientWidth);
  await page.getByRole('button', { name: 'Collapse navigation', exact: true }).click();
  await page.waitForFunction(width => document.querySelector('.cytoscape-canvas').clientWidth > width, originalWidth);
  assert.deepEqual((await state()).nodes.map(n => [n.iri, n.position]), originalGraph.nodes.map(n => [n.iri, n.position]), 'Collapsing navigation retains the current graph and manual positions');
  await paintedGraph();
  await page.screenshot({ path: `${root}/test-results/navigation-collapsed.png`, fullPage: true });
  await page.getByRole('button', { name: 'Expand navigation', exact: true }).click();
  await page.waitForFunction(width => document.querySelector('.cytoscape-canvas').clientWidth === width, originalWidth);
  const initialZoom = (await state()).zoom;
  await page.getByRole('button', { name: 'Zoom in', exact: true }).click();
  assert((await state()).zoom > initialZoom);
  await page.getByRole('button', { name: 'Reset zoom' }).click();
  assert.equal(await page.getByRole('button', { name: 'Reset zoom' }).innerText(), '100%');
  await page.getByRole('button', { name: 'Fit graph', exact: true }).click();
  const canvas = page.locator('.cytoscape-canvas');
  await canvas.scrollIntoViewIfNeeded();
  let box = await canvas.boundingBox();
  let before = await state();
  const first = before.nodes.find(n => n.iri.endsWith('/engage'));
  await page.mouse.move(box.x + first.rendered.x, box.y + first.rendered.y);
  await page.mouse.down(); await page.mouse.move(box.x + first.rendered.x + 55, box.y + first.rendered.y + 35, { steps: 8 }); await page.mouse.up();
  await page.locator('.graph-engine').filter({ hasText: 'Layout adjusted' }).waitFor();
  let after = await state();
  assert(Math.abs(after.nodes.find(n => n.iri === first.iri).position.x - first.position.x) > 20, 'Dragging moves the actual node');
  before = after;
  await page.mouse.move(box.x + 12, box.y + 12); await page.mouse.down(); await page.mouse.move(box.x + 75, box.y + 45, { steps: 6 }); await page.mouse.up();
  after = await state(); assert.notDeepEqual(after.pan, before.pan, 'Dragging the background pans the graph');
  await canvas.focus(); await page.keyboard.press('ArrowRight');
  assert.notDeepEqual((await state()).pan, after.pan, 'Keyboard pan works');
  await page.getByLabel('Entity type', { exact: true }).selectOption('Application');
  assert.match(await page.locator('.graph-counts').innerText(), /6 entities · 0 relationships/);
  await page.getByLabel('Entity type', { exact: true }).selectOption('');
  await page.getByLabel('Relationship type', { exact: true }).selectOption('Supports');
  assert.match(await page.locator('.graph-counts').innerText(), /18 entities · 8 relationships/);
  await page.getByLabel('Relationship type', { exact: true }).selectOption('');
  for (const layout of ['breadthfirst', 'concentric', 'circle', 'fcose']) {
    await page.getByLabel('Graph layout', { exact: true }).selectOption(layout);
    assert((await state()).nodes.every(n => Number.isFinite(n.position.x) && Number.isFinite(n.position.y)));
  }
  await page.locator('.entity-list summary').first().click();
  await page.locator('.entity-buttons button').filter({ hasText: 'Customer engagement' }).click();
  await page.locator('.detail-panel').getByRole('heading', { name: 'Customer engagement', exact: true }).waitFor();
  await page.getByRole('button', { name: 'Explore neighbours', exact: true }).click();
  await page.getByLabel('Traversal direction').selectOption('outgoing');
  assert.match(await page.locator('.graph-counts').innerText(), /5 entities · 4 relationships/);
  await page.getByRole('combobox', { name: 'Shortest path destination' }).fill('Resolve requests');
  await page.getByRole('combobox', { name: 'Shortest path destination' }).press('Enter');
  await page.getByText('Shortest path: 1 relationship.', { exact: false }).waitFor();
  assert.match(await page.locator('.graph-counts').innerText(), /2 entities · 1 relationships/);
  await page.getByLabel('Relationship labels', { exact: true }).uncheck();
  const graphSvgDownload = page.waitForEvent('download'); await page.getByRole('button', { name: 'Export SVG' }).click();
  const graphSvg = await downloaded(await graphSvgDownload);
  assert(graphSvg.includes('<metadata>')); assert(graphSvg.includes('example-v1')); assert(graphSvg.includes('Partial projection'));
  assert(!graphSvg.includes('NaN')); assert(!graphSvg.includes('<script')); assert(graphSvg.includes('https://example.org/architecture/support'));
  const graphPngDownload = page.waitForEvent('download'); await page.getByRole('button', { name: 'Export PNG' }).click();
  assert.deepEqual([...(await downloadedBytes(await graphPngDownload)).subarray(0, 8)], [137, 80, 78, 71, 13, 10, 26, 10]);
  await page.getByRole('button', { name: 'Back to overview' }).click();
  await page.getByRole('button', { name: 'Clear graph selection' }).click();
  assert.match(await page.locator('.graph-counts').innerText(), /18 entities/);
  await page.getByLabel('Filter displayed entities', { exact: true }).fill('no-matching-entity');
  await page.locator('.graph-empty').waitFor();
  await page.getByLabel('Filter displayed entities', { exact: true }).fill('');
  await page.getByRole('navigation').getByRole('button', { name: /Reports/ }).click();
  await page.getByRole('heading', { name: 'Architecture inventory', exact: true }).waitFor();
  const reportTable = page.locator('.report-module table').first();
  assert.equal(await reportTable.evaluate(element => getComputedStyle(element).borderCollapse), 'collapse');
  assert.equal(await reportTable.getByRole('columnheader').first().getAttribute('scope'), 'col');
  const htmlDownload = page.waitForEvent('download'); await page.getByRole('button', { name: 'Export HTML' }).click();
  const html = await downloaded(await htmlDownload); assert(html.includes('Capability inventory')); assert(html.includes('Synthetic example'));
  await page.getByLabel('Data source').selectOption('prototype');
  await page.getByRole('heading', { name: 'Architecture inventory', exact: true }).waitFor();
  await page.getByRole('cell', { name: 'Fixture parent', exact: true }).first().waitFor();
  assert.match(await page.locator('.view-meta').innerText(), /Partial projection/);
  assert.deepEqual(apiRequests.slice(-5), ['/api/imports', '/api/imports/example/capabilities', '/api/imports/example/snapshot', '/api/imports/example/graph.json', '/api/imports/example/details.json']);
  await page.getByRole('navigation').getByRole('button', { name: /Capability maps/ }).click();
  assert.equal(await page.getByLabel('Overlay', { exact: true }).locator('option').count(), 1, 'Do not invent API overlays');
  await page.getByRole('navigation').getByRole('button', { name: /Relationship graph/ }).click();
  await page.locator('.cytoscape-canvas canvas').first().waitFor();
  assert.match(await page.locator('.graph-counts').innerText(), /2 entities · 3 relationships/);
  assert.equal(await page.getByRole('listbox', { name: 'Source view', exact: true }).getAttribute('size'), '6');
  await page.getByLabel('Find a source view', { exact: true }).fill('not-a-view');
  await page.getByText('0 of 1 source views', { exact: true }).waitFor();
  await page.getByText('No source views match your search.', { exact: true }).waitFor();
  assert.equal(await page.getByLabel('Source view', { exact: true }).locator('option').count(), 1);
  await page.getByLabel('Find a source view', { exact: true }).fill('source');
  await page.getByLabel('Source view', { exact: true }).selectOption('urn:source-view');
  assert.equal(await page.getByLabel('Graph layout', { exact: true }).inputValue(), 'fcose', 'Views without bounds use a network layout');
  await page.getByLabel('Find a source view', { exact: true }).fill('not-a-view');
  assert.equal(await page.getByLabel('Source view', { exact: true }).locator('option').count(), 1, 'A selected view must not remain among nonmatching results');
  await page.getByLabel('Find a source view', { exact: true }).fill('');
  assert.equal(await page.getByLabel('Source view', { exact: true }).locator('option').count(), 2);
  await page.getByLabel('Source view', { exact: true }).selectOption('');

  const loopDownload = page.waitForEvent('download'); await page.getByRole('button', { name: 'Export SVG' }).click();
  const loopSvg = await downloaded(await loopDownload);
  const parsedSvg = await page.evaluate(svg => {
    const doc = new DOMParser().parseFromString(svg, 'image/svg+xml');
    return { valid: !doc.querySelector('parsererror'), scripts: doc.querySelectorAll('script').length,
      paths: [...doc.querySelectorAll('path[marker-end]')].map(p => p.getAttribute('d')), titles: [...doc.querySelectorAll('title')].map(t => t.textContent) };
  }, loopSvg);
  assert(parsedSvg.valid, 'Exports must be valid SVG with escaped XML labels');
  assert.equal(parsedSvg.scripts, 0); assert(parsedSvg.titles.some(t => t.includes(hostileLabel)));
  assert.equal(parsedSvg.paths.length, 3); assert.equal(new Set(parsedSvg.paths).size, 3, 'Parallel and self relationships keep separate geometry');
  assert(parsedSvg.paths.every(p => p.includes(' Q ') && !/NaN|Infinity/.test(p)), 'Loops and parallel edges export valid curves');
  // Large imported graphs use compact drawing and retain connected context.
  apiMode = 'dense';
  await page.getByRole('navigation').getByRole('button', { name: /Workspace/ }).click();
  await page.getByRole('button', { name: /Refresh datasets/ }).click();
  await page.getByRole('navigation').getByRole('button', { name: /Relationship graph/ }).click();
  await page.waitForFunction(() => document.querySelector('.graph-scope')?.textContent.includes('100 of 500'));
  const largeState = () => page.locator('.cytoscape-canvas').evaluate(el => {
    const cy = el._cyreg.cy;
    return { nodes: cy.nodes().length, edges: cy.edges().length, compact: cy.nodes('.compact').length,
      labelled: cy.nodes('.labelled').length, edgeLabels: cy.edges().filter(e => !e.hasClass('labels-hidden')).length,
      finite: cy.nodes().every(n => Number.isFinite(n.position().x) && Number.isFinite(n.position().y)),
      connected: cy.nodes().filter(n => n.degree(false) > 0).length, zoom: cy.zoom() };
  });
  async function assertNoOverlaps() {
    const pairs = await page.locator('.cytoscape-canvas').evaluate(el => {
      const nodes = el._cyreg.cy.nodes(':childless'); let pairs = 0;
      for (let i=0;i<nodes.length;i++) for (let j=i+1;j<nodes.length;j++) {
        const a=nodes[i].boundingBox({includeLabels:false}), b=nodes[j].boundingBox({includeLabels:false});
        if(a.x1 < b.x2 && a.x2 > b.x1 && a.y1 < b.y2 && a.y2 > b.y1) pairs++;
      }
      return pairs;
    }); assert.equal(pairs, 0, 'Generated layouts must separate node bodies');
  }
  await assertNoOverlaps();
  let dense = await largeState();
  assert.equal(dense.nodes, 100); assert.equal(dense.compact, 100); assert.equal(dense.connected, 100);
  assert(dense.finite); assert(dense.labelled <= 12); assert.equal(dense.edgeLabels, 0);
  await page.screenshot({ path: `${root}/test-results/graph-large.png`, fullPage: true });
  const compactDownload = page.waitForEvent('download'); await page.getByRole('button', { name: 'Export SVG' }).click();
  const compactSvg = await downloaded(await compactDownload);
  assert(compactSvg.includes('<ellipse')); assert(!/NaN|Infinity/.test(compactSvg));
  await page.getByLabel('Graph entity limit').selectOption('500');
  assert.equal((await largeState()).nodes, 500); await assertNoOverlaps();
  await page.getByLabel('Connected only').check();
  assert.equal((await largeState()).nodes, 120);
  await page.getByLabel('Graph display').selectOption('cards');
  assert.equal((await largeState()).compact, 0); await assertNoOverlaps();
  await page.getByRole('button', { name: 'Readable zoom' }).click();
  assert((await largeState()).zoom >= 0.85);
  await page.getByLabel('Graph display').selectOption('auto');
  await page.getByLabel('Graph entity limit').selectOption('100');
  await page.getByLabel('Entity type', { exact: true }).selectOption('https://meta.linked.archi/archimate3/onto#Capability');
  await page.getByRole('combobox', { name: 'Find an entity' }).fill('no-matching-entity');
  await page.getByText('No matching entity in this import.', { exact: true }).waitFor();
  await page.locator('.graph-empty').waitFor();
  assert.equal(await page.locator('.entity-buttons button').count(), 0, 'The displayed list follows the live search');
  await page.getByRole('combobox', { name: 'Find an entity' }).fill('');
  await page.waitForFunction(() => document.querySelector('.cytoscape-canvas')._cyreg.cy.nodes().length === 100);
  assert.equal(await page.getByLabel('Filter displayed entities', { exact: true }).inputValue(), '');
  await page.getByRole('combobox', { name: 'Find an entity' }).fill('https://example.org/stress/entity-499');
  await page.getByRole('option').filter({ hasText: 'Example 499' }).waitFor();
  assert.equal((await state()).nodes.length, 1, 'Typing narrows the canvas before choosing a suggestion');
  assert.equal(await page.locator('.entity-buttons button').count(), 1);
  assert.match(await page.locator('.entity-buttons').textContent(), /Example 499/);
  await page.getByRole('combobox', { name: 'Find an entity' }).press('Enter');
  await assertNoOverlaps();
  assert.equal(await page.getByLabel('Entity type', { exact: true }).inputValue(), '', 'Choosing a search result clears an excluding type filter');
  assert((await state()).nodes.some(n => n.iri.endsWith('entity-499')), 'An entity outside the initial overview is reachable');
  assert((await largeState()).nodes < 10);
  assert.equal((await largeState()).compact, 0, 'Small neighbourhoods use labelled cards');
  await page.getByRole('button', { name: 'Back to overview' }).click();
  await page.getByRole('button', { name: 'Clear graph selection' }).click();
  // Native fullscreen and its viewport fallback share one renderer and filter state.
  await page.getByRole('button', { name: 'Full screen', exact: true }).click();
  await page.locator('.graph-module.is-expanded').waitFor();
  await page.waitForFunction(() => {
    const canvas = document.querySelector('.cytoscape-canvas').getBoundingClientRect();
    return canvas.height > innerHeight * 0.8 && canvas.width >= innerWidth - 2;
  });
  await paintedGraph();
  await page.screenshot({ path: `${root}/test-results/graph-fullscreen-network.png` });
  await page.getByRole('button', { name: 'Show filters', exact: true }).click();
  await paintedGraph();
  await page.screenshot({ path: `${root}/test-results/graph-fullscreen-filters.png` });
  await page.getByLabel('Entity type', { exact: true }).selectOption('https://meta.linked.archi/archimate3/onto#Capability');
  await page.getByLabel('Relationship type', { exact: true }).selectOption('Serving');
  const filtered = await page.locator('.cytoscape-canvas').evaluate(el => ({
    types: el._cyreg.cy.nodes().map(n => n.data('type')), labels: el._cyreg.cy.edges().map(e => e.data('label'))
  }));
  assert(filtered.types.length > 0); assert(filtered.types.every(t => t.endsWith('#Capability')));
  assert(filtered.labels.every(t => t === 'Serving'));
  await page.getByRole('button', { name: 'Hide filters', exact: true }).click();
  await paintedGraph();
  await page.screenshot({ path: `${root}/test-results/graph-fullscreen.png` });
  await page.getByRole('button', { name: 'Exit full screen', exact: true }).click();
  await page.waitForFunction(() => !document.fullscreenElement && !document.querySelector('.graph-module.is-expanded'));
  assert.equal(await page.getByLabel('Entity type', { exact: true }).inputValue(), 'https://meta.linked.archi/archimate3/onto#Capability');
  assert.equal(await page.getByLabel('Relationship type', { exact: true }).inputValue(), 'Serving');
  assert.equal(await page.evaluate(() => document.body.style.overflow), '');
  await page.getByLabel('Entity type', { exact: true }).selectOption('');
  await page.getByLabel('Relationship type', { exact: true }).selectOption('');
  // Browser-driven fullscreen exit (e.g. browser Escape) must also restore the UI.
  await page.getByRole('button', { name: 'Full screen', exact: true }).click();
  await page.waitForTimeout(200);
  if (await page.evaluate(() => !!document.fullscreenElement)) await page.evaluate(() => document.exitFullscreen());
  else await page.getByRole('button', { name: 'Exit full screen', exact: true }).click();
  await page.waitForFunction(() => !document.querySelector('.graph-module.is-expanded'));
  // Denied/unsupported native mode still provides an edge-to-edge view.
  await page.locator('.graph-module').evaluate(el => { el.requestFullscreen = () => Promise.reject(new Error('Fixture fullscreen denial')); });
  await page.getByRole('button', { name: 'Full screen', exact: true }).click();
  await page.locator('.graph-module.is-expanded').waitFor();
  await page.getByRole('combobox', { name: 'Find an entity' }).fill('Example');
  await page.locator('.entity-search [role=option]').first().waitFor();
  await page.getByRole('combobox', { name: 'Find an entity' }).press('ArrowDown');
  assert(await page.getByRole('combobox', { name: 'Find an entity' }).getAttribute('aria-activedescendant'));
  await page.keyboard.press('Escape');
  assert(await page.locator('.graph-module.is-expanded').count(), 'Escape closes search suggestions before fullscreen');
  await page.getByRole('button', { name: 'Show filters', exact: true }).focus();
  await page.keyboard.press('Shift+Tab');
  assert(await page.locator('.scope-details summary').evaluate(el => el === document.activeElement), 'Shift+Tab wraps to the final visible scope control');
  await page.keyboard.press('Tab');
  assert(await page.locator('.graph-module').evaluate(el => el.contains(document.activeElement)), 'Fullscreen keyboard focus stays inside the explorer');
  await page.keyboard.press('Escape');
  await page.waitForFunction(() => !document.querySelector('.graph-module.is-expanded'));
  assert.equal(await page.evaluate(() => document.activeElement?.textContent), 'Full screen');
  await page.setViewportSize({ width: 390, height: 844 });
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth));
  await page.waitForFunction(() => {
    const cy = document.querySelector('.cytoscape-canvas')._cyreg.cy;
    return cy.nodes().every(n => { const p = n.renderedPosition(); return p.x >= 0 && p.x <= cy.width() && p.y >= 0 && p.y <= cy.height(); });
  });
  await page.screenshot({ path: `${root}/test-results/graph-large-mobile.png`, fullPage: true });
  await page.getByRole('button', { name: 'Full screen', exact: true }).click();
  await page.waitForFunction(() => document.querySelector('.cytoscape-canvas').getBoundingClientRect().height > innerHeight * 0.8);
  await page.getByRole('button', { name: 'Show filters', exact: true }).click();
  assert(await page.evaluate(() => document.querySelector('.graph-module').scrollWidth <= innerWidth));
  await page.screenshot({ path: `${root}/test-results/graph-fullscreen-mobile-filters.png` });
  await page.getByRole('button', { name: 'Hide filters', exact: true }).click();
  await paintedGraph();
  await page.screenshot({ path: `${root}/test-results/graph-fullscreen-mobile.png` });
  await page.getByRole('button', { name: 'Exit full screen', exact: true }).click();
  await page.setViewportSize({ width: 1440, height: 1100 });
  apiMode = 'normal';
  await page.getByRole('navigation').getByRole('button', { name: /Workspace/ }).click();
  assert.equal(await page.locator('.dataset-card').filter({ hasText: 'Pending fixture.xml' }).getByRole('button').isDisabled(), true);
  apiMode = 'error'; await page.getByRole('button', { name: /Refresh datasets/ }).click();
  await page.getByRole('alert').filter({ hasText: 'HTTP 503' }).waitFor();
  assert.equal(await page.locator('.dataset-card').count(), 0, 'No synthetic fallback on API failure');
  apiMode = 'slow'; await page.getByRole('button', { name: 'Retry', exact: true }).click();
  await page.getByLabel('Data source').selectOption('synthetic');
  await page.getByRole('heading', { name: 'Example enterprise', exact: true }).waitFor();
  await page.waitForTimeout(500);
  assert.equal(await page.getByRole('heading', { name: 'Synthetic HTTP fixture.xml', exact: true }).count(), 0, 'Discard stale requests');
  await page.setViewportSize({ width: 390, height: 844 });
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), 'Workspace must fit a narrow screen');
  await page.screenshot({ path: `${root}/test-results/workspace-mobile.png`, fullPage: true });
  await page.getByRole('button', { name: 'Collapse navigation', exact: true }).click();
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), 'Collapsed mobile navigation fits the viewport');
  assert.equal(await page.getByRole('navigation', { name: 'Workspace navigation' }).getByRole('button').count(), 6);
  await page.screenshot({ path: `${root}/test-results/navigation-mobile.png`, fullPage: true });

  await page.getByRole('navigation').getByRole('button', { name: /Relationship graph/ }).click();
  await page.locator('.cytoscape-canvas canvas').first().waitFor();
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), 'Graph must fit a narrow screen');
  await page.screenshot({ path: `${root}/test-results/graph-mobile.png`, fullPage: true });
  assert.deepEqual(errors, []);
  const stored = await page.evaluate(key => JSON.parse(localStorage.getItem(key)), 'linked-archi.view-definitions.v1');
  assert(stored.every(item => Object.keys(item).join(',') === 'id,definition'));
  console.log('Browser verification passed: workspace, 3 map layouts, shared identity, details, Cytoscape drag/pan/zoom/layouts/filters/neighbourhood/path/exports, 500-entity connected overview, compact/cards, label density, readable zoom, expanded view, reports, import/edit/save/reload/export, API adapter, pending imports, errors, stale requests and mobile width.');
} catch (error) { await page?.screenshot({ path: `${root}/test-results/failure.png`, fullPage: true }); console.error(error); process.exitCode = 1; }
finally { await browser?.close(); server.kill('SIGTERM'); }
