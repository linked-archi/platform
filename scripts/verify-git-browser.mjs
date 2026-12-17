// Started by qualify-git-browser.py with a fresh backend and private temporary Git paths.
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import { mkdir, readFile, realpath, writeFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { createRequire } from 'node:module';
import { extname, join, resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';
import {
  displayedView, githubRoute, gitOid as oid, gitRunner, modellerAssets, modellerHost,
  movePayments, openModeller, pullModeller, readModeller, saveToGit,
} from './git-browser-modeller.mjs';

const stdin = [];
for await (const chunk of process.stdin) stdin.push(chunk);
const config = JSON.parse(Buffer.concat(stdin));
const require = createRequire(join(config.workspace, 'package.json'));
const { chromium } = require('playwright');
const { Parser, Writer } = require('n3');
const { start } = await import(pathToFileURL(join(config.workspace, 'scripts/serve.mjs')));
const sha256 = value => createHash('sha256').update(value).digest('hex');
const shop = 'https://example.org/acme/shop/';
const modelIri = `${shop}model`;
const graphRoles = ['model', 'semantic', 'views', 'provenance'];
const modelFile = 'shop.trig';
const workBranch = 'target-state';
const alpha = /^[A-Za-z0-9._/-]+$/;
const tenantPath = `/api/v1/tenants/${config.tenantId}`;
const modelPath = `${tenantPath}/models/${config.modelId}`;
const controlModelPath = `${tenantPath}/editing/models/${config.modelId}`;
const changedName = 'Updated storefront from workspace';
const boundsX = 'https://meta.linked.archi/core-vis#bounds-x';
const namePredicate = 'http://www.w3.org/2004/02/skos/core#prefLabel';
const parse = text => new Parser({ format: 'TriG' }).parse(text.toString());
const canon = statements => statements.map(quad => new Writer({ format: 'N-Quads' }).quadsToString([quad])).sort();
const value = (quads, subject, predicate) => quads.find(q => q.subject.value === subject && q.predicate.value === predicate)?.object.value;
const git = gitRunner();

async function gitText(repo, ...args) {
  return (await git(repo, args)).toString().trim();
}

async function sourceRepo(seed) {
  const repo = join(config.inbox, config.tenantId, config.modelId);
  await mkdir(repo, { recursive: true });
  await gitText(repo, 'init', '--template=', '-b', 'main');
  await writeFile(join(repo, modelFile), seed);
  await gitText(repo, 'add', '--', modelFile);
  await gitText(repo, 'commit', '-m', 'Seed the Shop model');
  await gitText(repo, 'branch', workBranch);
  return repo;
}

async function api(path, actor, status, body) {
  const method = body === undefined ? 'GET' : 'POST';
  const response = await fetch(config.url + path, { method, headers: {
    Authorization: `Bearer ${config.tokens[actor]}`,
    ...(body === undefined ? {} : { 'Content-Type': 'application/json' }),
  }, body: body === undefined ? undefined : JSON.stringify(body), signal: AbortSignal.timeout(60_000) });
  const bytes = Buffer.from(await response.arrayBuffer());
  assert.equal(response.status, status, `${method} ${path}: ${bytes.toString().slice(0, 400)}`);
  return response.headers.get('content-type')?.startsWith('application/json') ? JSON.parse(bytes) : bytes;
}

const mime = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml',
  '.wasm': 'application/wasm', '.json': 'application/json', '.ttl': 'text/turtle',
};

async function serve(handler) {
  const server = createServer(handler);
  await new Promise((ok, fail) => server.once('error', fail).listen(0, '127.0.0.1', ok));
  return server;
}

function origin(server) {
  return `http://127.0.0.1:${server.address().port}`;
}

function forward(req, res, upstream) {
  const { accept, authorization, 'content-type': contentType, 'content-length': length } = req.headers;
  const headers = Object.fromEntries(Object.entries({ accept, authorization, 'content-type': contentType, 'content-length': length })
    .filter(([, value]) => value !== undefined));
  const handle = request(new URL(req.url, upstream), { method: req.method, headers, timeout: 60_000 }, response => {
    res.writeHead(response.statusCode, response.headers);
    response.pipe(res);
  });
  handle.on('timeout', () => handle.destroy(new Error('Fixture HTTP request timed out')));
  handle.on('error', () => res.headersSent ? res.destroy() : res.writeHead(502).end());
  req.pipe(handle);
}

async function workspaceHost(backing, { assets, files }) {
  return serve((req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    if (url.origin !== 'http://127.0.0.1') return res.writeHead(404).end();
    if (url.pathname.startsWith(`${modelPath}/`)) return forward(req, res, config.url);
    if (url.pathname === '/platform-assets.json') return res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify({ files }));
    const prefix = '/pinned/assets/';
    if (url.pathname.startsWith(prefix)) {
      const bytes = assets.get(decodeURIComponent(url.pathname.slice(prefix.length)));
      if (!bytes) return res.writeHead(404).end();
      return res.writeHead(200, { 'Content-Type': mime[extname(url.pathname)] ?? 'application/octet-stream' }).end(bytes);
    }
    return forward(req, res, origin(backing));
  });
}

async function openWorkspace(browser, endpoint, role) {
  const page = await browser.newPage();
  const tokens = { propose: config.tokens.editor, publish: config.tokens.curator, read: config.tokens.reader };
  await page.addInitScript(input => { if (window === window.top) globalThis.__platformHostConfig = input; }, {
    access: role, token: tokens[role], tenantId: config.tenantId, modelId: config.modelId,
  });
  await page.goto(`${endpoint}/host-test/platform.html`);
  await page.waitForFunction(() => /la-ready|la-error/.test(document.getElementById('log')?.textContent ?? ''));
  const log = await page.locator('#log').textContent();
  assert.match(log, /la-ready/, log);
  return page;
}

async function responseOnClick(page, method, path, status, control) {
  const [response] = await Promise.all([
    page.waitForResponse(item => new URL(item.url()).pathname === path && item.request().method() === method), control.click(),
  ]);
  const body = await response.json();
  assert.equal(response.status(), status, JSON.stringify(body));
  return body;
}

async function editWorkspace(editor, main) {
  const workspace = editor.locator('la-workspace');
  await workspace.getByRole('link', { name: 'Inventory', exact: true }).click();
  await workspace.getByRole('grid').getByRole('link', { name: 'Web shop', exact: true }).press('F2');
  const field = workspace.getByRole('dialog', { name: 'Edit Name', exact: true });
  await field.getByRole('textbox', { name: 'Name', exact: true }).fill(changedName);
  await field.getByRole('button', { name: 'Apply', exact: true }).click();
  await workspace.getByRole('link', { name: /^Review\b/ }).click();
  const review = await responseOnClick(editor, 'POST', `${modelPath}/branches/${main.id}/change-sets`, 201,
    workspace.getByRole('button', { name: 'Submit for review', exact: true }));
  assert.equal(review.authorId, 'editor');
  return review;
}

async function curate(page, review) {
  const workspace = page.locator('la-workspace');
  await workspace.getByRole('link', { name: /^Review\b/ }).click();
  const path = `${modelPath}/reviews/${review.id}`;
  const selector = workspace.getByRole('combobox', { name: 'Review to inspect', exact: true });
  // Workspace reads the list when it opens a version. A review made after that is in it once the list is read again.
  if (await selector.locator(`option[value="${review.id}"]`).count() === 0) {
    await workspace.getByRole('button', { name: 'Refresh reviews', exact: true }).click();
  }
  const [loaded] = await Promise.all([
    page.waitForResponse(item => new URL(item.url()).pathname === path && item.request().method() === 'GET'),
    selector.selectOption(review.id),
  ]);
  assert.equal(loaded.status(), 200);
  await workspace.getByText(review.candidateSha256, { exact: true }).waitFor();
  return responseOnClick(page, 'POST', `${path}/publish`, 201, workspace.getByRole('button', { name: 'Publish', exact: true }));
}

async function publishReview(review) {
  return api(`${modelPath}/reviews/${review.id}/publish`, 'curator', 201, {
    expectedHeadVersion: review.targetVersion, candidateSha256: review.candidateSha256,
  });
}

async function exportVersion(branch, version) {
  const receipt = await api(`${controlModelPath}/branches/${branch.id}/git-publication`, 'git-publisher', 200, {
    expectedHeadVersion: version,
  });
  assert.equal(receipt.versionId, version);
  assert.equal(receipt.gitRef, `refs/heads/${branch.name}`);
  assert.match(receipt.gitCommit, oid);
  assert.match(receipt.gitRepository, alpha);
  const repo = await realpath(resolve(config.outbox, receipt.gitRepository));
  assert(repo.startsWith(`${config.outbox}${sep}`), 'The publication repository left the disposable store');
  assert.equal(await gitText(repo, 'rev-parse', '--verify', receipt.gitRef), receipt.gitCommit);
  return { receipt, repo };
}

async function exercise(browser, workspace, modeller, assets) {
  const seed = await readFile(new URL('../contracts/qualification/branch-interop/shop.trig', import.meta.url));
  const repo = await sourceRepo(seed);
  const seedCommit = await gitText(repo, 'rev-parse', 'refs/heads/main');
  const pin = await api(`${tenantPath}/editing/asset-bundle`, 'fixture', 200);
  assert.equal(pin.sha256, assets.digest, 'The released browser must use the exact server-pinned assets');
  const { main } = await api(`${tenantPath}/editing/models`, 'fixture', 201, {
    modelId: config.modelId, modelIri, trig: seed.toString(), sha256: sha256(seed), assetBundle: pin, gitSeedCommit: seedCommit,
  });
  const working = await api(`${modelPath}/branches`, 'editor', 201, { name: workBranch, fromVersion: main.headVersion });
  const publishedSeed = await exportVersion(main, main.headVersion);
  const problems = [];
  const provider = githubRoute({ modelFile, git, problems, sources: {
    working: { repo, branch: workBranch, writable: true },
    published: { repo: publishedSeed.repo, branch: main.name, writable: false },
  } });

  const editor = await openWorkspace(browser, workspace, 'propose');
  const curator = await openWorkspace(browser, workspace, 'publish');
  const reader = await openWorkspace(browser, workspace, 'read');
  const gram = await openModeller(browser, modeller, 'working', workBranch, modelFile, provider, problems);
  const pullClient = await openModeller(browser, modeller, 'published', main.name, modelFile, provider, problems);
  for (const page of [editor, curator, reader]) page.on('pageerror', error => problems.push(error.message));
  const placement = `${shop}node-payments`;
  const initialX = value(parse(seed), placement, boundsX);
  const edit = await editWorkspace(editor, main);
  assert.equal(edit.state, 'ready');
  const edited = await curate(curator, edit);
  assert.deepEqual(edited.parents, [main.headVersion]);
  console.log(`  ${config.backend}: workspace edit reviewed and published`);

  await movePayments(gram);
  const moved = value(parse(await readModeller(gram)), placement, boundsX);
  assert(moved && moved !== initialX, 'No diagram movement reached la-gram RDF');
  const commit = await saveToGit(gram);
  assert.deepEqual((await gitText(repo, 'rev-list', '--parents', '-1', commit)).split(' '), [commit, seedCommit]);
  const gitRdf = await git(repo, ['cat-file', 'blob', `${commit}:${modelFile}`]);
  assert.equal(value(parse(gitRdf), placement, boundsX), moved);
  const gitReview = await api(`${controlModelPath}/branches/${working.id}/git`, 'git-ingress', 201, {
    gitRef: `refs/heads/${workBranch}`, gitCommit: commit, expectedHeadVersion: working.headVersion,
  });
  assert.equal(gitReview.origin, 'la-gram');
  assert.equal(gitReview.state, 'ready', JSON.stringify(gitReview));
  const ingested = await publishReview(gitReview);
  assert.equal(ingested.gitCommit, commit);
  console.log(`  ${config.backend}: la-gram diagram saved to a native Git commit and ingested`);

  const merge = await api(`${modelPath}/branches/${main.id}/merges`, 'editor', 201, {
    sourceBranchId: working.id, sourceVersion: ingested.id, expectedHeadVersion: edited.id,
  });
  assert.equal(merge.state, 'ready', JSON.stringify(merge));
  assert.equal(merge.baseVersion, main.headVersion);
  const candidate = await api(`${modelPath}/reviews/${merge.id}/rdf`, 'curator', 200);
  assert.equal(sha256(candidate), merge.candidateSha256);
  const final = await curate(curator, merge);
  assert.deepEqual(final.parents, [edited.id, ingested.id]);
  assert.deepEqual(final.assetBundle, pin);
  const revision = await api(`${modelPath}/versions/${final.id}/rdf`, 'reader', 200);
  assert.deepEqual(revision, candidate);

  const { receipt, repo: output } = await exportVersion(main, final.id);
  assert.equal(output, publishedSeed.repo);
  assert.equal(await gitText(output, 'merge-base', publishedSeed.receipt.gitCommit, receipt.gitCommit), publishedSeed.receipt.gitCommit);
  assert.deepEqual(await git(output, ['cat-file', 'blob', `${receipt.gitCommit}:${modelFile}`]), candidate);
  const manifest = async commit => JSON.parse(await git(output, ['cat-file', 'blob', `${commit}:linked-archi-version.json`]));
  assert.deepEqual(await manifest(receipt.gitCommit), final);
  const [, ...parentCommits] = (await gitText(output, 'rev-list', '--parents', '-1', receipt.gitCommit)).split(' ');
  assert.deepEqual((await Promise.all(parentCommits.map(manifest))).map(parent => parent.id), final.parents);
  const mergedQuads = parse(candidate);
  assert.deepEqual([...new Set(mergedQuads.map(quad => quad.graph.value))].sort(), graphRoles.map(role => `${shop}graph/${role}`).sort());
  // Edits can replace the model's current generation pointer. The import activity and its evidence still belong to the history.
  const generatedBy = 'http://www.w3.org/ns/prov#wasGeneratedBy';
  const importedBy = `${shop}shop-fixture-import`;
  const provenance = quad => quad.graph.value === `${shop}graph/provenance`;
  const originalProvenance = canon(parse(seed).filter(quad => provenance(quad) &&
    !(quad.subject.value === modelIri && quad.predicate.value === generatedBy && quad.object.value === importedBy)));
  const generation = mergedQuads.filter(quad => provenance(quad) && quad.subject.value === modelIri && quad.predicate.value === generatedBy);
  assert.equal(generation.length, 1);
  const activity = generation[0].object.value;
  assert.notEqual(activity, importedBy);
  assert.equal(value(mergedQuads.filter(provenance), activity, 'http://www.w3.org/1999/02/22-rdf-syntax-ns#type'), 'http://www.w3.org/ns/prov#Activity');
  const mergedProvenance = new Set(canon(mergedQuads.filter(provenance)));
  assert.deepEqual(originalProvenance.filter(quad => !mergedProvenance.has(quad)), [], 'The merge lost historical provenance');
  assert.equal(value(mergedQuads, placement, boundsX), moved);
  assert.equal(value(mergedQuads, `${shop}web-shop`, namePredicate), changedName);
  assert.equal(await gitText(repo, 'rev-parse', 'refs/heads/main'), seedCommit);
  assert.equal(await gitText(repo, 'rev-parse', `refs/heads/${workBranch}`), commit);
  assert.equal((await api(`${modelPath}/branches/${working.id}`, 'reader', 200)).headVersion, ingested.id);

  // The la-gram reader is already bound to the initial Git release. Exercise its real Pull command.
  await pullModeller(pullClient);
  await pullClient.waitForFunction(({ label, element, predicate }) => window.__LA_GRAM_APP__.components.store.getQuads(
    { termType: 'NamedNode', value: element }, { termType: 'NamedNode', value: predicate },
  ).some(quad => quad.object.value === label), { label: changedName, element: `${shop}web-shop`, predicate: namePredicate });
  assert.deepEqual(canon(parse(await readModeller(pullClient))), canon(mergedQuads));
  const pulledShape = await displayedView(pullClient);
  const work = reader.locator('la-workspace');
  await work.getByRole('button', { name: 'Refresh version', exact: true }).click();
  await work.getByRole('link', { name: 'Inventory', exact: true }).click();
  await work.getByRole('grid').getByRole('link', { name: changedName, exact: true }).waitFor();
  await work.getByRole('link', { name: 'Diagrams', exact: true }).click();
  await work.getByRole('combobox', { name: 'View', exact: true }).selectOption(`${shop}view-service-realization`);
  const refreshedShape = work.locator(`la-gram-diagram-preview .djs-shape[data-element-id="${shop}payments"]`);
  await refreshedShape.waitFor();
  assert.equal(await refreshedShape.getAttribute('transform'), await pulledShape.getAttribute('transform'));
  assert.deepEqual(problems, [], 'Browser or Git transport errors');
  console.log(`PASS ${config.backend} workspace and released la-gram Git edit, review, publication, pull and refresh (${receipt.gitCommit})`);
}

const chrome = '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
const assets = await modellerAssets(config.modeller);
const browser = await chromium.launch({ headless: true,
  executablePath: process.env.BROWSER_EXECUTABLE ?? (existsSync(chrome) ? chrome : undefined) });
const servers = [];
try {
  const backing = await start(0);
  servers.push(backing);
  const hosted = await workspaceHost(backing, assets);
  servers.push(hosted);
  const modeller = await modellerHost(config.modeller);
  servers.push(modeller);
  await exercise(browser, origin(hosted), origin(modeller), assets);
} finally {
  await browser.close();
  for (const server of servers.reverse()) {
    server.closeAllConnections();
    await new Promise(done => server.close(done));
  }
}
