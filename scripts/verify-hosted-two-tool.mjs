import assert from 'node:assert/strict';
import { readFile, writeFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { modellerAssets } from './git-browser-modeller.mjs';
import { createHostedModeller } from './hosted-git-modeller.mjs';
import { button, hostedWorkspaceBrowser, name, readHostedBrowserConfig, sha256 } from './hosted-workspace-browser.mjs';

const config = await readHostedBrowserConfig('Pass the hosted two-tool qualification configuration file');
const require = createRequire(join(config.workspaceRoot, 'package.json'));
const { Parser, Writer } = require('n3');
const { legacyReviewForm, hostPath, launch, get, json, clickApi, inspectReview, openWorkspace, checkPackagedRuntime } =
  hostedWorkspaceBrowser(config);
// Workspace creates a diagram beside its rename, and la-gram has to draw it (E3: hosted W06). The first released
// archive has no view creation: with it the run keeps to the rename.
const viewChecks = legacyReviewForm ? undefined
  : await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'view-creation-checks.mjs')).href);
// With a Studio fixture the run ends on a metamodel set (E3: hosted W08 step 2). An administrator publishes the
// fixture's set for the workspace and puts each model on it; the curator delivers that version to Git; and
// la-gram, opening the delivered file, reads the set's documents at their addresses. Both tools then work on a
// field the set adds.
const authored = config.extension?.publication;
const setChecks = authored &&
  await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'metamodel-set-checks.mjs')).href);
// The steps on the set's type and field, which name them as the set's documents do.
const terms = authored &&
  await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'extension-field-checks.mjs')).href);
const shop = 'https://example.org/acme/shop/';
const modelIri = shop + 'model';
const conformsTo = 'https://meta.linked.archi/core#modelConformsToMetamodel';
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

async function onReview(actor) {
  await actor.review.click();
  await actor.workspace.getByRole('heading', { name: 'Review changes', exact: true }).waitFor();
}

/** Workspace's own Git controls. An archive released before them is driven through the routes they call. */
async function hasGitControls(actor) {
  await onReview(actor);
  const access = await json(actor, actor.modelPath + '/editing-access');
  assert.equal(access.git?.deliver, true, 'The platform offers Git delivery to the curator');
  const panel = actor.workspace.getByRole('heading', { name: 'Git', exact: true });
  return panel.waitFor({ timeout: 5_000 }).then(() => true, () => false);
}

/** Opens a branch in an actor's Workspace. A branch made by another account appears after a refresh. */
async function openBranch(actor, branch, version) {
  const selector = actor.workspace.getByRole('combobox', { name: 'Branch', exact: true });
  if (await selector.inputValue() === branch) return;
  if (await selector.locator(`option[value="${branch}"]`).count() === 0) {
    await button(actor, 'Refresh version').click();
    await selector.locator(`option[value="${branch}"]`).waitFor({ state: 'attached' });
  }
  await Promise.all([
    actor.page.waitForResponse(item => item.url() === config.baseUrl + versionPath(actor, version) + '/rdf' && item.ok()),
    selector.selectOption(branch),
  ]);
}

async function createBranch(actor, model, controls) {
  const path = actor.modelPath + '/branches';
  if (!controls) return post(actor, path, { name: branchName, fromVersion: model.version });
  await button(actor, 'New branch').click();
  await actor.workspace.getByRole('textbox', { name: 'Branch name', exact: true }).fill(branchName);
  const created = await clickApi(actor, button(actor, 'Create branch'), path, 'POST', 201);
  assert.equal(created.name, branchName);
  const selector = actor.workspace.getByRole('combobox', { name: 'Branch', exact: true });
  await actor.page.waitForFunction(([select, id]) => select.value === id, [await selector.elementHandle(), created.id]);
  return created;
}

async function deliver(curator, branch, version, branchLabel, model, controls) {
  const path = branchPath(curator, branch) + '/git-publication';
  let receipt;
  if (controls) {
    await openBranch(curator, branch, version);
    await onReview(curator);
    receipt = await clickApi(curator, button(curator, 'Publish to Git'), path, 'POST', 201);
    await curator.workspace.getByText(`Holds this version, commit ${receipt.gitCommit.slice(0, 12)}.`).waitFor();
    await curator.workspace.getByText(`published/${branchLabel} in `).waitFor();
  } else receipt = await post(curator, path, { expectedHeadVersion: version });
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
  const created = await viewChecks?.createShopDiagram(editor.workspace);
  await editor.review.click();
  const proposal = await clickApi(editor, button(editor, 'Submit for review'),
    branchPath(editor, model.branch) + '/change-sets', 'POST', 201);
  assert.equal(proposal.authorId, author(editor));
  assert.equal(proposal.origin, 'workspace');
  assert.equal(proposal.baseVersion, model.version);
  assert.equal(proposal.state, 'ready');
  return { proposal, created };
}

/** The curator opens a review, compares its candidate and publishes it. `inspect` reads the screen before that. */
async function curate(curator, proposal, inspect) {
  const selector = curator.workspace.getByRole('combobox', { name: 'Branch', exact: true });
  if (await selector.inputValue() !== proposal.branchId) {
    const target = versionPath(curator, proposal.targetVersion) + '/rdf';
    await Promise.all([
      curator.page.waitForResponse(item => item.url() === config.baseUrl + target && item.ok()),
      selector.selectOption(proposal.branchId),
    ]);
  }
  await curator.review.click();
  const path = reviewPath(curator, proposal);
  const inspected = await inspectReview(curator, proposal);
  assert.equal(inspected.candidateSha256, proposal.candidateSha256);
  const reviewed = await bytes(curator, path + '/rdf');
  assert.equal(sha256(reviewed), proposal.candidateSha256);
  await curator.workspace.getByText(proposal.candidateSha256, { exact: true }).waitFor();
  await inspect?.();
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

/** An administrator publishes the fixture's metamodel set from Administration: once, for the workspace. */
async function publishSet(browser, model) {
  // Workspace names a document as the kernel does for a set of files: by its IRI without a local name.
  const documents = await Promise.all(authored.documents.map(async ({ iri, name }) => {
    const buffer = await readFile(join(config.extension.publishedDirectory, name));
    return { name, address: iri.split('#')[0], sha256: sha256(buffer), file: { name, mimeType: 'text/turtle', buffer } };
  }));
  const shown = { metamodel: 'Service operations Metamodel', version: '1.0', manifestIri: authored.manifestIri,
    namespace: authored.namespace, documents };
  const workspacePath = `/api/v1/tenants/${config.tenantId}/workspaces/${authored.workspace}`;
  const workspaceNamespace = `${authored.origin}/meta/${config.tenantId}/${authored.workspace}/`;
  assert.equal(authored.namespace.startsWith(workspaceNamespace), true, 'The fixture\'s set is for this workspace');
  const admin = await openWorkspace(browser, model, 'admin', false);
  try {
    await setChecks.checkNoMetamodelSets(admin.workspace, workspaceNamespace);
    const send = await setChecks.chooseMetamodelSet(admin.workspace, documents.map(document => document.file), shown);
    const created = await clickApi(admin, send, workspacePath + '/asset-bundles', 'POST', 201);
    await setChecks.checkMetamodelSetPublished(admin.workspace, shown);
    assert.equal(created.namespace, authored.namespace);
    assert.deepEqual(admin.errors, []);
    console.log(`PASS hosted Workspace publishes the metamodel set ${created.id} at ${created.namespace}`);
    return { set: { id: created.id, sha256: created.sha256 }, documents };
  } finally {
    await admin.context.close();
  }
}

/**
 * The installation's public origin, as a page of another tool reaches it: the platform answers each request, and
 * the page is given that answer with its headers. `read` lists what was asked for.
 */
function publicOrigin() {
  const read = [];
  const drop = new Set(['host', 'connection', 'content-length', 'accept-encoding']);
  const encoded = new Set(['content-encoding', 'content-length', 'transfer-encoding', 'connection']);
  return {
    read,
    async answer(route, url) {
      if (url.origin !== authored.origin) return false;
      const request = route.request();
      const headers = Object.fromEntries(Object.entries(await request.allHeaders()).filter(([name]) => !drop.has(name) && !name.startsWith(':')));
      const response = await fetch(config.baseUrl + url.pathname + url.search, {
        method: request.method(), headers, redirect: 'manual', signal: AbortSignal.timeout(10_000),
      });
      const allowed = response.headers.get('access-control-allow-origin');
      read.push({ method: request.method(), path: url.pathname + url.search, accept: headers.accept, status: response.status,
        type: response.headers.get('content-type'), allowed });
      // A browser hands a page the answer of another origin only when the answer admits that page. Playwright
      // adds such a header to a fulfilled answer that has none, so an answer the platform did not open fails here.
      if (allowed !== '*' && allowed !== headers.origin) {
        await route.abort('failed');
        return true;
      }
      await route.fulfill({
        status: response.status, body: Buffer.from(await response.arrayBuffer()),
        headers: Object.fromEntries([...response.headers].filter(([name]) => !encoded.has(name))),
      });
      return true;
    },
  };
}

/**
 * la-gram has the metamodel of the set, which it does not bundle: it read each document of the set at its
 * address, and the platform answered each request as Turtle that a page of any origin may read.
 */
async function readsSet(page, origin, documents) {
  await page.waitForFunction(iri => window.__LA_GRAM_APP__.loadedMetamodels().some(item => item.metamodelIri === iri),
    authored.manifestIri).catch(async cause => {
    const loaded = await page.evaluate(() => window.__LA_GRAM_APP__.loadedMetamodels().map(item => item.metamodelIri));
    throw new Error(`la-gram did not load ${authored.manifestIri}: it has ${loaded.join(', ')} and asked for ` +
      JSON.stringify(origin.read), { cause });
  });
  for (const item of origin.read) {
    assert.deepEqual([item.method, item.status, item.accept, item.allowed], ['GET', 200, 'text/turtle', '*'], JSON.stringify(item));
    assert.match(item.type, /^text\/turtle;\s*charset=utf-8$/i);
  }
  assert.deepEqual([...new Set(origin.read.map(item => item.path))].sort(),
    documents.map(document => new URL(document.address).pathname).sort(), 'la-gram read each document of the set at its address');
  // The model keeps the metamodel it had: la-gram has that one and the set's, as the model declares them.
  const { declared, loaded } = await page.evaluate(({ model, predicate }) => ({
    declared: window.__LA_GRAM_APP__.components.store
      .getQuads({ termType: 'NamedNode', value: model }, { termType: 'NamedNode', value: predicate }).map(quad => quad.object.value),
    loaded: window.__LA_GRAM_APP__.loadedMetamodels().map(item => item.metamodelIri),
  }), { model: modelIri, predicate: conformsTo });
  assert.equal(declared.length, 2, `The model declares its metamodel and the set's: ${declared.join(', ')}`);
  assert.deepEqual(declared.filter(iri => !loaded.includes(iri)), [], `la-gram has every metamodel the model declares: ${loaded.join(', ')}`);
}

/**
 * The model, merged and delivered, takes the set its workspace published. The administrator adopts the set in
 * Administration and submits the draft. The curator publishes the review and delivers the version: the file in
 * Git declares the set's metamodel, and its manifest pins the set. la-gram opens that file in a new page and
 * reads each document of the set at its address, where the platform answers anyone: it has the metamodel
 * loaded, with the type the set adds under the set's name for it.
 */
async function adoptSet(browser, backend, model, modeller, { admin, curator }, base, controls, { set, documents }) {
  await setChecks.adoptMetamodelSet(admin.workspace, authored.namespace);
  await setChecks.checkAdoptionDraft(admin.workspace, authored.namespace);
  await admin.workspace.getByRole('textbox', { name: 'Review title', exact: true }).fill('Adopt service operations');
  const proposal = await clickApi(admin, button(admin, 'Submit for review'),
    branchPath(admin, model.branch) + '/change-sets', 'POST', 201);
  assert.equal(proposal.authorId, author(admin));
  assert.equal(proposal.state, 'ready');
  assert.equal(proposal.baseVersion, base.id);
  assert.deepEqual(proposal.assetBundle, set);
  // The curator has this branch open: the review is in its list once the list is read again.
  await onReview(curator);
  await button(curator, 'Refresh reviews').click();
  const adopted = await curate(curator, proposal);
  assert.deepEqual(adopted.version.parents, [base.id]);
  assert.deepEqual(adopted.version.assetBundle, set);
  const declared = quads => quads.filter(quad => quad.subject.value === modelIri && quad.predicate.value === conformsTo)
    .map(quad => quad.object.value);
  assert.equal(declared(parse(adopted.reviewed)).includes(authored.manifestIri), true, 'The version declares the metamodel of the set');

  const delivery = await deliver(curator, model.branch, adopted.version.id, 'main', model, controls);
  const held = await modeller.readPublication(delivery);
  assert.deepEqual(held.trig, adopted.reviewed);
  assert.deepEqual(held.manifest, adopted.version);
  assert.deepEqual(held.parentManifests, [base]);

  // la-gram has the bundled metamodel and not this one: it asks for the documents where their IRIs say.
  const origin = publicOrigin();
  const page = await modeller.reopenPublication(browser, delivery, origin.answer);
  await readsSet(page, origin, documents);
  // With the set loaded, la-gram writes the model as the platform delivered it, byte for byte.
  assert.equal(await modeller.read(page), held.trig.toString(), 'la-gram writes the delivered file as it is');
  const said = await page.evaluate(type => window.__LA_GRAM_APP__.components.store
    .getQuads({ termType: 'NamedNode', value: type }).map(quad => quad.object.value), authored.typeIri);
  assert.equal(said.includes('Supported application'), true, `la-gram names the type of the set: ${said.join(', ')}`);
  console.log(`PASS ${backend} hosted Workspace puts the model on the published set ${set.id}; Git delivers it ` +
    `(${delivery.gitCommit}) and released la-gram reads the set's ${documents.length} documents at their addresses`);
  return {
    adoption: { reviewId: proposal.id, versionId: adopted.version.id, sha256: adopted.version.sha256, set, publication: delivery,
      metamodel: authored.manifestIri, namespace: authored.namespace, read: origin.read.map(item => item.path) },
    // la-gram's page on the publication, and the version as the platform answers it, for the work that follows.
    reader: page, version: adopted.version,
  };
}

/**
 * The model on the set is then worked on in both tools, through review (E3: a field of a pinned extension in both
 * tools after a reload). In Workspace the administrator makes an element of the type the set adds and gives it the
 * field the set requires; the curator publishes the review and delivers the version. la-gram opens the working
 * branch at that commit and reads the set at its addresses: its Properties panel has the field under the set's
 * name, with the value Workspace gave. la-gram changes the value and saves to Git. Workspace submits that commit,
 * the curator's review names the field as the set does, and the version published from it is la-gram's file on
 * the same pin. A viewer's Workspace, and la-gram reading the publication, then show la-gram's value.
 */
async function shareField(browser, backend, model, modeller, { admin, gitEditor, curator, viewer }, adopted, controls, { set, documents }) {
  assert.equal(controls, true, 'A Workspace that publishes sets has the Git controls');
  const { adoption, reader } = adopted;
  const element = { name: 'Ledger', value: 'Extended', revised: 'Premium' };
  // The names the set gives the field, in its two languages: la-gram and Workspace each choose one.
  const labels = ['Support tier', 'Niveau de support'];
  const bundle = version => config.baseUrl + versionPath(admin, version) + '/asset-bundle';
  const fieldOf = (quads, subject) => quads
    .filter(quad => quad.subject.value === subject && quad.predicate.value === authored.fieldIri).map(quad => quad.object.value);

  // The administrator had the version before the adoption open: after a refresh Workspace has the model on the set.
  await admin.inventory.click();
  const refresh = button(admin, 'Refresh version');
  await Promise.all([
    admin.page.waitForResponse(item => item.url() === bundle(adoption.versionId) && item.ok()),
    refresh.click(),
  ]);
  await refresh.and(admin.workspace.locator('button:enabled')).waitFor();
  await terms.createExtensionElement(admin.workspace, authored.typeIri, authored.fieldIri, element.name, element.value);
  await admin.review.click();
  await admin.workspace.getByRole('textbox', { name: 'Review title', exact: true }).fill('Support of the ledger');
  const addition = await clickApi(admin, button(admin, 'Submit for review'),
    branchPath(admin, model.branch) + '/change-sets', 'POST', 201);
  assert.equal(addition.authorId, author(admin));
  assert.equal(addition.state, 'ready', 'The platform validated the change against the set the version pins');
  assert.equal(addition.baseVersion, adoption.versionId);
  assert.equal('assetBundle' in addition, false, 'A change to a model that is on a set names no set');
  await onReview(curator);
  await button(curator, 'Refresh reviews').click();
  const added = await curate(curator, addition,
    () => terms.checkExtensionElementInReview(curator.workspace, element.name, element.value));
  assert.deepEqual(added.version.parents, [adoption.versionId]);
  assert.deepEqual(added.version.assetBundle, set);
  const iri = parse(added.reviewed)
    .find(quad => quad.predicate.value === prefLabel && quad.object.value === element.name)?.subject.value;
  assert(iri, `The published version has ${element.name}`);
  assert.deepEqual(fieldOf(parse(added.reviewed), iri), [element.value]);
  const delivery = await deliver(curator, model.branch, added.version.id, 'main', model, controls);
  const held = await modeller.readPublication(delivery);
  assert.deepEqual(held.trig, added.reviewed);
  assert.deepEqual(held.manifest, added.version);
  assert.deepEqual(held.parentManifests, [adopted.version]);

  // la-gram works on the branch's working ref, which an editor starts at the delivered commit.
  const worker = await createHostedModeller(config, model);
  try {
    await worker.initializeWorking(delivery);
    const origin = publicOrigin();
    const page = await worker.openWorking(browser, origin.answer);
    await readsSet(page, origin, documents);
    assert.equal(await worker.read(page), held.trig.toString(), 'la-gram writes the delivered file as it is');
    const shown = await worker.property(page, iri, authored.fieldIri);
    await shown.row.getByText(labels[0], { exact: true }).or(shown.row.getByText(labels[1], { exact: true })).waitFor();
    assert.equal(await shown.value.inputValue(), element.value, 'la-gram shows the value Workspace gave');
    await shown.value.fill(element.revised);
    await shown.value.press('Tab');
    assert.deepEqual(fieldOf(parse(await worker.read(page)), iri), [element.revised]);
    const gitCommit = await worker.save(page);
    const working = await worker.readWorking(gitCommit);
    assert.deepEqual(working.parents, [delivery.gitCommit]);
    assert.deepEqual(fieldOf(parse(working.trig), iri), [element.revised]);

    // The Git editor's Workspace was on the other branch. On this one its panel finds the commit and submits it.
    await openBranch(gitEditor, model.branch, added.version.id);
    await onReview(gitEditor);
    await button(gitEditor, 'Refresh Git status').click();
    await gitEditor.workspace.getByText(`Holds commit ${gitCommit.slice(0, 12)}, which is not reviewed yet.`).waitFor();
    const proposal = await clickApi(gitEditor, button(gitEditor, 'Submit Git changes for review'),
      branchPath(gitEditor, model.branch) + '/git', 'POST', 201);
    assert.equal(proposal.authorId, author(gitEditor));
    assert.equal(proposal.origin, 'la-gram');
    assert.equal(proposal.state, 'ready', 'The platform validated the commit against the set the version pins');
    assert.equal(proposal.baseVersion, added.version.id);
    assert.equal(proposal.candidateSha256, sha256(working.trig));
    assert.equal('assetBundle' in proposal, false);
    await onReview(curator);
    await button(curator, 'Refresh reviews').click();
    const revised = await curate(curator, proposal,
      () => terms.checkExtensionFieldInReview(curator.workspace, element.revised, element.value, element.name));
    assert.deepEqual(revised.reviewed, working.trig);
    assert.deepEqual(revised.version.parents, [added.version.id]);
    assert.equal(revised.version.gitCommit, gitCommit);
    assert.deepEqual(revised.version.assetBundle, set);

    // The viewer had the merged version open, on the bundled metamodel. After a refresh its Workspace has read the
    // set for the head, and shows la-gram's value under the set's names.
    await viewer.inventory.click();
    await Promise.all([
      viewer.page.waitForResponse(item => item.url() === bundle(revised.version.id) && item.ok()),
      button(viewer, 'Refresh version').click(),
    ]);
    await terms.checkExtensionField(viewer.workspace, authored.fieldIri, element.revised, element.name);

    // Git is delivered la-gram's file with the platform's manifest, and la-gram reads it back on the publication.
    const publication = await deliver(curator, model.branch, revised.version.id, 'main', model, controls);
    const final = await modeller.readPublication(publication);
    assert.deepEqual(final.trig, working.trig);
    assert.deepEqual(final.manifest, revised.version);
    assert.deepEqual(final.parentManifests, [added.version]);
    await modeller.pull(reader);
    await reader.waitForFunction(({ subject, predicate, value }) => window.__LA_GRAM_APP__.components.store.getQuads(
      { termType: 'NamedNode', value: subject }, { termType: 'NamedNode', value: predicate },
    ).some(quad => quad.object.value === value), { subject: iri, predicate: authored.fieldIri, value: element.revised });
    assert.equal(await modeller.read(reader), working.trig.toString(), 'la-gram reads the published file as it wrote it');
    assert.equal(await (await modeller.property(reader, iri, authored.fieldIri)).value.inputValue(), element.revised);
    await worker.assertHealthy();
    console.log(`PASS ${backend} a field of the set in both tools: hosted Workspace adds ${element.name} with it, ` +
      `released la-gram shows the value and changes it through Git (${gitCommit}), and the reviewed version ` +
      `(${publication.gitCommit}) keeps the pin ${set.sha256}`);
    return {
      iri, name: element.name,
      element: { reviewId: addition.id, versionId: added.version.id, sha256: added.version.sha256, value: element.value, publication: delivery },
      edit: { reviewId: proposal.id, versionId: revised.version.id, sha256: revised.version.sha256, value: element.revised, gitCommit, publication },
    };
  } finally {
    await worker.close();
  }
}

async function run(browser, backend, model, published) {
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

    const controls = await hasGitControls(curator);
    const source = await createBranch(gitEditor, model, controls);
    assert.notEqual(source.id, model.branch);
    assert.equal(source.headVersion, model.version);
    const mainSeed = await deliver(curator, model.branch, model.version, 'main', model, controls);
    const gitSeed = await deliver(curator, source.id, model.version, branchName, model, controls);
    assert.equal(mainSeed.gitCommit, gitSeed.gitCommit, 'Both Git refs start from the same materialized version');
    await modeller.initializeWorking(gitSeed);
    const editorPage = await modeller.openWorking(browser);
    const readerPage = await modeller.openPublication(browser, mainSeed);
    const seedQuads = parse(seedBytes);
    assert.deepEqual(canon(parse(await modeller.read(editorPage))), canon(seedQuads));
    assert.deepEqual(canon(parse(await modeller.read(readerPage))), canon(seedQuads));

    const { proposal: workspaceProposal, created } = await editWorkspace(editor, model);
    const workspace = await curate(curator, workspaceProposal);
    assert.deepEqual(workspace.version.parents, [model.version]);
    assert.deepEqual(workspace.version.graphs, seed.graphs);
    assert.deepEqual(workspace.version.assetBundle, seed.assetBundle);
    assert.equal(value(parse(workspace.reviewed), storefront, prefLabel), renamed);
    const createdView = created && { iri: created.iri, name: viewChecks.createdDiagram.name };
    if (createdView) {
      assert.equal(value(seedQuads, createdView.iri, prefLabel), undefined, 'The seed has no such view');
      assert.equal(value(parse(workspace.reviewed), createdView.iri, prefLabel), createdView.name);
    }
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
    let gitProposal;
    if (controls) {
      // The editor's Workspace is on the new branch: the panel finds the saved commit and submits it.
      await onReview(gitEditor);
      await button(gitEditor, 'Refresh Git status').click();
      await gitEditor.workspace.getByText(`Holds commit ${gitCommit.slice(0, 12)}, which is not reviewed yet.`).waitFor();
      gitProposal = await clickApi(gitEditor, button(gitEditor, 'Submit Git changes for review'),
        branchPath(gitEditor, source.id) + '/git', 'POST', 201);
    } else gitProposal = await post(gitEditor, branchPath(gitEditor, source.id) + '/git', {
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
    if (createdView) assert.equal(value(merged, createdView.iri, prefLabel), createdView.name);
    const publication = await deliver(curator, model.branch, version.id, 'main', model, controls);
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
    if (created) {
      // The diagram made in Workspace went through the merge and Git: both tools draw it where its author saw it.
      await viewChecks.checkShopDiagram(viewer.workspace, created);
      assert.deepEqual(await modeller.drawnView(readerPage, created.iri, viewChecks.createdDiagram.elements), created.placements,
        'la-gram draws the Workspace diagram as Workspace does');
    }
    for (const actor of actors) assert.deepEqual(actor.errors, []);
    await modeller.assertHealthy();

    console.log(`PASS ${backend} hosted Workspace and released la-gram shared review, SSH Git delivery, pull and refresh ` +
      `(${publication.gitCommit}; ${controls ? 'Workspace branch and Git controls' : 'branch and Git routes'}` +
      `${created ? '; Workspace diagram drawn by la-gram' : ''})`);
    let adoption;
    let field;
    if (published) {
      const admin = await open('admin');
      const adopted = await adoptSet(browser, backend, model, modeller, { admin, curator }, version, controls, published);
      adoption = adopted.adoption;
      field = await shareField(browser, backend, model, modeller, { admin, gitEditor, curator, viewer }, adopted, controls, published);
      for (const actor of actors) assert.deepEqual(actor.errors, []);
      await modeller.assertHealthy();
    }
    return {
      versionId: version.id, sha256: version.sha256, workspaceReviewId: workspaceProposal.id, workspaceVersion: workspace.version.id,
      gitControls: controls, gitReviewId: gitProposal.id, sourceBranch: source.id, sourceVersion: ingested.version.id, gitCommit, reviewId: proposal.id, publication,
      ...(createdView ? { createdView } : {}), ...(adoption ? { adoption, field } : {}),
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
  // The sets are the workspace's, which both models are in: published once.
  const published = authored && await publishSet(browser, config.models.git);
  for (const backend of ['git', 'rdf4j']) evidence[backend] = await run(browser, backend, config.models[backend], published);
  await writeFile(config.evidencePath, JSON.stringify(evidence) + '\n');
} finally {
  await browser.close();
}
