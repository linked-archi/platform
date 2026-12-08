import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import { readFile, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { join } from 'node:path';

const configPath = process.argv[2];
assert(configPath, 'Pass the pinned Workspace delivery configuration file');
const config = JSON.parse(await readFile(configPath, 'utf8'));
for (const value of [config.baseUrl, config.issuerControlUrl]) {
  const url = new URL(value);
  assert(url.protocol === 'http:' && url.hostname === '127.0.0.1' && !url.username && !url.password,
    'Qualification requires loopback platform and OIDC services');
}
assert.equal(config.baseUrl, new URL(config.baseUrl).origin);

const require = createRequire(join(config.workspaceRoot, 'package.json'));
const { chromium, request } = require('playwright');
const hostPath = '/workspace/';
const buildPath = `${hostPath}build/${config.package.sha256}/`;
const entryPath = `${buildPath}la-workspace.js`;
const stagedFile = 'la-gram-session/index.html';
const stagedPath = buildPath + stagedFile;
const sha256 = value => createHash('sha256').update(value).digest('hex');
const tenant = `/api/v1/tenants/${config.tenantId}`;
const name = (actor, value) => actor.workspace.getByRole('link', { name: value, exact: true });
const button = (actor, value) => actor.workspace.getByRole('button', { name: value, exact: true });

async function get(client, path, status = 200, accept) {
  const response = await client.get(config.baseUrl + path, { maxRedirects: 0, ...(accept && { headers: { Accept: accept } }) });
  assert.equal(response.status(), status, `GET ${path}`);
  return response;
}

async function json(actor, path, status = 200) {
  return (await get(actor.context.request, path, status)).json();
}

function assertShell(response) {
  assert.equal(response?.status(), 200);
  const headers = response.headers();
  const csp = headers['content-security-policy'] ?? '';
  assert.match(csp, /(?:^|;\s*)script-src 'self' 'wasm-unsafe-eval'(?:;|$)/);
  assert.match(csp, /(?:^|;\s*)frame-ancestors 'none'(?:;|$)/);
  assert.doesNotMatch(csp, /'unsafe-inline'|'unsafe-eval'/);
  assert.equal(headers['x-content-type-options'], 'nosniff');
  assert.match(headers['cache-control'] ?? '', /\bno-store\b/);
}

async function openWorkspace(browser, model, subject, defaultModel) {
  const context = await browser.newContext({ serviceWorkers: 'block' });
  const page = await context.newPage();
  const errors = [];
  const responses = new Map();
  page.on('pageerror', error => errors.push(error.message));
  page.on('console', message => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('response', response => {
    const url = new URL(response.url());
    if (url.origin === config.baseUrl && response.ok()) responses.set(url.pathname, response);
  });
  page.setDefaultTimeout(30_000);
  const selection = await fetch(config.issuerControlUrl, {
    method: 'POST', headers: { Authorization: `Bearer ${config.issuerControlSecret}` }, body: subject,
    signal: AbortSignal.timeout(10_000), redirect: 'error',
  });
  assert.equal(selection.status, 204, `Select the OIDC subject ${subject}`);
  const landing = await page.goto(config.baseUrl + '/oauth2/authorization/platform');
  assert.equal(page.url(), config.baseUrl + hostPath, 'OIDC must land on the authenticated Workspace page');
  assertShell(landing);
  if (!defaultModel) {
    const parameters = new URLSearchParams({ tenant: config.tenantId, model: model.id });
    assertShell(await page.goto(`${config.baseUrl}${hostPath}?${parameters}`));
  }
  assert((await context.cookies(config.baseUrl)).some(cookie => cookie.name === 'JSESSIONID' && cookie.httpOnly),
    'OIDC did not set its HTTP-only session cookie');

  const modelPath = `${tenant}/models/${model.id}`;
  const workspace = page.locator('#workspace');
  const inventory = workspace.getByRole('link', { name: 'Inventory', exact: true });
  const review = workspace.getByRole('link', { name: /^Review\b/ });
  const actor = { context, page, errors, responses, workspace, inventory, review, modelPath };
  await page.getByText('Workspace ready.', { exact: true }).waitFor().catch(async cause => {
    const status = await page.locator('#status').textContent();
    throw new Error(`The pinned Workspace did not open: ${status}; ${errors.join('\n')}`, { cause });
  });
  await inventory.click();
  await name(actor, 'Payments').waitFor();
  const session = await json(actor, '/api/v1/session');
  assert.equal(session.subject, subject);
  assert(session.issuer && session.csrfHeader && session.csrfToken, 'The same-origin hosted session supplies CSRF');
  assert(responses.has(`${modelPath}/editing-access`), 'The element loaded the requested platform model');
  return actor;
}

async function checkBundledMetamodel(path) {
  const anonymous = await request.newContext();
  try {
    await get(anonymous, hostPath, 401);
    await get(anonymous, hostPath + 'launch.js', 401);
    await get(anonymous, '/api/v1/session', 401);
    const manifest = await (await get(anonymous, path + 'files.json')).json();
    const canonical = Object.entries(manifest.files).sort(([left], [right]) => left < right ? -1 : left > right ? 1 : 0)
      .map(([name, hash]) => `${name}\t${hash}\n`).join('');
    assert.equal(sha256(canonical), config.models.git.assetSha256);
    const ontology = 'core/core-onto.ttl';
    const response = await get(anonymous, `${path}assets/${ontology}`);
    assert.equal(sha256(await response.body()), manifest.files[ontology]);
  } finally {
    await anonymous.dispose();
  }
}

async function checkPackagedRuntime(actor, metamodel) {
  assert(actor.responses.has(metamodel + 'files.json'), 'The browser loaded the pinned metamodel manifest');
  assert(actor.responses.has(metamodel + 'assets/core/core-onto.ttl'), 'The browser loaded the pinned core ontology');
  const entry = actor.responses.get(entryPath);
  assert(entry, 'The packaged Workspace entry was loaded through the platform');
  assert.match(entry.headers()['content-type'], /(?:java|ecma)script/);
  assert.equal(entry.headers()['x-content-type-options'], 'nosniff');
  assert.equal(entry.headers()['x-workspace-version'], config.package.version);
  assert.match(entry.headers()['cache-control'] ?? '', /\bimmutable\b/);
  assert.equal(sha256(await entry.body()), config.package.files['la-workspace.js']);
  const wasm = [...actor.responses].filter(([path]) => path.startsWith(buildPath) && path.endsWith('.wasm'));
  assert(wasm.length > 0, 'The browser loaded WebAssembly from the pinned Workspace package');
  for (const [path, response] of wasm) {
    assert.match(response.headers()['content-type'], /^application\/wasm(?:;|$)/);
    assert.equal(sha256(await response.body()), config.package.files[path.slice(buildPath.length)]);
  }
}

async function checkStagedEditor(actor) {
  await actor.workspace.getByRole('link', { name: 'Diagrams', exact: true }).click();
  await actor.workspace.getByRole('combobox', { name: 'View', exact: true })
    .selectOption({ label: 'How the shop serves its customers' });
  const dialog = actor.workspace.getByRole('dialog', { name: 'Edit in la-gram', exact: true });
  const iframe = dialog.frameLocator('iframe[title="la-gram editing session"]');
  await button(actor, 'Edit in la-gram').click();
  await iframe.locator('.djs-shape[data-element-id="https://example.org/acme/shop/web-shop"]').waitFor();
  const response = actor.responses.get(stagedPath);
  assert(response, 'The browser framed the packaged la-gram editing session');
  assert.match(response.headers()['content-security-policy'] ?? '', /(?:^|;\s*)frame-ancestors 'self'(?:;|$)/);
  assert.equal(sha256(await response.body()), config.package.files[stagedFile]);
  await dialog.getByRole('button', { name: 'Cancel', exact: true }).click();
  await dialog.waitFor({ state: 'hidden' });
  await actor.inventory.click();
}

async function clickApi(actor, control, path, method, status) {
  const [response] = await Promise.all([
    actor.page.waitForResponse(item => item.url() === config.baseUrl + path && item.request().method() === method),
    control.click(),
  ]);
  assert.equal(response.status(), status, `${method} ${path}: ${await response.text()}`);
  return response.json();
}

async function qualify(browser, backend, model) {
  const defaultModel = backend === 'git';
  const editor = await openWorkspace(browser, model, 'editor', defaultModel);
  const curator = await openWorkspace(browser, model, 'curator', defaultModel);
  const viewer = await openWorkspace(browser, model, 'viewer', defaultModel);
  try {
    const branch = `${editor.modelPath}/branches/${model.branch}`;
    const modelVersion = `${editor.modelPath}/versions/${model.version}`;
    const metamodel = `${hostPath}metamodel/${model.assetSha256}/`;
    const original = await get(viewer.context.request, modelVersion + '/rdf', 200, 'application/trig');
    assert.equal(sha256(await original.body()), model.sha256);
    const seed = await json(viewer, modelVersion);
    assert.equal(seed.assetBundle.sha256, model.assetSha256);
    assert.equal(seed.sha256, model.sha256);
    await checkPackagedRuntime(editor, metamodel);
    if (defaultModel) {
      await checkBundledMetamodel(metamodel);
      await get(editor.context.request, `${hostPath}build/${'0'.repeat(64)}/la-workspace.js`, 404);
      await get(editor.context.request, `${hostPath}metamodel/${'0'.repeat(64)}/files.json`, 404);
      await get(editor.context.request, `${hostPath}?model=unbound-model`, 404);
    }

    await viewer.review.click();
    assert.equal(await button(viewer, 'Submit for review').count(), 0);
    assert.equal(await button(viewer, 'Publish').count(), 0);
    await checkStagedEditor(editor);
    assert.equal((await json(viewer, branch)).headVersion, model.version, 'Cancel keeps the published head intact');
    const denied = await editor.context.request.post(config.baseUrl + branch + '/change-sets', { data: {} });
    assert.equal(denied.status(), 403, 'A write without the session CSRF token is refused');

    const renamed = 'Payments pinned Workspace qualification';
    await name(editor, 'Payments').press('F2');
    const field = editor.workspace.getByRole('dialog', { name: 'Edit Name', exact: true });
    await field.getByRole('textbox', { name: 'Name', exact: true }).fill(renamed);
    await field.getByRole('button', { name: 'Apply', exact: true }).click();
    await name(editor, renamed).waitFor();
    await editor.review.click();
    const review = await clickApi(editor, button(editor, 'Submit for review'), branch + '/change-sets', 'POST', 201);
    assert.equal(review.state, 'ready');
    assert.equal(review.baseVersion, model.version);
    const reviewPath = `${editor.modelPath}/reviews/${review.id}`;
    const candidate = await get(curator.context.request, reviewPath + '/rdf', 200, 'application/trig');
    const candidateRdf = await candidate.body();
    assert.equal(sha256(candidateRdf), review.candidateSha256);
    assert(candidateRdf.includes(Buffer.from(`"${renamed}"`)));
    await curator.review.click();
    await curator.workspace.getByRole('textbox', { name: 'Review ID', exact: true }).fill(review.id);
    await clickApi(curator, button(curator, 'Load review'), reviewPath, 'GET', 200);
    await curator.workspace.getByText(review.candidateSha256, { exact: true }).waitFor();
    const published = await clickApi(curator, button(curator, 'Publish'), reviewPath + '/publish', 'POST', 201);
    assert.deepEqual(published.parents, [model.version]);
    assert.deepEqual(published.assetBundle, seed.assetBundle);
    assert.deepEqual(published.graphs, seed.graphs);
    assert.equal(published.sha256, review.candidateSha256);
    const loadedRdf = await get(viewer.context.request, `${editor.modelPath}/versions/${published.id}/rdf`, 200, 'application/trig');
    assert.deepEqual(await loadedRdf.body(), candidateRdf);
    await viewer.inventory.click();
    await button(viewer, 'Refresh version').click();
    await name(viewer, renamed).waitFor();
    for (const actor of [editor, curator, viewer]) assert.deepEqual(actor.errors, []);
    console.log(`PASS ${backend} Workspace ${config.package.version} package ${config.package.sha256}, OIDC, pinned WASM and metamodel, staged editor, exact publication and reload`);
    return { reviewId: review.id, versionId: published.id };
  } finally {
    for (const actor of [editor, curator, viewer]) await actor.context.close();
  }
}

const systemChrome = '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const executablePath = process.env.BROWSER_EXECUTABLE ?? (existsSync(systemChrome) ? systemChrome : undefined);
const browser = await chromium.launch({ headless: true, executablePath });
try {
  const evidence = {};
  for (const backend of ['git', 'rdf4j']) evidence[backend] = await qualify(browser, backend, config.models[backend]);
  await writeFile(config.evidencePath, JSON.stringify(evidence) + '\n');
} finally {
  await browser.close();
}
