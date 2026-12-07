// Started by qualify-git-browser.py with a fresh backend and private temporary Git paths.
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { existsSync } from 'node:fs';
import { mkdir, readFile, readdir, realpath, writeFile } from 'node:fs/promises';
import { createServer, request } from 'node:http';
import { createRequire } from 'node:module';
import { extname, join, relative, resolve, sep } from 'node:path';
import { pathToFileURL } from 'node:url';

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
const browserToken = 'github_pat_F04_test_only';
const oid = /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/;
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
const gitEnv = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith('GIT_')));
const gitAuthor = 'F04 browser fixture';
const gitEmail = 'f04-qualification@example.org';

async function git(repository, args, input) {
  return new Promise((ok, fail) => {
    const process = spawn('git', ['--no-replace-objects', '-C', repository, ...args], { env: {
      ...gitEnv, GIT_CONFIG_GLOBAL: '/dev/null', GIT_CONFIG_NOSYSTEM: '1', GIT_TERMINAL_PROMPT: '0',
      GIT_AUTHOR_NAME: gitAuthor, GIT_AUTHOR_EMAIL: gitEmail, GIT_COMMITTER_NAME: gitAuthor, GIT_COMMITTER_EMAIL: gitEmail,
    }, stdio: ['pipe', 'pipe', 'pipe'] });
    const stdout = [];
    const stderr = [];
    process.stdout.on('data', bytes => stdout.push(bytes));
    process.stderr.on('data', bytes => stderr.push(bytes));
    process.on('error', fail);
    process.on('close', code => {
      if (code === 0) ok(Buffer.concat(stdout));
      else fail(new Error(`Git ${args[0]} failed: ${Buffer.concat(stderr).toString().trim()}`));
    });
    process.stdin.on('error', fail);
    process.stdin.end(input);
  });
}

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

// Every returned object and every working-branch update comes from the disposable Git stores.
function githubRoute(sources, problems) {
  return async route => {
    const req = route.request();
    const url = new URL(req.url());
    const verb = req.method();
    const headers = {
      'access-control-allow-origin': '*', 'access-control-allow-headers': '*',
      'access-control-allow-methods': 'GET, PUT, OPTIONS', 'content-type': 'application/json',
    };
    const reply = (status, obj) => route.fulfill({ status, headers, body: obj === undefined ? '' : JSON.stringify(obj) });
    if (verb === 'OPTIONS') return reply(204);
    if (verb === 'GET' && url.pathname === '/user') return reply(200, {
      name: gitAuthor, email: gitEmail, login: 'f04-fixture', html_url: 'https://github.com/f04-fixture',
    });
    const matched = decodeURIComponent(url.pathname).match(/^\/repos\/f04\/(working|published)(.*)$/);
    const entry = matched && sources[matched[1]];
    if (!entry) return reply(404, { message: 'Unknown fixture repository' });
    const [, project, path] = matched;
    const { repo, branch, writable } = entry;
    const headRef = `refs/heads/${branch}`;
    const allowed = ref => ref === branch || oid.test(ref);
    try {
      if (path === '' && verb === 'GET') return reply(200, { default_branch: branch });
      if (path === '/branches' && verb === 'GET') return reply(200, [{ name: branch }]);
      if (path === `/branches/${branch}` && verb === 'GET') {
        return reply(200, { commit: { sha: await gitText(repo, 'rev-parse', '--verify', headRef) } });
      }
      if (path === `/contents/${modelFile}` && verb === 'GET') {
        const ref = url.searchParams.get('ref') ?? branch;
        if (!allowed(ref)) return reply(404, { message: 'Unknown model revision' });
        const blob = `${ref === branch ? headRef : ref}:${modelFile}`;
        const [bytes, sha] = await Promise.all([git(repo, ['cat-file', 'blob', blob]), gitText(repo, 'rev-parse', blob)]);
        return reply(200, { type: 'file', encoding: 'base64', content: bytes.toString('base64'), size: bytes.length, sha });
      }
      if (path === `/contents/${modelFile}` && verb === 'PUT') {
        const { sha, content, branch: target, message } = req.postDataJSON();
        if (!writable || target !== branch || (await req.allHeaders()).authorization !== `Bearer ${browserToken}`) {
          return reply(403, { message: 'The fixture publication ref is read-only' });
        }
        const head = await gitText(repo, 'rev-parse', '--verify', headRef);
        if (sha !== await gitText(repo, 'rev-parse', `${head}:${modelFile}`)) return reply(409, { message: 'The file changed' });
        const blob = (await git(repo, ['hash-object', '-w', '--stdin'], Buffer.from(content, 'base64'))).toString().trim();
        const tree = (await git(repo, ['mktree'], `100644 blob ${blob}\t${modelFile}\n`)).toString().trim();
        const commit = await gitText(repo, 'commit-tree', tree, '-p', head, '-m', message);
        await gitText(repo, 'update-ref', headRef, commit, head);
        return reply(200, { content: { sha: blob }, commit: {
          sha: commit, html_url: `https://github.com/f04/${project}/commit/${commit}`,
        } });
      }
      if (path === '/commits' && verb === 'GET') {
        const ref = url.searchParams.get('sha') ?? branch;
        if (!allowed(ref)) return reply(404, { message: 'Unknown history' });
        if ((url.searchParams.get('page') ?? '1') !== '1') return reply(200, []);
        const commits = await gitText(repo, 'log', '--format=%H%x09%P%x09%aI%x09%s', ref, '--', modelFile);
        return reply(200, commits.split('\n').filter(Boolean).map(line => {
          const [sha, parents, date, message] = line.split('\t');
          return { sha, parents: parents.split(' ').filter(Boolean).map(parent => ({ sha: parent })),
            html_url: `https://github.com/f04/${project}/commit/${sha}`, commit: { message, author: { name: gitAuthor, date } } };
        }));
      }
      if (path.startsWith('/compare/') && verb === 'GET') {
        const [a, b] = path.slice('/compare/'.length).split('...');
        if (!a || !b || !allowed(a) || !allowed(b)) return reply(404, { message: 'Unknown comparison' });
        return reply(200, { merge_base_commit: { sha: await gitText(repo, 'merge-base', a, b) } });
      }
      problems.push(`Unsupported browser Git request ${verb} ${path}`);
      return reply(404, { message: 'The test transport does not implement this operation' });
    } catch (error) {
      problems.push(error.message);
      return reply(500, { message: 'Fixture Git operation failed' });
    }
  };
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

async function assetFiles() {
  const root = join(config.modeller, 'assets');
  const assets = new Map();
  async function walk(directory) {
    for (const entry of await readdir(directory, { withFileTypes: true })) {
      const path = join(directory, entry.name);
      if (entry.isDirectory()) await walk(path);
      else {
        assert(entry.isFile(), `Unsupported release asset ${path}`);
        assets.set(relative(root, path).split(sep).join('/'), await readFile(path));
      }
    }
  }
  await walk(root);
  assert(assets.has('core/core-onto.ttl'));
  const files = Object.fromEntries([...assets.keys()].sort().map(path => [path, sha256(assets.get(path))]));
  const digest = sha256(Object.entries(files).map(([path, hash]) => `${path}\t${hash}\n`).join(''));
  return { assets, files, digest };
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

async function modellerHost() {
  return serve(async (req, res) => {
    try {
      const path = decodeURIComponent(new URL(req.url, 'http://127.0.0.1').pathname);
      const file = resolve(config.modeller, `.${path === '/' ? '/index.html' : path}`);
      if (!file.startsWith(`${config.modeller}${sep}`)) return res.writeHead(404).end();
      const body = await readFile(file);
      res.writeHead(200, { 'Content-Type': mime[extname(file)] ?? 'application/octet-stream' }).end(body);
    } catch {
      res.writeHead(404).end();
    }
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

async function openModeller(browser, endpoint, project, branch, provider) {
  const page = await browser.newPage({ viewport: { width: 1600, height: 1000 } });
  await page.route('https://api.github.com/**', provider);
  const url = `https://github.com/f04/${project}/blob/${branch}/${modelFile}`;
  await page.goto(`${endpoint}/index.html?git=${encodeURIComponent(url)}`);
  await page.waitForFunction(iri => window.__LA_GRAM_APP__?.session.modelIri === iri, modelIri);
  return page;
}

async function displayedView(page) {
  await page.evaluate(view => window.__LA_GRAM_APP__.session.openView(view), `${shop}view-service-realization`);
  const shape = page.locator(`.djs-shape[data-element-id="${shop}payments"]`);
  await shape.waitFor();
  return shape;
}

async function movePayments(page) {
  const shape = await displayedView(page);
  const canvas = await page.locator('.la-diagram-host').boundingBox();
  assert(canvas);
  await page.mouse.click(canvas.x + 95, canvas.y + canvas.height - 60, { button: 'right' });
  await page.getByText('Zoom to fit', { exact: true }).click();
  await shape.hover();
  const box = await shape.boundingBox();
  assert(box);
  const x = box.x + box.width / 2;
  const y = box.y + box.height / 2;
  await page.mouse.move(x, y);
  await page.mouse.down();
  await page.mouse.move(x + 40, y + 32, { steps: 8 });
  await page.mouse.up();
}

async function readModeller(page) {
  return page.evaluate(() => window.__LA_GRAM_APP__.saveModel('trig').text);
}

async function saveToGit(page) {
  await page.evaluate(() => { void window.__LA_GRAM_UI__.runCommand({ command: 'module', value: 'git:save' }); });
  const dialog = page.locator('.la-dialog').last();
  await dialog.waitFor();
  await dialog.locator('.la-button.primary').click();
  await page.locator('.la-dialog [name="token"]').fill(browserToken);
  const pending = page.waitForResponse(item => item.url().includes('/contents/') && item.request().method() === 'PUT');
  await page.locator('.la-dialog .la-button.primary').click();
  const response = await pending;
  const data = await response.json();
  assert.equal(response.status(), 200, JSON.stringify(data));
  assert.match(data.commit.sha, oid);
  return data.commit.sha;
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
  await workspace.getByRole('textbox', { name: 'Review ID', exact: true }).fill(review.id);
  const path = `${modelPath}/reviews/${review.id}`;
  await responseOnClick(page, 'GET', path, 200, workspace.getByRole('button', { name: 'Load review', exact: true }));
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
  const provider = githubRoute({
    working: { repo, branch: workBranch, writable: true },
    published: { repo: publishedSeed.repo, branch: main.name, writable: false },
  }, problems);

  const editor = await openWorkspace(browser, workspace, 'propose');
  const curator = await openWorkspace(browser, workspace, 'publish');
  const reader = await openWorkspace(browser, workspace, 'read');
  const gram = await openModeller(browser, modeller, 'working', workBranch, provider);
  const pullClient = await openModeller(browser, modeller, 'published', main.name, provider);
  for (const page of [editor, curator, reader, gram, pullClient]) page.on('pageerror', error => problems.push(error.message));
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
  await pullClient.locator('app-toolbar button[data-menu="file"]').click();
  await pullClient.locator('app-toolbar button[data-submenu="module-git"]').click();
  await pullClient.locator('app-toolbar button[data-value="git:pull"]').press('Enter');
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
const assets = await assetFiles();
const browser = await chromium.launch({ headless: true,
  executablePath: process.env.BROWSER_EXECUTABLE ?? (existsSync(chrome) ? chrome : undefined) });
const servers = [];
try {
  const backing = await start(0);
  servers.push(backing);
  const hosted = await workspaceHost(backing, assets);
  servers.push(hosted);
  const modeller = await modellerHost();
  servers.push(modeller);
  await exercise(browser, origin(hosted), origin(modeller), assets);
} finally {
  await browser.close();
  for (const server of servers.reverse()) {
    server.closeAllConnections();
    await new Promise(done => server.close(done));
  }
}
