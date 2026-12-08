import assert from 'node:assert/strict';
import { writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { join } from 'node:path';
import { modellerAssets } from './git-browser-modeller.mjs';
import { createHostedModeller } from './hosted-git-modeller.mjs';
import { button, hostedWorkspaceBrowser, name, readHostedBrowserConfig, sha256 } from './hosted-workspace-browser.mjs';

const config = await readHostedBrowserConfig('Pass the hosted two-tool qualification configuration file');
const require = createRequire(join(config.workspaceRoot, 'package.json'));
const { Parser, Writer } = require('n3');
const { hostPath, launch, get, json, clickApi, openWorkspace, checkPackagedRuntime } = hostedWorkspaceBrowser(config);
const shop = 'https://example.org/acme/shop/';
const modelIri = shop + 'model';
const placement = shop + 'node-payments';
const view = shop + 'view-service-realization';
const storefront = shop + 'web-shop';
const boundsX = 'https://meta.linked.archi/core-vis#bounds-x';
const prefLabel = 'http://www.w3.org/2004/02/skos/core#prefLabel';
const generatedBy = 'http://www.w3.org/ns/prov#wasGeneratedBy';
const generatedAt = 'http://www.w3.org/ns/prov#generatedAtTime';
const endedAt = 'http://www.w3.org/ns/prov#endedAtTime';
const modified = 'http://purl.org/dc/terms/modified';
const dateTime = 'http://www.w3.org/2001/XMLSchema#dateTime';
const renamed = 'Updated storefront from hosted Workspace';
const branchName = 'diagram-work';
const trig = 'application/trig';

const parse = bytes => new Parser({ format: 'TriG' }).parse(bytes.toString());
const canon = statements => statements.map(quad => new Writer({ format: 'N-Quads' }).quadsToString([quad])).sort();
const value = (quads, subject, predicate) =>
  quads.find(quad => quad.subject.value === subject && quad.predicate.value === predicate)?.object.value;
const author = ({ session }) => 'oidc-' + sha256(JSON.stringify([session.issuer, session.subject]));
const branchPath = (actor, branch) => actor.modelPath + '/branches/' + branch;
const reviewPath = (actor, review) => actor.modelPath + '/reviews/' + review.id;
const versionPath = (actor, version) => actor.modelPath + '/versions/' + version;

async function post(actor, path, body) {
  const { csrfHeader, csrfToken } = actor.session;
  const response = await actor.context.request.post(config.baseUrl + path, {
    headers: { [csrfHeader]: csrfToken }, data: body, maxRedirects: 0,
  });
  assert.equal(response.status(), 201, `POST ${path}: ${await response.text()}`);
  return response.json();
}

async function bytes(actor, path) {
  return (await get(actor.context.request, path, 200, trig)).body();
}

async function head(actor, branch) {
  return (await json(actor, branchPath(actor, branch))).headVersion;
}

async function deliver(curator, branch, version, branchLabel, model) {
  const receipt = await post(curator, branchPath(curator, branch) + '/git-publication', { expectedHeadVersion: version });
  assert.equal(receipt.versionId, version);
  assert.equal(receipt.gitRepository, model.publicationUrl);
  assert.equal(receipt.gitRef, 'refs/heads/published/' + branchLabel);
  assert.equal(receipt.workingRef, 'refs/heads/work/' + branchLabel);
  assert.match(receipt.gitCommit, /^[0-9a-f]{40}$/);
  return receipt;
}

async function editWorkspace(editor, model) {
  await name(editor, 'Web shop').press('F2');
  const field = editor.workspace.getByRole('dialog', { name: 'Edit Name', exact: true });
  await field.getByRole('textbox', { name: 'Name', exact: true }).fill(renamed);
  await field.getByRole('button', { name: 'Apply', exact: true }).click();
  await name(editor, renamed).waitFor();
  await editor.review.click();
  const proposal = await clickApi(editor, button(editor, 'Submit for review'),
    branchPath(editor, model.branch) + '/change-sets', 'POST', 201);
  assert.equal(proposal.authorId, author(editor));
  assert.equal(proposal.origin, 'workspace');
  assert.equal(proposal.baseVersion, model.version);
  assert.equal(proposal.state, 'ready');
  return proposal;
}

async function curate(curator, proposal) {
  const selector = curator.workspace.getByRole('combobox', { name: 'Branch', exact: true });
  if (await selector.inputValue() !== proposal.branchId) {
    const target = versionPath(curator, proposal.targetVersion) + '/rdf';
    await Promise.all([
      curator.page.waitForResponse(item => item.url() === config.baseUrl + target && item.ok()),
      selector.selectOption(proposal.branchId),
    ]);
  }
  await curator.review.click();
  await curator.workspace.getByRole('textbox', { name: 'Review ID', exact: true }).fill(proposal.id);
  const path = reviewPath(curator, proposal);
  const inspected = await clickApi(curator, button(curator, 'Load review'), path, 'GET', 200);
  assert.equal(inspected.candidateSha256, proposal.candidateSha256);
  const reviewed = await bytes(curator, path + '/rdf');
  assert.equal(sha256(reviewed), proposal.candidateSha256);
  await curator.workspace.getByText(proposal.candidateSha256, { exact: true }).waitFor();
  const version = await clickApi(curator, button(curator, 'Publish'), path + '/publish', 'POST', 201);
  assert.equal(version.sha256, proposal.candidateSha256);
  assert.deepEqual(await bytes(curator, versionPath(curator, version.id) + '/rdf'), reviewed);
  return { version, reviewed };
}

function assertMergedQuads(seed, workspace, git, merged, graphs, moved) {
  const provenance = quad => quad.graph.value === shop + 'graph/provenance';
  const core = quads => new Set(canon(quads.filter(quad => !provenance(quad))));
  const original = core(seed);
  const left = core(workspace);
  const right = core(git);
  const expected = new Set([
    ...[...original].filter(quad => left.has(quad) && right.has(quad)),
    ...[...left, ...right].filter(quad => !original.has(quad)),
  ]);
  // Both edits stamp the model header. DD-27 keeps the later value for this shared field.
  const modelModified = quad => quad.subject.value === modelIri && quad.predicate.value === modified &&
    quad.graph.value === shop + 'graph/model';
  const stamps = [workspace, git].map(quads => {
    const matches = quads.filter(modelModified);
    assert.equal(matches.length, 1, 'Each edit stamps one model modification');
    const stamp = matches[0].object;
    assert.equal(stamp.datatype?.value, dateTime);
    assert(stamp.value.endsWith('Z') && Number.isFinite(Date.parse(stamp.value)), 'Expected a UTC modification time');
    return matches[0];
  });
  const [older, newer] = stamps.sort((a, b) => Date.parse(a.object.value) - Date.parse(b.object.value));
  assert.deepEqual(canon(merged.filter(modelModified)), canon([newer]), 'The model keeps only the later modification time');
  if (older.object.value !== newer.object.value) expected.delete(canon([older])[0]);
  const actual = core(merged);
  assert.deepEqual({
    missing: [...expected].filter(quad => !actual.has(quad)),
    added: [...actual].filter(quad => !expected.has(quad)),
  }, { missing: [], added: [] }, 'The independent changes must preserve all other model RDF');
  assert.deepEqual([...new Set(merged.map(quad => quad.graph.value))].sort(), graphs.map(graph => graph.iri).sort());
  assert.equal(value(merged, storefront, prefLabel), renamed);
  assert.equal(value(merged, placement, boundsX), moved);
  const modelProvenance = quad => provenance(quad) && quad.subject.value === modelIri;
  const modelGeneratedAt = quad => modelProvenance(quad) && quad.predicate.value === generatedAt;
  const sourceTimes = [...workspace, ...git].filter(modelGeneratedAt);
  for (const stamp of stamps) {
    assert(sourceTimes.some(quad => quad.object.equals(stamp.object)), 'Each modification has a matching generation timestamp');
  }
  const latest = sourceTimes.find(quad => quad.object.equals(newer.object));
  assert.deepEqual(canon(merged.filter(modelGeneratedAt)), canon([latest]), 'The model keeps only the later generation time');
  const historical = quad => provenance(quad) &&
    !(modelProvenance(quad) && [generatedBy, generatedAt].includes(quad.predicate.value));
  const records = new Set(canon(merged.filter(provenance)));
  const missing = canon([...seed, ...workspace, ...git].filter(historical)).filter(quad => !records.has(quad));
  assert.deepEqual(missing, [], 'The merge lost historical provenance');
  const generation = merged.filter(quad => modelProvenance(quad) && quad.predicate.value === generatedBy);
  assert.equal(generation.length, 1, 'The model has one current generation after the merge');
  assert.equal(value(merged, generation[0].object.value, endedAt), newer.object.value, 'The current generation identifies the later edit');
}

async function run(browser, backend, model) {
  const actors = [];
  const modeller = await createHostedModeller(config, model);
  const open = async role => {
    const actor = await openWorkspace(browser, model, role, backend === 'git');
    actors.push(actor);
    return actor;
  };
  try {
    const editor = await open('editor');
    const gitEditor = await open('git-editor');
    const curator = await open('curator');
    const viewer = await open('viewer');
    const originalPath = versionPath(viewer, model.version) + '/rdf';
    const seedBytes = await bytes(viewer, originalPath);
    const seed = await json(viewer, versionPath(viewer, model.version));
    assert.equal(seed.sha256, model.sha256);
    assert.equal(sha256(seedBytes), model.sha256);
    assert.equal(seed.assetBundle.sha256, model.assetSha256);
    assert.equal(seed.modelIri, modelIri);
    await checkPackagedRuntime(editor, `${hostPath}metamodel/${model.assetSha256}/`);

    const source = await post(gitEditor, gitEditor.modelPath + '/branches', { name: branchName, fromVersion: model.version });
    assert.notEqual(source.id, model.branch);
    assert.equal(source.headVersion, model.version);
    const mainSeed = await deliver(curator, model.branch, model.version, 'main', model);
    const gitSeed = await deliver(curator, source.id, model.version, branchName, model);
    assert.equal(mainSeed.gitCommit, gitSeed.gitCommit, 'Both Git refs start from the same materialized version');
    await modeller.initializeWorking(gitSeed);
    const editorPage = await modeller.openWorking(browser);
    const readerPage = await modeller.openPublication(browser, mainSeed);
    const seedQuads = parse(seedBytes);
    assert.deepEqual(canon(parse(await modeller.read(editorPage))), canon(seedQuads));
    assert.deepEqual(canon(parse(await modeller.read(readerPage))), canon(seedQuads));

    const workspaceProposal = await editWorkspace(editor, model);
    const workspace = await curate(curator, workspaceProposal);
    assert.deepEqual(workspace.version.parents, [model.version]);
    assert.deepEqual(workspace.version.graphs, seed.graphs);
    assert.deepEqual(workspace.version.assetBundle, seed.assetBundle);
    assert.equal(value(parse(workspace.reviewed), storefront, prefLabel), renamed);
    assert.equal(await head(viewer, source.id), model.version, 'Workspace only advances the target branch');

    const initialX = value(seedQuads, placement, boundsX);
    await modeller.movePayments(editorPage);
    const moved = value(parse(await modeller.read(editorPage)), placement, boundsX);
    assert(moved && moved !== initialX, 'The la-gram diagram edit must change the Payments placement');
    const gitCommit = await modeller.save(editorPage);
    const working = await modeller.readWorking(gitCommit);
    assert.deepEqual(working.parents, [gitSeed.gitCommit]);
    const gitQuads = parse(working.trig);
    assert.equal(value(gitQuads, placement, boundsX), moved);
    assert.equal(value(gitQuads, storefront, prefLabel), value(seedQuads, storefront, prefLabel));
    const gitProposal = await post(gitEditor, branchPath(gitEditor, source.id) + '/git', {
      expectedHeadVersion: model.version, gitCommit,
    });
    assert.equal(gitProposal.authorId, author(gitEditor));
    assert.equal(gitProposal.origin, 'la-gram');
    assert.equal(gitProposal.state, 'ready');
    assert.equal(gitProposal.candidateSha256, sha256(working.trig));
    assert.equal(await head(viewer, source.id), model.version, 'Git submission must await review');
    const ingested = await curate(curator, gitProposal);
    assert.deepEqual(ingested.reviewed, working.trig);
    assert.deepEqual(ingested.version.parents, [model.version]);
    assert.equal(ingested.version.gitCommit, gitCommit);
    assert.deepEqual(ingested.version.graphs, seed.graphs);
    assert.deepEqual(ingested.version.assetBundle, seed.assetBundle);
    assert.equal(await head(viewer, model.branch), workspace.version.id, 'Git publication must leave the target branch alone');

    await button(editor, 'Refresh version').click();
    await editor.inventory.click();
    await name(editor, renamed).waitFor();
    await editor.review.click();
    await editor.workspace.getByRole('combobox', { name: 'Merge source', exact: true }).selectOption(source.id);
    const proposal = await clickApi(editor, button(editor, 'Preview merge'), branchPath(editor, model.branch) + '/merges', 'POST', 201);
    assert.equal(proposal.authorId, author(editor));
    assert.equal(proposal.origin, 'merge');
    assert.equal(proposal.state, 'ready');
    assert.equal(proposal.baseVersion, model.version);
    assert.equal(proposal.targetVersion, workspace.version.id);
    assert.equal(proposal.sourceVersion, ingested.version.id);
    assert.equal(await head(viewer, model.branch), workspace.version.id);

    const { version, reviewed } = await curate(curator, proposal);
    assert.deepEqual(version.parents, [workspace.version.id, ingested.version.id]);
    assert.deepEqual(version.graphs, seed.graphs);
    assert.deepEqual(version.assetBundle, seed.assetBundle);
    const merged = parse(reviewed);
    assertMergedQuads(seedQuads, parse(workspace.reviewed), gitQuads, merged, seed.graphs, moved);
    const publication = await deliver(curator, model.branch, version.id, 'main', model);
    const delivered = await modeller.readPublication(publication);
    assert.deepEqual(delivered.trig, reviewed);
    assert.deepEqual(delivered.manifest, version);
    assert.deepEqual(delivered.parentManifests, [workspace.version, ingested.version]);
    assert.deepEqual(await bytes(viewer, originalPath), seedBytes);
    assert.equal(await head(viewer, source.id), ingested.version.id, 'Merge publication leaves the source branch still available');
    assert.equal(await head(viewer, model.branch), version.id);
    assert.deepEqual(await bytes(viewer, versionPath(viewer, ingested.version.id) + '/rdf'), ingested.reviewed);
    assert.deepEqual((await modeller.readWorking(gitCommit)).trig, working.trig);

    await modeller.pull(readerPage);
    await readerPage.waitForFunction(({ label, subject, predicate }) => window.__LA_GRAM_APP__.components.store.getQuads(
      { termType: 'NamedNode', value: subject }, { termType: 'NamedNode', value: predicate },
    ).some(quad => quad.object.value === label), { label: renamed, subject: storefront, predicate: prefLabel });
    assert.deepEqual(canon(parse(await modeller.read(readerPage))), canon(merged));
    const pulled = await modeller.displayedView(readerPage);

    const [reloaded] = await Promise.all([
      viewer.page.waitForResponse(response => response.url() === config.baseUrl + versionPath(viewer, version.id) + '/rdf' && response.ok()),
      button(viewer, 'Refresh version').click(),
    ]);
    assert.deepEqual(await reloaded.body(), delivered.trig, 'Workspace must fetch the exact TriG delivered to the Git reader');
    await viewer.inventory.click();
    await name(viewer, renamed).waitFor();
    await viewer.workspace.getByRole('link', { name: 'Diagrams', exact: true }).click();
    await viewer.workspace.getByRole('combobox', { name: 'View', exact: true }).selectOption(view);
    const refreshed = viewer.workspace.locator(`la-gram-diagram-preview .djs-shape[data-element-id="${shop}payments"]`);
    await refreshed.waitFor();
    assert.equal(await refreshed.getAttribute('transform'), await pulled.getAttribute('transform'));
    for (const actor of actors) assert.deepEqual(actor.errors, []);
    await modeller.assertHealthy();

    console.log(`PASS ${backend} hosted Workspace and released la-gram shared review, SSH Git delivery, pull and refresh (${publication.gitCommit})`);
    return {
      versionId: version.id, sha256: version.sha256, workspaceReviewId: workspaceProposal.id, workspaceVersion: workspace.version.id,
      gitReviewId: gitProposal.id, sourceBranch: source.id, sourceVersion: ingested.version.id, gitCommit, reviewId: proposal.id, publication,
    };
  } finally {
    await modeller.close();
    for (const actor of actors) await actor.context.close();
  }
}

const { digest } = await modellerAssets(config.modeller);
for (const model of Object.values(config.models)) {
  assert.equal(model.assetSha256, digest, 'The released la-gram assets must match the pinned model bundle');
}
const browser = await launch();
try {
  const evidence = {};
  for (const backend of ['git', 'rdf4j']) evidence[backend] = await run(browser, backend, config.models[backend]);
  await writeFile(config.evidencePath, JSON.stringify(evidence) + '\n');
} finally {
  await browser.close();
}
