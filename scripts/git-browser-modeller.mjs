import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { createHash } from 'node:crypto';
import { readFile, readdir, realpath } from 'node:fs/promises';
import { createServer } from 'node:http';
import { extname, join, relative, resolve, sep } from 'node:path';

const author = 'F04 browser fixture';
const email = 'f04-qualification@example.org';
const browserToken = 'github_pat_F04_test_only';
export const gitOid = /^(?:[0-9a-f]{40}|[0-9a-f]{64})$/;
const shop = 'https://example.org/acme/shop/';
const mime = {
  '.html': 'text/html', '.js': 'text/javascript', '.css': 'text/css', '.svg': 'image/svg+xml',
  '.wasm': 'application/wasm', '.json': 'application/json', '.ttl': 'text/turtle',
};

export async function modellerAssets(directory) {
  const root = join(directory, 'assets');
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
  const sha256 = value => createHash('sha256').update(value).digest('hex');
  const files = Object.fromEntries([...assets.keys()].sort().map(path => [path, sha256(assets.get(path))]));
  const digest = sha256(Object.entries(files).map(([path, hash]) => `${path}\t${hash}\n`).join(''));
  return { assets, files, digest };
}

export function gitRunner(sshCommand) {
  const env = {
    ...Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith('GIT_'))),
    GIT_CONFIG_GLOBAL: '/dev/null', GIT_CONFIG_NOSYSTEM: '1', GIT_TERMINAL_PROMPT: '0',
    GIT_AUTHOR_NAME: author, GIT_AUTHOR_EMAIL: email, GIT_COMMITTER_NAME: author, GIT_COMMITTER_EMAIL: email,
    ...(sshCommand && { GIT_SSH_VARIANT: 'ssh', GIT_SSH_COMMAND: sshCommand }),
  };
  const protocol = sshCommand ? ['-c', 'protocol.allow=never', '-c', 'protocol.ssh.allow=always'] : [];
  return (repository, args, input) => new Promise((ok, fail) => {
    const process = spawn('git', ['--no-replace-objects', '-C', repository, ...protocol, ...args], {
      env, stdio: ['pipe', 'pipe', 'pipe'], signal: AbortSignal.timeout(30_000),
    });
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

// The browser uses its normal GitHub-format REST client. Only the fixture owner supplies native Git sources.
export function githubRoute({ sources, problems, modelFile, git }) {
  const gitText = async (repo, ...args) => (await git(repo, args)).toString().trim();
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
      name: author, email, login: 'f04-fixture', html_url: 'https://github.com/f04-fixture',
    });
    const matched = decodeURIComponent(url.pathname).match(/^\/repos\/f04\/(working|published)(.*)$/);
    const entry = matched && sources[matched[1]];
    if (!entry) return reply(404, { message: 'Unknown fixture repository' });
    const [, project, path] = matched;
    const { repo, branch, writable, refresh, publish } = entry;
    const headRef = `refs/heads/${branch}`;
    const allowed = ref => ref === branch || gitOid.test(ref);
    try {
      if (path === '' && verb === 'GET') return reply(200, { default_branch: branch });
      if (path === '/branches' && verb === 'GET') return reply(200, [{ name: branch }]);
      if (path === `/branches/${branch}` && verb === 'GET') {
        await refresh?.();
        return reply(200, { commit: { sha: await gitText(repo, 'rev-parse', '--verify', headRef) } });
      }
      if (path === `/contents/${modelFile}` && verb === 'GET') {
        const ref = url.searchParams.get('ref') ?? branch;
        if (!allowed(ref)) return reply(404, { message: 'Unknown model revision' });
        await refresh?.();
        const blob = `${ref === branch ? headRef : ref}:${modelFile}`;
        const [bytes, sha] = await Promise.all([git(repo, ['cat-file', 'blob', blob]), gitText(repo, 'rev-parse', blob)]);
        return reply(200, { type: 'file', encoding: 'base64', content: bytes.toString('base64'), size: bytes.length, sha });
      }
      if (path === `/contents/${modelFile}` && verb === 'PUT') {
        const { sha, content, branch: target, message } = req.postDataJSON();
        if (!writable || target !== branch || (await req.allHeaders()).authorization !== `Bearer ${browserToken}`) {
          return reply(403, { message: 'The fixture publication ref is read-only' });
        }
        await refresh?.();
        const head = await gitText(repo, 'rev-parse', '--verify', headRef);
        if (sha !== await gitText(repo, 'rev-parse', `${head}:${modelFile}`)) return reply(409, { message: 'The file changed' });
        const blob = (await git(repo, ['hash-object', '-w', '--stdin'], Buffer.from(content, 'base64'))).toString().trim();
        const entries = (await git(repo, ['ls-tree', '-z', head])).toString().split('\0').filter(Boolean)
          .filter(item => item.slice(item.indexOf('\t') + 1) !== modelFile);
        entries.push(`100644 blob ${blob}\t${modelFile}`);
        const tree = (await git(repo, ['mktree', '-z'], entries.join('\0') + '\0')).toString().trim();
        const commit = await gitText(repo, 'commit-tree', tree, '-p', head, '-m', message);
        if (publish) await publish(commit, head);
        else await gitText(repo, 'update-ref', headRef, commit, head);
        return reply(200, { content: { sha: blob }, commit: {
          sha: commit, html_url: `https://github.com/f04/${project}/commit/${commit}`,
        } });
      }
      if (path === '/commits' && verb === 'GET') {
        const ref = url.searchParams.get('sha') ?? branch;
        if (!allowed(ref)) return reply(404, { message: 'Unknown history' });
        if ((url.searchParams.get('page') ?? '1') !== '1') return reply(200, []);
        await refresh?.();
        const commits = await gitText(repo, 'log', '--format=%H%x09%P%x09%aI%x09%s', ref, '--', modelFile);
        return reply(200, commits.split('\n').filter(Boolean).map(line => {
          const [sha, parents, date, message] = line.split('\t');
          return { sha, parents: parents.split(' ').filter(Boolean).map(parent => ({ sha: parent })),
            html_url: `https://github.com/f04/${project}/commit/${sha}`, commit: { message, author: { name: author, date } } };
        }));
      }
      if (path.startsWith('/compare/') && verb === 'GET') {
        const [a, b] = path.slice('/compare/'.length).split('...');
        if (!a || !b || !allowed(a) || !allowed(b)) return reply(404, { message: 'Unknown comparison' });
        await refresh?.();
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

export async function modellerHost(directory) {
  const root = await realpath(directory);
  const server = createServer(async (req, res) => {
    try {
      const path = decodeURIComponent(new URL(req.url, 'http://127.0.0.1').pathname);
      const file = await realpath(resolve(root, `.${path === '/' ? '/index.html' : path}`));
      if (!file.startsWith(`${root}${sep}`)) return res.writeHead(404).end();
      const body = await readFile(file);
      res.writeHead(200, { 'Content-Type': mime[extname(file)] ?? 'application/octet-stream' }).end(body);
    } catch {
      res.writeHead(404).end();
    }
  });
  await new Promise((ok, fail) => server.once('error', fail).listen(0, '127.0.0.1', ok));
  return server;
}

/**
 * Opens the modeller on a model file of the fixture's Git provider. The page reaches its own host and that
 * provider. A request elsewhere is aborted, unless `elsewhere` answers it: it is given the route and the URL,
 * and returns whether it did.
 */
export async function openModeller(browser, endpoint, project, branch, modelFile, provider, problems, elsewhere) {
  const page = await browser.newPage({ viewport: { width: 1600, height: 1000 }, serviceWorkers: 'block' });
  if (problems) page.on('pageerror', error => problems.push(error.message));
  await page.route('**/*', async route => {
    const url = new URL(route.request().url());
    if (url.origin === 'https://api.github.com') return provider(route);
    if (url.origin === endpoint) return route.continue();
    if (elsewhere && await elsewhere(route, url)) return;
    return route.abort();
  });
  const url = `https://github.com/f04/${project}/blob/${branch}/${modelFile}`;
  try {
    await page.goto(`${endpoint}/index.html?git=${encodeURIComponent(url)}`);
    await page.waitForFunction(iri => window.__LA_GRAM_APP__?.session.modelIri === iri, `${shop}model`);
    return page;
  } catch (error) {
    await page.close();
    throw error;
  }
}

export async function displayedView(page) {
  await page.evaluate(view => window.__LA_GRAM_APP__.session.openView(view), `${shop}view-service-realization`);
  const shape = page.locator(`.djs-shape[data-element-id="${shop}payments"]`);
  await shape.waitFor();
  return shape;
}

/** Opens a view in la-gram and reports where it draws each of the given elements. */
export async function drawnView(page, view, elements) {
  if (await page.evaluate(() => window.__LA_GRAM_APP__.session.activeViewIri) !== view) {
    // Another view may show the same elements: wait until none of the shapes drawn before the change is left.
    await page.locator('.djs-shape').evaluateAll(shapes => {
      for (const shape of shapes) shape.setAttribute('data-drawn-before', '');
    });
    await page.evaluate(iri => window.__LA_GRAM_APP__.session.openView(iri), view);
    await page.locator('.djs-shape[data-drawn-before]').first().waitFor({ state: 'detached' });
  }
  const placements = {};
  for (const element of elements) {
    const shape = page.locator(`.djs-shape[data-element-id="${element}"]`);
    await shape.waitFor();
    placements[element] = await shape.getAttribute('transform');
  }
  return placements;
}

export async function movePayments(page) {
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

export function readModeller(page) {
  return page.evaluate(() => window.__LA_GRAM_APP__.saveModel('trig').text);
}

/**
 * la-gram's Properties panel on one concept: the row of a property, found by the property's IRI, and the control
 * that holds its value. The row is there when a shape la-gram has loaded gives the concept that property.
 */
export async function propertyRow(page, concept, predicate) {
  await page.evaluate(iri => {
    window.__LA_GRAM_UI__.showBottomTab('properties');
    window.__LA_GRAM_UI__.selectConcept(iri);
  }, concept);
  const panel = page.locator('property-panel');
  await panel.locator('.vtab[data-tab="properties"]').click();
  const row = panel.locator(`.property-row[data-predicate="${predicate}"]`);
  await row.waitFor();
  return { row, value: row.locator('.property-value') };
}

/** Saves the model to Git and returns the commit. With `again`, the page has saved before and has the access token. */
export async function saveToGit(page, { again = false } = {}) {
  await page.evaluate(() => { void window.__LA_GRAM_UI__.runCommand({ command: 'module', value: 'git:save' }); });
  const dialog = page.locator('.la-dialog').last();
  await dialog.waitFor();
  if (!again) {
    await dialog.locator('.la-button.primary').click();
    await page.locator('.la-dialog [name="token"]').fill(browserToken);
  }
  const pending = page.waitForResponse(item => item.url().includes('/contents/') && item.request().method() === 'PUT');
  await page.locator('.la-dialog .la-button.primary').click();
  const response = await pending;
  const data = await response.json();
  assert.equal(response.status(), 200, JSON.stringify(data));
  assert.match(data.commit.sha, gitOid);
  return data.commit.sha;
}

export async function pullModeller(page) {
  await page.locator('app-toolbar button[data-menu="file"]').click();
  await page.locator('app-toolbar button[data-submenu="module-git"]').click();
  await page.locator('app-toolbar button[data-value="git:pull"]').press('Enter');
}
