import assert from 'node:assert/strict';
import { writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { button, hostedWorkspaceBrowser, name, readHostedBrowserConfig, sha256 } from './hosted-workspace-browser.mjs';

const config = await readHostedBrowserConfig('Pass the pinned Workspace delivery configuration file');
const { legacyReviewForm, hostPath, stagedFile, stagedPath, launch, get, json, clickApi, inspectReview, openWorkspace, checkBundledMetamodel, checkPackagedRuntime } =
  hostedWorkspaceBrowser(config);
const buildPath = `${hostPath}build/${config.package.sha256}/`;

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

async function rename(actor, before, after) {
  await name(actor, before).press('F2');
  const dialog = actor.workspace.getByRole('dialog', { name: 'Edit Name', exact: true });
  await dialog.getByRole('textbox', { name: 'Name', exact: true }).fill(after);
  await dialog.getByRole('button', { name: 'Apply', exact: true }).click();
  await name(actor, after).waitFor();
}

async function qualifyOptionalReview(browser, model, editor, defaultModel) {
  const admin = await openWorkspace(browser, model, 'admin', defaultModel);
  try {
    const access = await json(admin, admin.modelPath + '/editing-access');
    const policyPath = `/api/v1/tenants/${config.tenantId}/workspaces/${access.workspaceId}`;
    const branchResponse = await editor.context.request.post(config.baseUrl + editor.modelPath + '/branches', {
      headers: { [editor.session.csrfHeader]: editor.session.csrfToken },
      data: { name: 'optional-review', fromVersion: model.version },
    });
    assert.equal(branchResponse.status(), 201);
    const branch = await branchResponse.json();
    await admin.workspace.getByRole('link', { name: 'Administration', exact: true }).click();
    const policy = admin.workspace.getByRole('combobox', { name: 'Review policy', exact: true });
    assert.equal(await policy.inputValue(), 'four-eyes');
    const setPolicy = async value => {
      await policy.selectOption(value);
      const updated = await clickApi(admin, button(admin, 'Save review policy'), policyPath, 'PATCH', 200);
      assert.equal(updated.reviewPolicy, value);
    };
    await setPolicy('optional');
    await button(editor, 'Refresh version').click();
    const picker = editor.workspace.getByRole('combobox', { name: 'Branch', exact: true });
    async function switchBranch(id) {
      await Promise.all([
        editor.page.waitForResponse(item => item.url() === config.baseUrl + editor.modelPath + '/branches/' + id && item.ok()),
        picker.selectOption(id),
      ]);
      await picker.and(editor.workspace.locator('select:enabled')).waitFor();
      assert.equal(await picker.inputValue(), id);
    }
    await switchBranch(branch.id);
    await name(editor, 'Payments').waitFor();
    await rename(editor, 'Payments', 'Payments on optional branch');
    await editor.review.click();
    const publication = editor.page.waitForResponse(item =>
      item.url().startsWith(config.baseUrl + editor.modelPath + '/reviews/') &&
      item.url().endsWith('/publish') && item.request().method() === 'POST');
    await button(editor, 'Submit to branch').click();
    const response = await publication;
    assert.equal(response.status(), 201, await response.text());
    assert.equal(response.request().postDataJSON().mode, 'direct');
    const version = await response.json();
    assert.deepEqual(version.parents, [model.version]);
    assert.equal((await json(editor, editor.modelPath + '/branches/' + branch.id)).headVersion, version.id);
    const bytes = await (await get(editor.context.request, editor.modelPath + '/versions/' + version.id + '/rdf')).body();
    assert.equal(sha256(bytes), version.sha256);
    assert(bytes.includes(Buffer.from('"Payments on optional branch"')));
    await setPolicy('four-eyes');
    await editor.inventory.click();
    await button(editor, 'Refresh version').click();
    await switchBranch(model.branch);
    await name(editor, 'Payments').waitFor();
    await editor.review.click();
    assert.equal(await button(editor, 'Submit to branch').count(), 0);
    await editor.inventory.click();
    assert.deepEqual(admin.errors, []);
  } finally { await admin.context.close(); }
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
    if (!legacyReviewForm) await qualifyOptionalReview(browser, model, editor, defaultModel);
    await rename(editor, 'Payments', renamed);
    const diagramChecks = legacyReviewForm ? undefined : await import(
      pathToFileURL(join(config.workspaceRoot, 'scripts/review-diagram-checks.mjs')).href);
    const move = await diagramChecks?.stageShopDiagramMove(editor.workspace);
    await editor.review.click();
    if (!legacyReviewForm) await editor.workspace.getByRole('textbox', { name: 'Review title', exact: true }).fill(renamed);
    const review = await clickApi(editor, button(editor, 'Submit for review'), branch + '/change-sets', 'POST', 201);
    assert.equal(review.state, 'ready');
    assert.equal(review.baseVersion, model.version);
    const reviewPath = `${editor.modelPath}/reviews/${review.id}`;
    const candidate = await get(curator.context.request, reviewPath + '/rdf', 200, 'application/trig');
    const candidateRdf = await candidate.body();
    assert.equal(sha256(candidateRdf), review.candidateSha256);
    assert(candidateRdf.includes(Buffer.from(`"${renamed}"`)));
    await curator.review.click();
    const inspected = await inspectReview(curator, review);
    assert.equal(inspected.id, review.id);
    if (diagramChecks) {
      await curator.workspace.getByRole('heading', { name: 'Changes by element', exact: true }).waitFor();
      await diagramChecks.checkShopDiagramComparison(curator.workspace, move);
    }
    await curator.workspace.getByText(review.candidateSha256, { exact: true }).waitFor();
    const published = await clickApi(curator, button(curator, 'Publish'), reviewPath + '/publish', 'POST', 201);
    assert.deepEqual(published.parents, [model.version]);
    assert.deepEqual(published.assetBundle, seed.assetBundle);
    assert.deepEqual(published.graphs, seed.graphs);
    assert.equal(published.sha256, review.candidateSha256);
    const loadedRdf = await get(viewer.context.request, `${editor.modelPath}/versions/${published.id}/rdf`, 200, 'application/trig');
    assert.deepEqual(await loadedRdf.body(), candidateRdf);
    if (diagramChecks) {
      await curator.inventory.click();
      await name(curator, renamed).waitFor();
      await curator.review.click();
      await inspectReview(curator, review);
      await curator.workspace.getByRole('heading', { name: 'Published', exact: true }).waitFor();
      assert.equal(await button(curator, 'Publish').count(), 0);
      await diagramChecks.checkShopDiagramComparison(curator.workspace, move);
    }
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

const browser = await launch();
try {
  const evidence = {};
  for (const backend of ['git', 'rdf4j']) evidence[backend] = await qualify(browser, backend, config.models[backend]);
  await writeFile(config.evidencePath, JSON.stringify(evidence) + '\n');
} finally {
  await browser.close();
}
