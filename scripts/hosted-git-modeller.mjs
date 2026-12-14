import assert from 'node:assert/strict';
import { mkdir, mkdtemp, realpath } from 'node:fs/promises';
import { join } from 'node:path';
import {
  displayedView, drawnView, githubRoute, gitOid, gitRunner, modellerHost,
  movePayments, openModeller, propertyRow, pullModeller, readModeller, saveToGit,
} from './git-browser-modeller.mjs';

const alias = 'fixture';
const localRef = `refs/heads/${alias}`;
const branchName = '[A-Za-z0-9][A-Za-z0-9._-]{0,80}';
const publishedRef = new RegExp(`^refs/heads/published/${branchName}$`);
const workingRef = new RegExp(`^refs/heads/work/${branchName}$`);
const sshName = '[A-Za-z0-9][A-Za-z0-9_.-]*';
const sshHost = '(?:[A-Za-z0-9.-]+|\\[[A-Fa-f0-9:.]+\\])';
const forgeRepository = new RegExp(`^ssh://${sshName}@${sshHost}(?::[0-9]{1,5})?(?:/${sshName})+$`);
const shellWord = value => `'${value.replaceAll("'", "'\\''")}'`;

function providerRepository(model, role, externalForge) {
  assert(['git', 'rdf4j'].includes(model.backend));
  const url = role === 'work' ? model.workUrl : model.publicationUrl;
  if (externalForge) {
    assert(typeof url === 'string' && url.trim() === url && forgeRepository.test(url),
      'A forge repository must be a fixed ssh://user@host/repository URL');
    const uri = new URL(url);
    assert(uri.hostname && uri.port !== '0', 'Invalid forge SSH hostname or port');
    return { url };
  }
  const uri = new URL(url);
  assert.equal(uri.protocol, 'ssh:');
  assert.equal(uri.hostname, '127.0.0.1');
  assert.equal(uri.username, 'git');
  assert(uri.port && !uri.password && !uri.search && !uri.hash);
  assert.equal(uri.pathname, `/${role}-${model.backend}.git`);
  return { url: uri.href, port: uri.port };
}

async function sshCredentials({ editorKey, knownHosts }) {
  const [key, hosts] = await Promise.all([realpath(editorKey), realpath(knownHosts)]);
  assert([key, hosts].every(path => !/["\\\r\n\t%]/.test(path)), 'Unsupported fixture SSH file path');
  return [
    'ssh', '-F', '/dev/null', '-i', key, '-o', `UserKnownHostsFile="${hosts}"`,
    '-o', 'GlobalKnownHostsFile=/dev/null', '-o', 'StrictHostKeyChecking=yes',
    '-o', 'BatchMode=yes', '-o', 'IdentitiesOnly=yes', '-o', 'IdentityAgent=none',
    '-o', 'PreferredAuthentications=publickey', '-o', 'ClearAllForwardings=yes',
    '-o', 'ConnectTimeout=5',
  ].map(shellWord).join(' ');
}

export async function createHostedModeller(config, model) {
  const externalForge = config.git.externalForge === true;
  const work = providerRepository(model, 'work', externalForge);
  const publication = providerRepository(model, 'published', externalForge);
  if (!externalForge) assert.equal(work.port, publication.port);
  const git = gitRunner(await sshCredentials(config.git));
  const gitText = async (repo, ...args) => (await git(repo, args)).toString().trim();
  const modelFile = config.modelFile ?? 'model.trig';
  assert.match(modelFile, /^[A-Za-z0-9][A-Za-z0-9._-]*\.trig$/);
  const folder = await mkdtemp(join(config.folder, 'modeller-'));
  const workRepo = join(folder, 'work');
  const publicationRepo = join(folder, 'publication');
  for (const repo of [workRepo, publicationRepo]) {
    await mkdir(repo);
    await gitText(repo, 'init', '--bare', '--template=', '--initial-branch=empty');
  }

  async function fetchTip(repo, url, remoteRef) {
    await gitText(repo, '-c', 'fetch.fsckObjects=true', 'fetch', '--no-tags', '--no-recurse-submodules',
      '--no-write-fetch-head', '--', url, `+${remoteRef}:${localRef}`);
    const tip = await gitText(repo, 'rev-parse', '--verify', localRef);
    assert.match(tip, gitOid);
    return tip;
  }

  function checkDelivery(delivery) {
    assert.match(delivery.gitCommit, gitOid);
    assert.match(delivery.gitRef, publishedRef);
    assert.match(delivery.workingRef, workingRef);
    assert.equal(delivery.gitRef.replace('/published/', '/work/'), delivery.workingRef);
    assert.equal(delivery.gitRepository, publication.url);
  }

  async function pushWork(commit, expected, ref) {
    await gitText(workRepo, 'push', '--no-follow-tags', `--force-with-lease=${ref}:${expected}`,
      '--', work.url, `${commit}:${ref}`);
    assert.equal(await fetchTip(workRepo, work.url, ref), commit);
  }

  const sources = {};
  const problems = [];
  const pages = [];
  const provider = githubRoute({ sources, problems, modelFile, git });
  const server = await modellerHost(config.modeller);
  const endpoint = `http://127.0.0.1:${server.address().port}`;

  async function open(browser, role, elsewhere) {
    assert(sources[role], `The ${role} ref must be bound before opening la-gram`);
    const page = await openModeller(browser, endpoint, role, alias, modelFile, provider, problems, elsewhere);
    pages.push(page);
    return page;
  }

  async function parentCommits(repo, commit) {
    const [oid, ...parents] = (await gitText(repo, 'rev-list', '--parents', '-1', commit)).split(' ');
    assert.equal(oid, commit);
    return parents;
  }

  return {
    async initializeWorking(delivery) {
      checkDelivery(delivery);
      assert(!sources.working, 'The fixture working ref is already bound');
      const { gitRef, workingRef, gitCommit } = delivery;
      assert.equal(await fetchTip(workRepo, publication.url, gitRef), gitCommit);
      await pushWork(gitCommit, '', workingRef);
      sources.working = {
        repo: workRepo, branch: alias, writable: true,
        refresh: () => fetchTip(workRepo, work.url, workingRef),
        publish: (commit, expected) => pushWork(commit, expected, workingRef),
      };
    },
    /** Opens the working ref in a page. `elsewhere` answers the page's requests to another origin. */
    openWorking: (browser, elsewhere) => open(browser, 'working', elsewhere),
    async openPublication(browser, delivery) {
      checkDelivery(delivery);
      assert(!sources.published, 'The fixture publication ref is already bound');
      const { gitRef, gitCommit } = delivery;
      assert.equal(await fetchTip(publicationRepo, publication.url, gitRef), gitCommit);
      sources.published = {
        repo: publicationRepo, branch: alias, writable: false,
        refresh: () => fetchTip(publicationRepo, publication.url, gitRef),
      };
      return open(browser, 'published');
    },
    /**
     * Opens the publication ref again at a later delivery, in a page of its own. `elsewhere` answers the page's
     * requests to another origin: a metamodel the delivered model declares is read at its address.
     */
    async reopenPublication(browser, delivery, elsewhere) {
      checkDelivery(delivery);
      assert(sources.published, 'The fixture publication ref is not bound');
      assert.equal(await sources.published.refresh(), delivery.gitCommit);
      return open(browser, 'published', elsewhere);
    },
    movePayments, displayedView, drawnView, save: saveToGit, pull: pullModeller, read: readModeller, property: propertyRow,
    async readWorking(commit) {
      assert.match(commit, gitOid);
      assert.equal(await sources.working.refresh(), commit);
      return {
        trig: await git(workRepo, ['cat-file', 'blob', `${commit}:${modelFile}`]),
        parents: await parentCommits(workRepo, commit),
      };
    },
    async readPublication(delivery) {
      checkDelivery(delivery);
      const { gitRef, gitCommit } = delivery;
      assert.equal(await fetchTip(publicationRepo, publication.url, gitRef), gitCommit);
      const parents = await parentCommits(publicationRepo, gitCommit);
      const manifest = async commit => JSON.parse(await git(publicationRepo,
        ['cat-file', 'blob', `${commit}:linked-archi-version.json`]));
      return {
        trig: await git(publicationRepo, ['cat-file', 'blob', `${gitCommit}:${modelFile}`]),
        manifest: await manifest(gitCommit), parents, parentManifests: await Promise.all(parents.map(manifest)),
      };
    },
    assertHealthy() { assert.deepEqual(problems, [], 'la-gram browser or SSH Git fixture errors'); },
    async close() {
      await Promise.allSettled(pages.map(page => page.close()));
      server.closeAllConnections();
      await new Promise(done => server.close(done));
    },
  };
}
