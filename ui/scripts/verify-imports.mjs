import assert from 'node:assert/strict';
import { mkdir, readFile } from 'node:fs/promises';
import { existsSync } from 'node:fs';
import { spawn } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { chromium } from 'playwright';

// This test intentionally uploads synthetic fixtures. Require an explicit isolated backend.
const target = process.env.IMPORT_TEST_API_URL;
if (!target || !/^http:\/\/127\.0\.0\.1:\d+$/.test(target)) throw new Error('Set IMPORT_TEST_API_URL to an isolated upload-proof backend URL. See ui/README.md.');
const root = fileURLToPath(new URL('..', import.meta.url));
const origin = 'http://127.0.0.1:5186';
const server = spawn(process.execPath, ['node_modules/vite/bin/vite.js', '--config', 'apps/portal/vite.config.ts', '--port', '5186'], {
  cwd: root, env: { ...process.env, PLATFORM_API_URL: target, LINKED_ARCHI_VITE_CACHE_DIR: `${root}/node_modules/.vite-import-test` }, stdio: ['ignore', 'pipe', 'pipe']
});
let serverLog = '', browser, page;
server.stdout.on('data', v => { serverLog += v; }); server.stderr.on('data', v => { serverLog += v; });
async function bytes(download) { const stream = await download.createReadStream(), chunks = []; for await (const chunk of stream) chunks.push(chunk); return Buffer.concat(chunks); }
try {
  let started = false;
  for (let i = 0; i < 100; i++) {
    if (server.exitCode !== null) throw new Error(serverLog);
    try { if ((await fetch(origin)).ok) { started = true; break; } } catch {}
    await new Promise(resolve => setTimeout(resolve, 100));
  }
  assert(started, 'Vite did not start');
  const chrome = '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
  browser = await chromium.launch({ headless: true, executablePath: process.env.BROWSER_EXECUTABLE ?? (existsSync(chrome) ? chrome : undefined) });
  page = await browser.newPage({ viewport: { width: 1440, height: 1100 }, acceptDownloads: true });
  const errors = [], uploads = [], created = [];
  page.on('pageerror', e => errors.push(e.message));
  page.on('request', r => { if (r.method() === 'POST' && new URL(r.url()).pathname === '/api/imports') uploads.push(r); });
  await page.goto(origin);
  await page.getByRole('button', { name: 'Import model', exact: true }).click();
  await page.getByLabel('Input format').locator('option[value=plantuml]').waitFor({ state: 'attached' });
  assert.equal(await page.getByLabel('Input format').locator('option').count(), 3);
  const input = page.getByLabel('Model file', { exact: true });
  await input.setInputFiles({ name: 'native.archimate', mimeType: 'application/xml', buffer: Buffer.from('<model/>') });
  await page.getByRole('alert').filter({ hasText: 'Export the native Archi file' }).waitFor();
  assert.equal(uploads.length, 0);
  for (const [format, fixture, filename, media] of [
    ['archimate-exchange', 'capability-demo.xml', 'UI ArchiMate example.xml', 'application/xml'],
    ['bpmn', 'process-demo.bpmn', 'UI BPMN example.bpmn', 'application/xml'],
    ['plantuml', 'component-demo.puml', 'UI PlantUML example.puml', 'text/plain']
  ]) {
    await page.getByLabel('Input format').selectOption(format);
    const source = await readFile(`${root}/../fixtures/${fixture}`);
    await input.setInputFiles({ name: filename, mimeType: media, buffer: source });
    const submitted = page.waitForResponse(r => r.request().method() === 'POST' && new URL(r.url()).pathname === '/api/imports');
    await page.getByRole('button', { name: 'Upload and convert' }).click();
    const response = await submitted;
    assert.equal(response.status(), 202, await response.text());
    const job = await response.json();
    const card = page.locator(`.import-job[data-import-id="${job.id}"]`);
    await card.getByRole('button', { name: 'Open graph', exact: true }).waitFor({ timeout: 360000 });
    assert.equal((await card.locator('.tag').innerText()).toLowerCase(), 'ready');
    created.push({ id: job.id, filename });
    const original = page.waitForEvent('download'); await card.getByRole('link', { name: 'Original file', exact: true }).click();
    assert.deepEqual(await bytes(await original), source);
    const rdf = page.waitForEvent('download'); await card.getByRole('link', { name: 'Converted RDF', exact: true }).click();
    assert((await bytes(await rdf)).toString().includes('graph/semantic'));
    await card.getByRole('button', { name: 'Open graph', exact: true }).click();
    await page.locator('.cytoscape-canvas canvas').first().waitFor();
    assert((await page.locator('.view-meta').innerText()).includes(job.id), 'Graph uses the uploaded import revision');
    assert.match(await page.locator('.graph-counts').innerText(), /[1-9]\d* entities/);
    if (format === 'archimate-exchange') {
      await page.getByLabel('Find a source view', { exact: true }).fill('capability');
      const views = page.getByLabel('Source view', { exact: true });
      const sourceView = await views.locator('option').filter({ hasText: /entities/ }).first().getAttribute('value');
      assert(sourceView, 'Converted source views are automatically available');
      await views.selectOption(sourceView);
      assert.equal(await page.getByLabel('Graph layout', { exact: true }).inputValue(), 'original');
      await page.waitForFunction(() => document.querySelector('.cytoscape-canvas')._cyreg.cy.nodes().some(n => n.id() !== 'n:' + n.data('iri')));
      await views.selectOption('');
      await page.getByRole('combobox', { name: 'Find an entity' }).fill('Commerce portal');
      await page.locator('.entity-search [role=option]').filter({ hasText: 'Commerce portal' }).waitFor();
      await page.getByRole('combobox', { name: 'Find an entity' }).press('Enter');
      await page.waitForFunction(() => document.querySelector('.cytoscape-canvas')._cyreg.cy.nodes().length === 1);
      await page.getByRole('button', { name: 'Back to overview', exact: true }).click();
    }

    await page.getByRole('navigation').getByRole('button', { name: 'Workspace', exact: true }).click();
    await page.getByLabel('Input format').locator('option[value=plantuml]').waitFor({ state: 'attached' });
    console.log(`${format}: Vue upload → conversion → offline validation → RDF4J → graph and downloads passed.`);
  }
  assert.equal(uploads.length, 3, 'No duplicate uploads');
  await page.getByLabel('Input format').selectOption('archimate-exchange');
  await input.setInputFiles({ name: 'malformed.xml', mimeType: 'application/xml', buffer: Buffer.from('<model') });
  await page.getByRole('button', { name: 'Upload and convert' }).click();
  await page.getByRole('alert').filter({ hasText: 'well-formed' }).waitFor();
  const denied = await fetch(`${origin}/api/imports`, { method: 'POST', headers: { 'Content-Type': 'application/xml', Origin: 'http://unrelated.example' }, body: '<model/>' });
  assert.equal(denied.status, 403, 'Proxy must preserve cross-origin rejection');
  await page.reload(); await page.getByRole('button', { name: 'Import model', exact: true }).click();
  await page.locator('.import-history summary').waitFor(); await page.locator('.import-history summary').click();
  for (const job of created) {
    await page.locator(`.import-history [data-import-id="${job.id}"]`).getByRole('heading', { name: job.filename, exact: true }).waitFor();
  }
  await mkdir(`${root}/test-results`, { recursive: true });
  await page.screenshot({ path: `${root}/test-results/imports.png`, fullPage: true });
  await page.setViewportSize({ width: 390, height: 844 });
  assert(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), 'Import screen fits mobile');
  await page.screenshot({ path: `${root}/test-results/imports-mobile.png`, fullPage: true });
  assert.deepEqual(errors, []);
  console.log('Import browser verification passed: all three converters, original/RDF downloads, graph exploration, errors, history reload, same-origin proxy and mobile width.');
} catch (error) {
  await page?.screenshot({ path: `${root}/test-results/import-failure.png`, fullPage: true });
  console.error(error); process.exitCode = 1;
} finally { await browser?.close(); server.kill('SIGTERM'); }
