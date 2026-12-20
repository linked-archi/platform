import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import { readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { join } from 'node:path';

export async function readHostedBrowserConfig(message) {
  const configPath = process.argv[2];
  assert(configPath, message);
  const config = JSON.parse(await readFile(configPath, 'utf8'));
  for (const value of [config.baseUrl, config.issuerControlUrl]) {
    const url = new URL(value);
    assert(url.protocol === 'http:' && url.hostname === '127.0.0.1' && !url.username && !url.password,
      'Qualification requires loopback platform and OIDC services');
  }
  assert.equal(config.baseUrl, new URL(config.baseUrl).origin);
  return config;
}

export const sha256 = value => createHash('sha256').update(value).digest('hex');
export const name = (actor, value) => actor.workspace.getByRole('link', { name: value, exact: true });
export const button = (actor, value) => actor.workspace.getByRole('button', { name: value, exact: true });

export function hostedWorkspaceBrowser(config) {
  const require = createRequire(join(config.workspaceRoot, 'package.json'));
  const { chromium, request } = require('playwright');
  const hostPath = '/workspace/';
  const buildPath = `${hostPath}build/${config.package.sha256}/`;
  const entryPath = `${buildPath}la-workspace.js`;
  const stagedFile = 'la-gram-session/index.html';
  const stagedPath = buildPath + stagedFile;
  const tenant = `/api/v1/tenants/${config.tenantId}`;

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
    // The page routes the Workspace's screens through the fragment, which it may already have set.
    const landed = new URL(page.url());
    assert.equal(landed.origin + landed.pathname + landed.search, config.baseUrl + hostPath,
      'OIDC must land on the authenticated Workspace page');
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
    // The page names the bundled sets of earlier kernel releases that it reads with its own, each by its SHA-256.
    const earlier = await page.locator('#workspace-host').getAttribute('data-earlier-metamodels');
    assert.match(earlier ?? 'absent', /^(?:[a-f0-9]{64}(?: [a-f0-9]{64})*)?$/, 'The page says which earlier bundled sets it reads');
    await inventory.click();
    await page.waitForURL(url => url.pathname === hostPath && url.hash === '#/inventory');
    await name(actor, 'Payments').waitFor();
    const session = await json(actor, '/api/v1/session');
    assert.equal(session.subject, subject);
    assert(session.issuer && session.csrfHeader && session.csrfToken, 'The same-origin hosted session supplies CSRF');
    assert(responses.has(`${modelPath}/editing-access`), 'The element loaded the requested platform model');
    return { ...actor, session };
  }

  async function checkBundledMetamodel(path) {
    const anonymous = await request.newContext();
    try {
      await get(anonymous, hostPath, 401);
      await get(anonymous, hostPath + 'launch.js', 401);
      await get(anonymous, hostPath + 'page.css', 401);
      // Where the build and the bundled set are, for a page of an integrator's own: answered without a session.
      const delivery = await (await get(anonymous, hostPath + 'delivery.json')).json();
      assert.deepEqual(Object.keys(delivery).sort(), ['build', 'earlierMetamodels', 'metamodel', 'version']);
      assert.equal(delivery.build, buildPath);
      assert.equal(delivery.version, config.package.version);
      assert.match(delivery.metamodel, /^\/workspace\/metamodel\/[a-f0-9]{64}\/$/);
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

  async function clickApi(actor, control, path, method, status) {
    const [response] = await Promise.all([
      actor.page.waitForResponse(item => item.url() === config.baseUrl + path && item.request().method() === method),
      control.click(),
    ]);
    assert.equal(response.status(), status, `${method} ${path}: ${await response.text()}`);
    return response.json();
  }

  async function inspectReview(actor, review) {
    const path = `${actor.modelPath}/reviews/${review.id}`;
    const selector = actor.workspace.getByRole('combobox', { name: 'Review to inspect', exact: true });
    const [response] = await Promise.all([
      actor.page.waitForResponse(item => item.url() === config.baseUrl + path && item.request().method() === 'GET'),
      selector.selectOption(review.id),
    ]);
    assert.equal(response.status(), 200);
    return response.json();
  }

  const systemChrome = '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
  const executablePath = process.env.BROWSER_EXECUTABLE ?? (existsSync(systemChrome) ? systemChrome : undefined);
  const launch = () => chromium.launch({ headless: true, executablePath });

  return { hostPath, stagedFile, stagedPath, launch, get, json, clickApi, inspectReview, openWorkspace, checkBundledMetamodel, checkPackagedRuntime };
}
