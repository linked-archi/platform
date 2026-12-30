import assert from 'node:assert/strict';
import { readFile, writeFile } from 'node:fs/promises';
import { dirname, join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { button, hostedWorkspaceBrowser, name, readHostedBrowserConfig, sha256 } from './hosted-workspace-browser.mjs';

const config = await readHostedBrowserConfig('Pass the pinned Workspace delivery configuration file');
const { hostPath, stagedFile, stagedPath, launch, get, json, clickApi, inspectReview, openWorkspace, checkBundledMetamodel, checkPackagedRuntime } =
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

/**
 * An administrator revokes and restores a member's access to one model in Administration (TEN-04). Members
 * that signed in are named by the address their identity provider verified.
 */
async function qualifyMembers(admin, editor, viewer, model, membersPath) {
  const row = admin.workspace.getByRole('row').filter({ has: admin.page.getByText('viewer', { exact: true }) });
  const access = admin.workspace.getByRole('combobox', { name: `Access to ${model.id}`, exact: true });
  const listed = await json(admin, membersPath);
  const member = listed.members.find(item => item.subject === 'viewer');
  assert.equal(listed.members.find(item => item.self).subject, 'admin');
  await admin.workspace.getByRole('heading', { name: 'Members and access', exact: true }).waitFor();
  await row.getByText(`${model.id} Reads the model. Can: open the model.`).waitFor();

  await button(admin, 'Change viewer@example.test').click();
  await access.selectOption('none');
  const revoked = await clickApi(admin, button(admin, 'Save member'), `${membersPath}/${member.id}`, 'PUT', 200);
  assert.notEqual(revoked.revision, listed.revision);
  await row.getByText(`${model.id} No access.`).waitFor();
  await get(viewer.context.request, viewer.modelPath + '/branches', 404);

  // A change prepared against the earlier list is refused, and one without the session CSRF token as well.
  const stale = { 'If-Match': `"${listed.revision}"`, [admin.session.csrfHeader]: admin.session.csrfToken };
  const refused = await admin.context.request.delete(`${config.baseUrl}${membersPath}/${member.id}`, { headers: stale });
  assert.equal(refused.status(), 412);
  const forged = await admin.context.request.delete(`${config.baseUrl}${membersPath}/${member.id}`,
    { headers: { 'If-Match': `"${revoked.revision}"` } });
  assert.equal(forged.status(), 403);

  await button(admin, 'Change viewer@example.test').click();
  await access.selectOption('read');
  const restored = await clickApi(admin, button(admin, 'Save member'), `${membersPath}/${member.id}`, 'PUT', 200);
  assert.deepEqual(restored.members.find(item => item.subject === 'viewer'), member);
  await get(viewer.context.request, viewer.modelPath + '/branches');

  const administration = editor.workspace.getByRole('link', { name: 'Administration', exact: true });
  assert.equal(await administration.count(), 0);
  await get(editor.context.request, membersPath, 403);

  // An account made administrator while its Workspace is open gets the section when its access is next read,
  // here by opening Review, without reloading the page; and loses it the same way.
  const promotedMember = (await json(admin, membersPath)).members.find(item => item.subject === 'editor');
  const setEditorRole = async role => {
    await button(admin, 'Change editor@example.test').click();
    await admin.workspace.getByRole('combobox', { name: 'Role', exact: true }).selectOption(role);
    return clickApi(admin, button(admin, 'Save member'), `${membersPath}/${promotedMember.id}`, 'PUT', 200);
  };
  const readAccess = () => Promise.all([
    editor.page.waitForResponse(item => item.url() === config.baseUrl + editor.modelPath + '/editing-access' && item.ok()),
    editor.review.click(),
  ]);
  assert.equal((await setEditorRole('administrator')).members.find(item => item.id === promotedMember.id).role, 'administrator');
  await readAccess();
  const [listedByEditor] = await Promise.all([
    editor.page.waitForResponse(item => item.url() === config.baseUrl + membersPath && item.request().method() === 'GET'),
    administration.click(),
  ]);
  assert.equal(listedByEditor.status(), 200);
  assert.equal((await listedByEditor.json()).members.find(item => item.self).subject, 'editor');
  await editor.workspace.getByRole('heading', { name: 'Members and access', exact: true }).waitFor();
  assert.deepEqual((await setEditorRole('editor')).members.find(item => item.id === promotedMember.id), promotedMember);
  await readAccess();
  await administration.waitFor({ state: 'detached' });
  await get(editor.context.request, membersPath, 403);
  await editor.inventory.click();
}

/**
 * An administrator invites an address in Administration and copies the link; the invitee opens it signed out,
 * signs in with that verified address, accepts and lands in Workspace on the model the invitation opens (TEN-04).
 */
async function qualifyInvitation(browser, admin, model, membersPath) {
  const address = 'invitee@example.test';
  const linkField = admin.workspace.getByRole('textbox', { name: 'Invitation link', exact: true });
  const invite = async email => {
    await button(admin, 'Invite by e-mail').click();
    await admin.workspace.getByRole('textbox', { name: 'E-mail address', exact: true }).fill(email);
    await admin.workspace.getByRole('combobox', { name: `Access to ${model.id}`, exact: true }).selectOption('read');
    const listed = await clickApi(admin, button(admin, 'Create invitation link'), `${membersPath}/invitations`, 'POST', 201);
    const link = `${config.baseUrl}/invitations/${listed.created.token}`;
    assert.equal(await linkField.inputValue(), link);
    return { listed, link };
  };

  const { listed, link } = await invite(address);
  const pending = admin.workspace.getByRole('row').filter({ has: admin.page.getByRole('rowheader', { name: address, exact: true }) });
  await pending.getByText(`${model.id} Reads the model. Can: open the model.`).waitFor();
  await admin.context.grantPermissions(['clipboard-read', 'clipboard-write'], { origin: config.baseUrl });
  await button(admin, 'Copy link').click();
  await admin.workspace.getByText('Link copied.', { exact: true }).waitFor();
  assert.equal(await admin.page.evaluate(() => navigator.clipboard.readText()), link);
  await button(admin, 'Done').click();
  assert.equal((await json(admin, membersPath)).invitations.some(item => 'token' in item || 'created' in item), false);

  const context = await browser.newContext({ serviceWorkers: 'block' });
  try {
    const page = await context.newPage();
    const errors = [];
    page.on('pageerror', error => errors.push(error.message));
    page.on('console', message => { if (message.type() === 'error') errors.push(message.text()); });
    const selection = await fetch(config.issuerControlUrl, {
      method: 'POST', headers: { Authorization: `Bearer ${config.issuerControlSecret}` }, body: 'invitee',
      signal: AbortSignal.timeout(10_000), redirect: 'error',
    });
    assert.equal(selection.status, 204, 'Select the OIDC subject invitee');
    const offer = await page.goto(link);
    assert.equal(page.url(), `${config.baseUrl}/invitations/current`, 'The link leads through sign-in to the invitation');
    assert.match(offer.headers()['content-security-policy'] ?? '', /^default-src 'none'/);
    assert.equal(offer.headers()['referrer-policy'], 'no-referrer');
    await page.getByRole('heading', { name: 'Join Architecture', exact: true }).waitFor();
    await page.getByText(`You are signed in as ${address}.`, { exact: true }).waitFor();
    await Promise.all([
      page.waitForURL(url => url.pathname === '/workspace/' && url.searchParams.get('model') === model.id),
      page.getByRole('button', { name: 'Accept the invitation', exact: true }).click(),
    ]);
    await page.getByText('Workspace ready.', { exact: true }).waitFor();
    const session = await (await get(context.request, '/api/v1/session')).json();
    assert.equal(session.subject, 'invitee');
    await get(context.request, `/invitations/${listed.created.token}`, 404, 'text/html');
    assert.deepEqual(errors, []);
  } finally { await context.close(); }

  // The member list names the new member by address, with the sign-in time; the invitation is spent.
  const reloaded = await clickApi(admin, button(admin, 'Reload members'), membersPath, 'GET', 200);
  const joined = reloaded.members.find(item => item.subject === 'invitee');
  assert.equal(joined.email, address);
  assert.equal(joined.role, 'viewer');
  assert(joined.lastSignInAt, 'The invitee sign-in time is recorded');
  assert.equal(reloaded.invitations.length, 0);
  const memberRow = admin.workspace.getByRole('row').filter({ has: admin.page.getByText(address, { exact: true }) });
  await memberRow.locator('time').waitFor();

  // A revoked invitation leaves the list and its link leads nowhere.
  const revoked = await invite('revoked@example.test');
  await button(admin, 'Done').click();
  const invitation = revoked.listed.created.id;
  await button(admin, 'Revoke the invitation for revoked@example.test').click();
  const afterRevoke = await clickApi(admin, button(admin, 'Revoke invitation'), `${membersPath}/invitations/${invitation}`, 'DELETE', 200);
  assert.equal(afterRevoke.invitations.length, 0);
  await get(admin.context.request, `/invitations/${revoked.listed.created.token}`, 404, 'text/html');

  // Leave the workspace as it was for the next backend.
  await button(admin, `Remove ${address}`).click();
  const removed = await clickApi(admin, button(admin, 'Remove member'), `${membersPath}/${joined.id}`, 'DELETE', 200);
  assert.equal(removed.members.some(item => item.subject === 'invitee'), false);
  return { invitation: listed.created.id, member: joined.id };
}

/**
 * An administrator gives a program a key in Administration (TEN-04, PD-23). The key is shown once, reads the model
 * it is granted and changes nothing as a viewer's; revoked, it is refused. The service principal is then removed.
 */
async function qualifyServicePrincipal(admin, model, principalsPath) {
  const principal = 'Delivery check';
  const keyField = admin.workspace.getByRole('textbox', { name: 'Key', exact: true });
  const program = (key, path, init = {}) => fetch(config.baseUrl + path, {
    ...init, headers: { Authorization: `Bearer ${key}`, ...init.headers }, redirect: 'error', signal: AbortSignal.timeout(10_000),
  });
  await admin.workspace.getByRole('heading', { name: 'Service principals', exact: true }).waitFor();
  assert.equal((await json(admin, principalsPath)).servicePrincipals.some(item => item.name === principal), false);

  await button(admin, 'New service principal').click();
  await admin.workspace.getByRole('textbox', { name: 'Name', exact: true }).fill(principal);
  await admin.workspace.getByRole('combobox', { name: 'Role', exact: true }).selectOption('viewer');
  await admin.workspace.getByRole('combobox', { name: `Access to ${model.id}`, exact: true }).selectOption('read');
  await admin.workspace.getByRole('combobox', { name: 'Key lifetime', exact: true }).selectOption('30');
  const listed = await clickApi(admin, button(admin, 'Create and issue a key'), principalsPath, 'POST', 201);
  const { servicePrincipalId, keyId, key } = listed.created;
  assert.match(key, /^lask_[A-Za-z0-9_-]{43}$/);
  const created = listed.servicePrincipals.find(item => item.id === servicePrincipalId);
  assert.equal(created.name, principal);
  assert.equal(created.role, 'viewer');
  assert.deepEqual(created.keys.map(item => [item.id, item.hint]), [[keyId, `lask_…${key.slice(-4)}`]]);

  // Shown once, to copy, and in no later list.
  await admin.workspace.getByRole('heading', { name: `Key for ${principal}`, exact: true }).waitFor();
  assert.equal(await keyField.inputValue(), key);
  const row = admin.workspace.getByRole('row').filter({ has: admin.page.getByText(principal, { exact: true }) });
  await row.getByText(`${model.id} Reads the model. Can: read and export it.`).waitFor();
  await row.getByText('Not used yet', { exact: true }).waitFor();
  await button(admin, 'Copy key').click();
  await admin.workspace.getByText('Key copied.', { exact: true }).waitFor();
  assert.equal(await admin.page.evaluate(() => navigator.clipboard.readText()), key);
  await button(admin, 'Done').click();
  await keyField.waitFor({ state: 'detached' });
  assert.equal(JSON.stringify(await json(admin, principalsPath)).includes(key), false);

  // The program reads the model with its key alone, the exact bytes of the version, and may not change it.
  const version = `${admin.modelPath}/versions/${model.version}`;
  const read = await program(key, version + '/rdf', { headers: { Accept: 'application/trig' } });
  assert.equal(read.status, 200);
  assert.equal(sha256(Buffer.from(await read.arrayBuffer())), model.sha256);
  const write = await program(key, admin.modelPath + '/branches', {
    method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ name: 'program', fromVersion: model.version }),
  });
  assert.equal(write.status, 403);
  const reloaded = await clickApi(admin, button(admin, 'Reload service principals'), principalsPath, 'GET', 200);
  assert(reloaded.servicePrincipals.find(item => item.id === servicePrincipalId).keys[0].lastUsedAt, 'The key use is recorded');
  await row.getByText(/^Last used /).waitFor();

  // A revoked key is refused at once.
  await button(admin, `Revoke key lask_…${key.slice(-4)} of ${principal}`).click();
  const revoked = await clickApi(admin, button(admin, 'Revoke key'), `${principalsPath}/${servicePrincipalId}/keys/${keyId}`, 'DELETE', 200);
  assert.deepEqual(revoked.servicePrincipals.find(item => item.id === servicePrincipalId).keys, []);
  const refused = await program(key, version + '/rdf', { headers: { Accept: 'application/trig' } });
  assert.equal(refused.status, 401);
  assert.equal(refused.headers.get('www-authenticate'), 'Bearer error="invalid_token"');

  // Leave the workspace as it was for the next backend.
  await button(admin, `Remove ${principal}`).click();
  const removed = await clickApi(admin, button(admin, 'Remove and revoke its keys'), `${principalsPath}/${servicePrincipalId}`, 'DELETE', 200);
  assert.equal(removed.servicePrincipals.some(item => item.id === servicePrincipalId), false);
  return { servicePrincipal: servicePrincipalId, key: keyId };
}

async function qualifyOptionalReview(browser, model, editor, viewer, defaultModel) {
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
    await qualifyMembers(admin, editor, viewer, model, policyPath + '/members');
    const invitation = await qualifyInvitation(browser, admin, model, policyPath + '/members');
    const servicePrincipal = await qualifyServicePrincipal(admin, model, policyPath + '/service-principals');
    assert.deepEqual(admin.errors, []);
    return { invitation, servicePrincipal };
  } finally { await admin.context.close(); }
}

/**
 * A model whose versions pin a metamodel bundle of their own, an authored extension of ArchiMate 4.0. The page
 * serves the bundled assets only: Workspace reads the bundle of the open version from the platform, computes
 * its pin and opens the model when that is the version's. It then names the element's type, the group and the
 * field as the extension does, draws the element with the extension's notation in the preview and in the staged
 * editor, finds the draft without the required field in violation, and submits another value, which a curator
 * reviews and publishes with the pin unchanged.
 */
async function qualifyExtension(browser, backend, model, extension) {
  const checks = await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'extension-field-checks.mjs')).href);
  const editor = await openWorkspace(browser, model, 'editor', false);
  const curator = await openWorkspace(browser, model, 'curator', false);
  const viewer = await openWorkspace(browser, model, 'viewer', false);
  try {
    const versionPath = `${editor.modelPath}/versions/${model.version}`;
    const bundlePath = versionPath + '/asset-bundle';
    const seed = await json(viewer, versionPath);
    assert.deepEqual(seed.assetBundle, { id: extension.bundleId, sha256: model.assetSha256 });
    assert.notEqual(model.assetSha256, config.models[backend].assetSha256);

    // The index the platform answers gives the version's pin, computed here as the model codec computes it.
    const index = await (await get(viewer.context.request, bundlePath)).body();
    const listed = JSON.parse(index.toString('utf8')).documents;
    const entries = listed.map(entry => `${entry.iri}\t${entry.path}\t${entry.sha256}\n`).sort().join('');
    assert.equal(sha256(['linked-archi.model-assets/v2', extension.bundleId, sha256(index), entries].join('\n')),
      model.assetSha256);
    await get(viewer.context.request, `${bundlePath}/documents/${'0'.repeat(64)}`, 404);
    // Each browser read the index and the documents of the extension through its session, and nothing else of it.
    for (const actor of [editor, curator, viewer]) {
      assert.equal(sha256(await actor.responses.get(bundlePath).body()), sha256(index));
      const read = [...actor.responses.keys()].filter(path => path.startsWith(bundlePath + '/documents/'));
      assert.deepEqual(read.map(path => path.slice(bundlePath.length + '/documents/'.length)).sort(),
        listed.map(entry => entry.sha256).sort(), 'Workspace read every document of the pinned bundle');
      for (const path of read) assert.equal(sha256(await actor.responses.get(path).body()), path.split('/').at(-1));
    }

    const value = 'Premium';
    await checks.checkExtensionField(viewer.workspace, extension.fieldIri);
    await checks.checkExtensionNotation(editor.workspace, 'https://example.org/acme/shop/payments');
    await checks.replaceRequiredField(editor.workspace, extension.fieldIri, value);
    await editor.review.click();
    await editor.workspace.getByRole('textbox', { name: 'Review title', exact: true }).fill('Support tier of Payments');
    const review = await clickApi(editor, button(editor, 'Submit for review'),
      `${editor.modelPath}/branches/${model.branch}/change-sets`, 'POST', 201);
    assert.equal(review.state, 'ready', 'The platform validated the change against the extension');
    assert.equal(review.baseVersion, model.version);
    await curator.review.click();
    await inspectReview(curator, review);
    await curator.workspace.getByRole('heading', { name: 'Changes by element', exact: true }).waitFor();
    await checks.checkExtensionFieldInReview(curator.workspace, value);
    const published = await clickApi(curator, button(curator, 'Publish'), `${editor.modelPath}/reviews/${review.id}/publish`, 'POST', 201);
    assert.deepEqual(published.parents, [model.version]);
    assert.deepEqual(published.assetBundle, seed.assetBundle);
    // The viewer opened the seed. After its refresh the published version, on the same bundle, shows the new value.
    await viewer.inventory.click();
    const refresh = button(viewer, 'Refresh version');
    await Promise.all([
      viewer.page.waitForResponse(item => item.url() === `${config.baseUrl}${viewer.modelPath}/versions/${published.id}/asset-bundle` && item.ok()),
      refresh.click(),
    ]);
    // The control is disabled while the version opens: enabled again, the session shows the published version.
    await refresh.and(viewer.workspace.locator('button:enabled')).waitFor();
    await checks.checkExtensionField(viewer.workspace, extension.fieldIri, value);
    for (const actor of [editor, curator, viewer]) assert.deepEqual(actor.errors, []);
    console.log(`PASS ${backend} Workspace ${config.package.version} on the pinned bundle ${extension.bundleId} ${model.assetSha256}: ` +
      'extension type, field and notation, staged editor, required-field finding, reviewed publication on the same pin');
    return { reviewId: review.id, versionId: published.id, value };
  } finally {
    for (const actor of [editor, curator, viewer]) await actor.context.close();
  }
}

/**
 * An administrator publishes, in Administration, the metamodel set an authoring tool generated under the address
 * this installation has for the workspace's sets (hosted W08 step 2a). The section says what the chosen files
 * are before anything is sent, and sends them once the administrator has confirmed that anyone may read them.
 * The platform refuses a set its kernel does not load, with its reason on the screen; stores the complete set;
 * answers the same files with the stored set; and keeps what it has when a document comes changed under the
 * version it had, which is no revision (step 2d). Anyone then reads each document at its address, as Workspace
 * named it.
 */
async function qualifyMetamodelSets(browser, model, publication, directory) {
  const checks = await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'metamodel-set-checks.mjs')).href);
  const setsPath = `/api/v1/tenants/${config.tenantId}/workspaces/${publication.workspace}/asset-bundles`;
  const workspaceNamespace = `${publication.origin}/meta/${config.tenantId}/${publication.workspace}/`;
  assert.equal(publication.namespace.startsWith(workspaceNamespace), true);
  // Workspace names a document as the kernel does for a set of files: by its IRI without a local name.
  const documents = await Promise.all(publication.documents.map(async ({ iri, name }) => {
    const buffer = await readFile(join(directory, name));
    const address = iri.split('#')[0];
    return { name, address, iri: address + '#', sha256: sha256(buffer), file: { name, mimeType: 'text/turtle', buffer } };
  }));
  const files = documents.map(document => document.file);
  const shown = { metamodel: 'Service operations Metamodel', version: '1.0', manifestIri: publication.manifestIri,
    namespace: publication.namespace, documents };
  const shapes = documents.find(document => document.iri === publication.shapesIri);
  const manifest = documents.find(document => document.address === publication.manifestIri.split('#')[0]);
  assert(shapes && manifest && documents.length === 5);
  const admin = await openWorkspace(browser, model, 'admin', false);
  const anonymous = await browser.newContext();
  try {
    const access = await json(admin, admin.modelPath + '/editing-access');
    // The administrator publishes sets and writes the whole model. Whether a model can take a set is not said
    // here: the open one is on a bundle of its own, and Workspace offers it none.
    assert.deepEqual(access.assetBundles, { publish: true, adopt: true });
    assert.deepEqual(await json(admin, setsPath), { publish: true, check: true, namespace: workspaceNamespace, bundles: [] });
    await get(anonymous.request, new URL(shapes.address).pathname, 404, 'text/turtle');
    await checks.checkNoMetamodelSets(admin.workspace, workspaceNamespace);

    // Files that are not a set are told before anything is sent.
    await checks.checkMetamodelSetProblems(admin.workspace, files.filter(file => file !== manifest.file),
      ['The files declare no metamodel.']);
    // The platform's kernel decides whether the documents are a metamodel: its reason is shown.
    const incomplete = documents.filter(document => document !== shapes);
    const refused = await clickApi(admin,
      await checks.chooseMetamodelSet(admin.workspace, incomplete.map(document => document.file), { ...shown, documents: incomplete }),
      setsPath, 'POST', 422);
    assert.equal(refused.code, 'invalid_asset_bundle');
    assert.equal(refused.message.includes(publication.shapesIri), true, refused.message);
    await checks.checkMetamodelSetRefused(admin.workspace, refused.message);
    assert.deepEqual((await json(admin, setsPath)).bundles, []);

    const sent = admin.page.waitForRequest(request => request.url() === config.baseUrl + setsPath && request.method() === 'POST');
    const created = await clickApi(admin, await checks.chooseMetamodelSet(admin.workspace, files, shown), setsPath, 'POST', 201);
    // The request holds the files as they are, and says that the administrator confirmed the public reading.
    const request = (await sent).postDataJSON();
    assert.deepEqual(Object.keys(request).sort(), ['documents', 'public']);
    assert.equal(request.public, true);
    assert.deepEqual(request.documents.map(document => [document.iri, document.name, sha256(document.content)]).sort(),
      documents.map(document => [document.iri, document.name, document.sha256]).sort());
    assert.equal(created.id, sha256(documents.map(document => `${document.iri}\t${document.name}\t${document.sha256}\n`).sort().join('')));
    assert.equal(created.namespace, publication.namespace);
    assert.deepEqual(created.metamodels, [{ iri: publication.manifestIri, name: shown.metamodel, version: shown.version }]);
    assert.deepEqual(created.documents.map(document => [document.iri, document.path, document.sha256]).sort(),
      documents.map(document => [document.iri, `${created.id}/${document.name}`, document.sha256]).sort());
    await checks.checkMetamodelSetPublished(admin.workspace, shown);
    assert.deepEqual((await json(admin, setsPath)).bundles, [created]);

    // Anyone reads a document at its address, without a session.
    for (const document of documents) {
      const response = await get(anonymous.request, new URL(document.address).pathname, 200, 'text/turtle');
      assert.equal(sha256(await response.body()), document.sha256);
      assert.match(response.headers()['content-type'], /^text\/turtle;\s*charset=utf-8$/i);
      assert.equal(response.headers()['access-control-allow-origin'], '*');
    }
    await get(anonymous.request, setsPath, 401);

    // The same files again are the stored set. Files for an address that holds a set are its next revision, and
    // a document changed under the version it had is none: the platform keeps what it has and says why (PD-16).
    const repeated = await clickApi(admin,
      await checks.chooseMetamodelSet(admin.workspace, files, { ...shown, latestRevision: 1 }), setsPath, 'POST', 200);
    assert.deepEqual(repeated, created);
    await checks.checkMetamodelSetPublished(admin.workspace, shown, { again: true });
    const changed = files.map(file => file === shapes.file
      ? { ...file, buffer: Buffer.concat([file.buffer, Buffer.from('\n# A later revision.\n')]) } : file);
    const unversioned = await clickApi(admin,
      await checks.chooseMetamodelSet(admin.workspace, changed, { ...shown, latestRevision: 1 }), setsPath, 'POST', 422);
    assert.equal(unversioned.code, 'invalid_asset_bundle');
    assert.equal(unversioned.message.startsWith(`The document ${shapes.name} declares the version IRI ${shapes.address}/1.0.0, `),
      true, unversioned.message);
    await checks.checkMetamodelSetRefused(admin.workspace, unversioned.message);
    assert.deepEqual((await json(admin, setsPath)).bundles, [created]);
    const stored = await get(anonymous.request, new URL(shapes.address).pathname, 200, 'text/turtle');
    assert.equal(sha256(await stored.body()), shapes.sha256);
    await checks.checkAdoptionNotOffered(admin.workspace, publication.namespace);

    // The browser reports the two requests the platform refused, and nothing else.
    assert.deepEqual(admin.errors.map(error => /status of (\d+)/.exec(error)?.[1]), ['422', '422'], admin.errors.join('\n'));
    console.log(`PASS Workspace ${config.package.version} publishes the metamodel set ${created.id} at ${created.namespace}: ` +
      'files named by the kernel, public reading confirmed, kernel refusal shown, same set answered, unversioned change refused');
    return { id: created.id, sha256: created.sha256 };
  } finally {
    await anonymous.close();
    await admin.context.close();
  }
}

/**
 * An administrator puts a model on the set its workspace published (hosted W08 step 2c). The model is on the
 * bundled assets. Adopt, in Administration, opens a draft of it on the set: Workspace reads the set where the
 * workspace keeps it, computes its pin and declares its metamodel in the draft, and sends nothing. Submitted
 * under Review changes, the change set names the set. The review says what publishing it does; a curator
 * publishes it, and the new version pins the set. Workspace then opens that version on the set, and
 * Administration marks the set as the open version's. The model then has what the set adds: an element of the
 * set's type is made, checked against the set's shapes, reviewed under the set's names and published on the pin.
 */
async function qualifyAdoption(browser, backend, model, set, publication) {
  const checks = await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'metamodel-set-checks.mjs')).href);
  const terms = await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'extension-field-checks.mjs')).href);
  const admin = await openWorkspace(browser, model, 'admin', false);
  const curator = await openWorkspace(browser, model, 'curator', false);
  try {
    const setPath = `/api/v1/tenants/${config.tenantId}/workspaces/${publication.workspace}/asset-bundles/${set.id}`;
    const branch = `${admin.modelPath}/branches/${model.branch}`;
    const seedPath = `${admin.modelPath}/versions/${model.version}`;
    const bundled = { id: 'la-gram-bundled', sha256: model.assetSha256 };
    assert.deepEqual((await json(admin, seedPath)).assetBundle, bundled);
    assert.equal(model.assetSha256, config.models[backend].assetSha256);
    // Whoever drafts and writes the whole model may adopt. Administration, where Adopt is, opens for administrators.
    assert.deepEqual((await json(admin, admin.modelPath + '/editing-access')).assetBundles, { publish: true, adopt: true });
    assert.deepEqual((await json(curator, curator.modelPath + '/editing-access')).assetBundles, { publish: false, adopt: true });
    assert.equal(await curator.workspace.getByRole('link', { name: 'Administration', exact: true }).count(), 0);

    await checks.adoptMetamodelSet(admin.workspace, publication.namespace);
    // Workspace read the index and every document of the set through the administrator's session. The pin of the
    // set is computed here as the model codec computes it.
    const index = await (await get(admin.context.request, setPath)).body();
    const listed = JSON.parse(index.toString('utf8')).documents;
    const entries = listed.map(entry => `${entry.iri}\t${entry.path}\t${entry.sha256}\n`).sort().join('');
    assert.equal(sha256(['linked-archi.model-assets/v2', set.id, sha256(index), entries].join('\n')), set.sha256);
    assert.equal(sha256(await admin.responses.get(setPath).body()), sha256(index));
    const read = [...admin.responses.keys()].filter(path => path.startsWith(setPath + '/documents/'));
    assert.deepEqual(read.map(path => path.slice(setPath.length + '/documents/'.length)).sort(),
      listed.map(entry => entry.sha256).sort(), 'Workspace read every document of the set');
    for (const path of read) assert.equal(sha256(await admin.responses.get(path).body()), path.split('/').at(-1));
    // The draft is the browser's: the branch has the version it had, and no review.
    assert.equal((await json(curator, branch)).headVersion, model.version);
    assert.deepEqual((await json(curator, branch + '/reviews')).reviews, []);

    await checks.checkAdoptionDraft(admin.workspace, publication.namespace);
    await admin.workspace.getByRole('textbox', { name: 'Review title', exact: true }).fill('Adopt service operations');
    const sent = admin.page.waitForRequest(request =>
      request.url() === config.baseUrl + branch + '/change-sets' && request.method() === 'POST');
    const review = await clickApi(admin, button(admin, 'Submit for review'), branch + '/change-sets', 'POST', 201);
    assert.deepEqual((await sent).postDataJSON().assetBundle, set);
    assert.equal(review.state, 'ready', 'The platform validated the model against the set it adopts');
    assert.equal(review.baseVersion, model.version);
    assert.deepEqual(review.assetBundle, set);
    // The change declares the metamodel of the set, which the version it changes does not: by its name in the
    // set's namespace, whatever prefix the stored RDF writes it with.
    const reviewPath = `${admin.modelPath}/reviews/${review.id}`;
    const candidate = await (await get(curator.context.request, reviewPath + '/rdf', 200, 'application/trig')).body();
    assert.equal(sha256(candidate), review.candidateSha256);
    const declared = Buffer.from(publication.manifestIri.split(/[#/]/).at(-1));
    assert(declared.length > 0 && candidate.includes(declared), 'The candidate declares the metamodel of the set');
    assert.equal((await (await get(curator.context.request, seedPath + '/rdf', 200, 'application/trig')).body()).includes(declared), false);
    // The draft ended with its submission: the administrator has the version as published, with the review over it.
    await checks.checkAdoptionReview(admin.workspace, publication.namespace);
    assert.equal(await admin.workspace.getByRole('textbox', { name: 'Review title', exact: true }).count(), 0);

    await curator.review.click();
    assert.deepEqual((await inspectReview(curator, review)).assetBundle, set);
    await checks.checkAdoptionReview(curator.workspace, publication.namespace);
    await curator.workspace.getByText(review.candidateSha256, { exact: true }).waitFor();
    const reopened = curator.page.waitForResponse(item =>
      new URL(item.url()).pathname.startsWith(admin.modelPath + '/versions/') && item.url().endsWith('/asset-bundle') && item.ok());
    const published = await clickApi(curator, button(curator, 'Publish'), reviewPath + '/publish', 'POST', 201);
    assert.deepEqual(published.parents, [model.version]);
    assert.deepEqual(published.assetBundle, set);
    assert.equal(published.sha256, review.candidateSha256);
    assert.deepEqual((await json(curator, seedPath)).assetBundle, bundled);
    // The curator's Workspace opens the version it published, and reads the set for it.
    const bundlePath = `${admin.modelPath}/versions/${published.id}/asset-bundle`;
    assert.equal(new URL((await reopened).url()).pathname, bundlePath);

    // The administrator had the earlier version open. After its refresh Workspace has read the bundle of the new
    // version, which is the set, and shows the version on it.
    await admin.inventory.click();
    const refresh = button(admin, 'Refresh version');
    await Promise.all([
      admin.page.waitForResponse(item => item.url() === config.baseUrl + bundlePath && item.ok()),
      refresh.click(),
    ]);
    await refresh.and(admin.workspace.locator('button:enabled')).waitFor();
    assert.equal(sha256(await admin.responses.get(bundlePath).body()), sha256(index));
    await name(admin, 'Payments').waitFor();
    // A model takes one set: the section marks it and offers the model no other.
    await checks.checkMetamodelSetPinned(admin.workspace, publication.namespace);

    // The model has what the set adds. The administrator makes an element of the set's type, which Inventory
    // offers under the set's name for it, and gives it the field the set requires. The change names no set.
    const element = { name: 'Ledger', value: 'Extended' };
    await terms.createExtensionElement(admin.workspace, publication.typeIri, publication.fieldIri, element.name, element.value);
    await admin.review.click();
    await admin.workspace.getByRole('textbox', { name: 'Review title', exact: true }).fill('Support of the ledger');
    const next = admin.page.waitForRequest(request =>
      request.url() === config.baseUrl + branch + '/change-sets' && request.method() === 'POST');
    const addition = await clickApi(admin, button(admin, 'Submit for review'), branch + '/change-sets', 'POST', 201);
    assert.equal('assetBundle' in (await next).postDataJSON(), false, 'A change to a model that is on a set names no set');
    assert.equal(addition.state, 'ready', 'The platform validated the change against the set the version pins');
    assert.equal(addition.baseVersion, published.id);
    assert.equal('assetBundle' in addition, false);
    // The curator has the version on the set open: the review names the type and the field as the set does.
    await curator.inventory.click();
    await curator.review.click();
    await inspectReview(curator, addition);
    await curator.workspace.getByRole('heading', { name: 'Changes by element', exact: true }).waitFor();
    await terms.checkExtensionElementInReview(curator.workspace, element.name, element.value);
    const added = await clickApi(curator, button(curator, 'Publish'), `${admin.modelPath}/reviews/${addition.id}/publish`, 'POST', 201);
    assert.deepEqual(added.parents, [published.id]);
    assert.deepEqual(added.assetBundle, set);
    assert.equal(added.sha256, addition.candidateSha256);
    // A member who opens the model now reads the set for its head, and the element as the set describes it.
    const viewer = await openWorkspace(browser, model, 'viewer', false);
    try {
      assert.equal(sha256(await viewer.responses.get(`${viewer.modelPath}/versions/${added.id}/asset-bundle`).body()), sha256(index));
      await terms.checkExtensionField(viewer.workspace, publication.fieldIri, element.value, element.name);
      assert.deepEqual(viewer.errors, []);
    } finally {
      await viewer.context.close();
    }
    for (const actor of [admin, curator]) assert.deepEqual(actor.errors, []);
    console.log(`PASS ${backend} Workspace ${config.package.version} adopts the metamodel set ${set.id} on ${model.id}: ` +
      'draft on the set from Administration, change set that names the set, review that says so, published version on the pin ' +
      `${set.sha256}, then an element of the set's type with its required field, reviewed and published on the same pin`);
    return { reviewId: review.id, versionId: published.id,
      element: { reviewId: addition.id, versionId: added.id, name: element.name, value: element.value } };
  } finally {
    for (const actor of [admin, curator]) await actor.context.close();
  }
}

/** The version IRI a generated document declares, as the URL it is answered at, or none for a document without one. */
function versionUrl(text) {
  const declared = /owl:versionIRI\s+<([^>]+)>/.exec(text)?.[1];
  return declared && declared.replace(/#$/, '');
}

/**
 * An administrator publishes, in Administration, the next revision of the set at its address (hosted W08 step
 * 2d): the documents' next version, which names the support tier otherwise and adds an optional field for the
 * support hours. The section says which revision the files become before anything is sent, and lists both
 * revisions once the platform holds the second; checked with the kernel the platform runs, each loads. Anyone then
 * reads the latest revision at a document's address, and each revision at the version IRIs of its documents.
 */
async function qualifyRevision(browser, model, publication, directory, first) {
  const checks = await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'metamodel-set-checks.mjs')).href);
  const setsPath = `/api/v1/tenants/${config.tenantId}/workspaces/${publication.workspace}/asset-bundles`;
  const read = async (folder, { iri, name }) => {
    const buffer = await readFile(join(folder, name));
    const address = iri.split('#')[0];
    return { name, address, iri: address + '#', sha256: sha256(buffer), version: versionUrl(buffer.toString('utf8')),
      file: { name, mimeType: 'text/turtle', buffer } };
  };
  const earlier = await Promise.all(publication.documents.map(document => read(directory, document)));
  const documents = await Promise.all(publication.documents.map(document =>
    read(join(dirname(directory), publication.revisions.later), document)));
  // Each document that declares a version has a new one; the taxonomy declares none.
  assert.deepEqual(documents.map(document => document.version && document.version.slice(document.address.length)),
    earlier.map(document => document.version && '/1.1.0'));
  assert.equal(documents.filter(document => document.version).length, 4);
  const shown = { metamodel: 'Service operations Metamodel', version: '1.0', manifestIri: publication.manifestIri,
    namespace: publication.namespace, documents };
  const admin = await openWorkspace(browser, model, 'admin', false);
  const anonymous = await browser.newContext();
  try {
    await checks.openMetamodelSets(admin.workspace);
    const created = await clickApi(admin, await checks.chooseMetamodelSet(admin.workspace, documents.map(document => document.file),
      { ...shown, latestRevision: 1 }), setsPath, 'POST', 201);
    assert.equal(created.namespace, publication.namespace);
    assert.equal(created.revision, 2);
    assert.deepEqual(created.metamodels, [{ iri: publication.manifestIri, name: shown.metamodel, version: shown.version }]);
    assert.deepEqual(created.documents.map(document => [document.iri, document.sha256]).sort(),
      documents.map(document => [document.iri, document.sha256]).sort());
    await checks.checkMetamodelSetPublished(admin.workspace, shown, { revision: 2 });
    const listed = await json(admin, setsPath);
    assert.deepEqual(listed.bundles.map(bundle => [bundle.id, bundle.revision]), [[first.id, 1], [created.id, 2]]);
    assert.equal(listed.check, true);

    // The administrator checks both revisions with the kernel the platform runs: one set at a time, each loads, and
    // the check stores nothing.
    await checks.checkMetamodelSetsLoad(admin.workspace, publication.namespace, [1, 2]);
    const answers = await Promise.all([first.id, created.id].map(id => {
      const answer = admin.responses.get(`${setsPath}/${id}/check`);
      assert(answer, `The Workspace checked ${id}`);
      return answer.json();
    }));
    assert.deepEqual(answers.map(({ id, loads }) => [id, loads]), [[first.id, true], [created.id, true]]);
    for (const answer of answers) {
      assert.deepEqual(Object.keys(answer).sort(), ['bundledAssetsSha256', 'id', 'loads']);
      assert.match(answer.bundledAssetsSha256, /^[a-f0-9]{64}$/);
    }
    assert.deepEqual((await json(admin, setsPath)).bundles, listed.bundles);

    // Anyone reads the latest revision at a document's address, and each revision at its documents' version IRIs.
    for (const [index, document] of documents.entries()) {
      const latest = await get(anonymous.request, new URL(document.address).pathname, 200, 'text/turtle');
      assert.equal(sha256(await latest.body()), document.sha256);
      for (const revision of [earlier[index], document].filter(item => item.version)) {
        const versioned = await get(anonymous.request, new URL(revision.version).pathname, 200, 'text/turtle');
        assert.equal(sha256(await versioned.body()), revision.sha256, revision.version);
      }
    }
    assert.deepEqual(admin.errors, []);
    console.log(`PASS Workspace ${config.package.version} publishes revision 2 of ${created.namespace} as ${created.id}: ` +
      'the revision told before sending, both revisions listed and each loading with the platform\'s kernel, the latest ' +
      'at each address and each at its version IRIs');
    return { id: created.id, sha256: created.sha256, revision: created.revision };
  } finally {
    await anonymous.close();
    await admin.context.close();
  }
}

/**
 * An administrator moves a model on revision 1 of the set to revision 2 (hosted W08 step 2d). Use this revision,
 * in Administration, opens a draft of the head of its branch on revision 2: Workspace reads the revision where the
 * workspace keeps it and changes nothing in the model. Review changes says what the move changes in the forms.
 * Submitted, the change set names revision 2 and changes no statement, and the review says so to its author and to
 * a curator, who publishes it. The new version pins revision 2 and has the RDF of the version before it.
 * Workspace then opens it on revision 2, and Administration marks that revision and offers to move back.
 */
async function qualifyMove(browser, backend, model, revision, publication, adoption) {
  const checks = await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'metamodel-set-checks.mjs')).href);
  const admin = await openWorkspace(browser, model, 'admin', false);
  const curator = await openWorkspace(browser, model, 'curator', false);
  try {
    const branch = `${admin.modelPath}/branches/${model.branch}`;
    const head = adoption.element.versionId;
    const pin = { id: revision.id, sha256: revision.sha256 };
    const setPath = `/api/v1/tenants/${config.tenantId}/workspaces/${publication.workspace}/asset-bundles/${revision.id}`;
    // Revision 2 names the support tier otherwise and adds an optional field to the form of the set's type.
    const forms = ['Supported application: Support hours is added to the form.',
      'Supported application: Support tier is now named Support level.'];
    assert.equal((await json(admin, branch)).headVersion, head);
    assert.notDeepEqual((await json(admin, `${admin.modelPath}/versions/${head}`)).assetBundle, pin);

    await checks.moveToRevision(admin.workspace, publication.namespace, 1, 2);
    // Workspace read the index of the revision through the administrator's session, and the draft is the browser's.
    const index = await (await get(admin.context.request, setPath)).body();
    assert.equal(sha256(await admin.responses.get(setPath).body()), sha256(index));
    assert.equal((await json(curator, branch)).headVersion, head);

    await checks.checkMoveDraft(admin.workspace, publication.namespace, 1, 2, forms);
    await admin.workspace.getByRole('textbox', { name: 'Review title', exact: true }).fill('Move to revision 2');
    const sent = admin.page.waitForRequest(request =>
      request.url() === config.baseUrl + branch + '/change-sets' && request.method() === 'POST');
    const review = await clickApi(admin, button(admin, 'Submit for review'), branch + '/change-sets', 'POST', 201);
    // The change set names the revision as the workspace's list gives it, and changes no statement.
    const body = (await sent).postDataJSON();
    assert.deepEqual(body.assetBundle, pin);
    assert.deepEqual([body.removed.trig, body.added.trig], ['', '']);
    assert.equal(review.state, 'ready', 'The platform validated the model against the revision it moves to');
    assert.equal(review.baseVersion, head);
    assert.deepEqual(review.assetBundle, pin);
    await checks.checkMoveReview(admin.workspace, publication.namespace, 1, 2, forms);

    await curator.review.click();
    assert.deepEqual((await inspectReview(curator, review)).assetBundle, pin);
    await checks.checkMoveReview(curator.workspace, publication.namespace, 1, 2, forms);
    const published = await clickApi(curator, button(curator, 'Publish'), `${admin.modelPath}/reviews/${review.id}/publish`, 'POST', 201);
    assert.deepEqual(published.parents, [head]);
    assert.deepEqual(published.assetBundle, pin);
    // A move rewrites no statement: the new version has the RDF of the one before it.
    assert.equal(published.sha256, (await json(curator, `${admin.modelPath}/versions/${head}`)).sha256);

    // The administrator had the version before the move open. After its refresh Workspace has read the bundle of
    // the new version, which is revision 2, and Administration marks that revision and offers revision 1.
    const bundlePath = `${admin.modelPath}/versions/${published.id}/asset-bundle`;
    await admin.inventory.click();
    const refresh = button(admin, 'Refresh version');
    await Promise.all([
      admin.page.waitForResponse(item => item.url() === config.baseUrl + bundlePath && item.ok()),
      refresh.click(),
    ]);
    await refresh.and(admin.workspace.locator('button:enabled')).waitFor();
    assert.equal(sha256(await admin.responses.get(bundlePath).body()), sha256(index));
    await name(admin, 'Payments').waitFor();
    await checks.checkMetamodelSetPinned(admin.workspace, publication.namespace, { revision: 2, others: [1] });
    for (const actor of [admin, curator]) assert.deepEqual(actor.errors, []);
    console.log(`PASS ${backend} Workspace ${config.package.version} moves ${model.id} to revision 2 of ${publication.namespace}: ` +
      'draft on the revision from Administration, form changes in review, change set of the pin alone, ' +
      `published version on ${revision.sha256} with the RDF of the version before it`);
    return { reviewId: review.id, versionId: published.id };
  } finally {
    for (const actor of [admin, curator]) await actor.context.close();
  }
}

/**
 * The editor opens another model from the list behind the model's name in the top bar (PD-27). The list has the models
 * of the editor's two workspaces, by the names that the models give themselves. With unsaved work, the browser asks
 * before it leaves the page: the editor first stays, with the draft, and then leaves. The other model is in the other
 * store and on another metamodel. The list on its page leads back to the first model.
 */
async function qualifyModelList(browser, model, other) {
  const checks = await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'model-list-checks.mjs')).href);
  const editor = await openWorkspace(browser, model, 'editor', true);
  const { page, workspace } = editor;
  const shop = 'Acme online shop';
  const shops = [config.models, config.extension?.models, config.extension?.adopting]
    .flatMap(models => Object.values(models ?? {})).concat(config.extension?.imported ?? []).map(item => item.id).sort();
  const listed = opened => [
    { workspace: 'Architecture', models: shops.map(id => ({ name: shop, id, open: id === opened })) },
    { workspace: other.workspace, models: [{ name: other.name, id: other.id, open: other.id === opened }] },
  ];
  // Clicks the other model while the page has unsaved work, and gives the browser's question that answer.
  const chooseWithDraft = answer => Promise.all([
    page.waitForEvent('dialog').then(async question => {
      const type = question.type();
      await question[answer]();
      assert.equal(type, 'beforeunload');
    }),
    checks.chooseModel(workspace, other.id),
  ]);
  const opened = async (id, element) => {
    await page.waitForURL(url => url.pathname === hostPath && url.searchParams.get('tenant') === config.tenantId &&
      url.searchParams.get('model') === id);
    await page.getByText('Workspace ready.', { exact: true }).waitFor();
    await editor.inventory.click();
    await name(editor, element).waitFor();
  };
  try {
    const drafted = 'Payments in a draft';
    await rename(editor, 'Payments', drafted);
    await checks.openModelList(workspace, shop);
    assert.deepEqual(await checks.readModelList(workspace), listed(model.id));
    await chooseWithDraft('dismiss');
    await checks.closeModelList(workspace);
    await name(editor, drafted).waitFor();
    assert.equal(new URL(page.url()).search, '', 'The page of the first model is still open');

    await checks.openModelList(workspace, shop);
    await chooseWithDraft('accept');
    await opened(other.id, other.element);
    await checks.openModelList(workspace, other.name);
    assert.deepEqual(await checks.readModelList(workspace), listed(other.id));
    // The browser asks nothing this time, because this page has no unsaved work. The draft went with the first page.
    await checks.chooseModel(workspace, model.id);
    await opened(model.id, 'Payments');
    assert.deepEqual(editor.errors, []);
    console.log(`PASS Workspace ${config.package.version} lists the ${shops.length + 1} models of two workspaces by their own names, ` +
      'opens another one and comes back, and the browser asks first when there is unsaved work');
  } finally {
    await editor.context.close();
  }
}

/**
 * An administrator adds models in Administration (PD-29): one from a file, and an empty one on the workspace's published
 * metamodel set. A file with a blank node is refused before anything is sent. The answer to the second addition is lost
 * after the platform stored the model, and sending the form again adds nothing more. An editor then opens the model from
 * the file, and does not see the one that only the administrator can open.
 */
async function qualifyAddition(browser, model, namespace) {
  const checks = await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'model-addition-checks.mjs')).href);
  const shop = await readFile(join(config.workspaceRoot,
    'node_modules/@linked.archi/kernel/fixtures/interoperability/shop-seed.ttl'), 'utf8');
  const file = text => ({ name: 'shop.ttl', mimeType: 'text/turtle', buffer: Buffer.from(text) });
  const modelsPath = `/api/v1/tenants/${config.tenantId}/workspaces/architecture/models`;
  const pageOf = id => `${config.baseUrl}${hostPath}?${new URLSearchParams({ tenant: config.tenantId, model: id })}`;
  const admin = await openWorkspace(browser, model, 'admin', false);
  try {
    await admin.workspace.getByRole('link', { name: 'Administration', exact: true }).click();
    const before = await checks.readModelsSection(admin.workspace);
    assert(before.some(item => item.id === model.id));

    await checks.openAddition(admin.workspace);
    await assert.rejects(checks.chooseModelFile(admin.workspace, file(shop + '\n[] skos:prefLabel "Nobody" .\n')),
      /without an address \(blank nodes\): 1\./);
    await checks.chooseModelFile(admin.workspace, file(shop));
    const stored = await clickApi(admin, button(admin, 'Add to workspace'), modelsPath, 'POST', 201);
    assert.equal(stored.id, 'acme-online-shop');
    await admin.workspace.getByRole('link', { name: 'Open Acme online shop', exact: true }).waitFor();

    await checks.openAddition(admin.workspace);
    // The latest revision of the set that this run published, as the form names it.
    const { bundles } = await json(admin, `/api/v1/tenants/${config.tenantId}/workspaces/architecture/asset-bundles`);
    const set = bundles.filter(item => item.namespace === namespace).sort((a, b) => b.revision - a.revision)[0];
    const onSet = `${set.metamodels.map(item => item.name).join(', ')} (published set, revision ${set.revision})`;
    await checks.describeEmptyModel(admin.workspace,
      { name: 'Payments platform', language: onSet, namespace: 'https://architecture.example.org/models/' });
    // The platform stores the model, and the browser does not get the answer.
    const posts = [];
    await admin.page.route(config.baseUrl + modelsPath, async route => {
      if (route.request().method() !== 'POST' || posts.length) return route.fallback();
      posts.push((await route.fetch()).status());
      await route.abort();
    });
    await assert.rejects(checks.submitAddition(admin.workspace, { access: 'Only this account' }), /did not say whether it added the model/);
    assert.deepEqual(posts, [201]);
    const again = await checks.submitAddition(admin.workspace);
    assert.match(again.text, /^This workspace has Payments platform already\./);
    const after = await checks.readModelsSection(admin.workspace);
    const added = after.filter(item => !before.some(({ id }) => id === item.id)).sort((a, b) => a.id.localeCompare(b.id));
    assert.deepEqual(added, [
      { name: 'Acme online shop', id: 'acme-online-shop', editing: true },
      { name: 'Payments platform', id: 'payments-platform', editing: true },
    ]);

    const empty = `/api/v1/tenants/${config.tenantId}/models/payments-platform`;
    const { branches } = await json(admin, empty + '/branches');
    const version = await json(admin, `${empty}/versions/${branches[0].headVersion}`);
    assert.deepEqual(version.assetBundle, { id: set.id, sha256: set.sha256 });
    assert.equal(new URL(again.address, config.baseUrl).href, pageOf('payments-platform'));
    await admin.page.goto(again.address);
    await admin.page.getByText('Workspace ready.', { exact: true }).waitFor();
    await admin.workspace.getByRole('heading', { level: 1 }).first().waitFor();
    // The browser reports the answer that this step dropped.
    assert.deepEqual(admin.errors.filter(error => !error.includes('net::ERR_FAILED')), []);

    const editor = await openWorkspace(browser, { id: stored.id }, 'editor', false);
    try {
      const access = await json(editor, editor.modelPath + '/editing-access');
      assert.equal(access.propose, true, 'An added model can be edited at once');
      await get(editor.context.request, empty + '/branches', 404);
      assert.deepEqual(editor.errors, []);
    } finally {
      await editor.context.close();
    }
    console.log(`PASS Workspace ${config.package.version} adds a model from a file and an empty model on the published set, refuses a blank node ` +
      'before it is sent, and adds nothing twice when an answer is lost');
    return { file: stored.id, empty: 'payments-platform', version: version.id };
  } finally {
    await admin.context.close();
  }
}

/**
 * An administrator turns editing on for a model that an operator imported, and removes the one that was added from a file
 * (PD-30). The editor could read the imported model until then. Now the editor renames it on Home, and the list has the
 * new name once the curator has published the change. Nobody can open the removed model any more.
 */
async function qualifyManagement(browser, model, imported, added) {
  const checks = await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'model-addition-checks.mjs')).href);
  const listed = async actor => (await json(actor, `/api/v1/tenants/${config.tenantId}/workspaces/architecture/models`)).models;
  const admin = await openWorkspace(browser, model, 'admin', false);
  const editor = await openWorkspace(browser, imported, 'editor', false);
  try {
    assert.equal((await json(editor, editor.modelPath + '/editing-access')).propose, false);
    assert.equal(await button(editor, 'Rename the model').count(), 0);
    await admin.workspace.getByRole('link', { name: 'Administration', exact: true }).click();
    const row = async id => (await checks.readModelsSection(admin.workspace)).find(item => item.id === id);
    assert.equal((await row(imported.id)).editing, false);
    // Several models of this run have the same name, so the section adds their identifiers.
    const titleOf = id => `Acme online shop (${id})`;
    const enabled = await checks.enableModelEditing(admin.workspace, titleOf(imported.id));
    assert.match(enabled.question, /^Every member of this workspace can open this model now/);
    assert.equal(enabled.text, `Editing is on for ${titleOf(imported.id)}.`);
    assert.equal((await row(imported.id)).editing, true);
    const access = await json(editor, editor.modelPath + '/editing-access');
    assert.equal(access.propose, true, 'The editor can change the model once its editing is on');

    const removed = await checks.removeModel(admin.workspace, titleOf(added));
    assert.equal(removed.text, `${titleOf(added)} was removed from this workspace.`);
    assert.equal(await row(added), undefined);
    await get(editor.context.request, `/api/v1/tenants/${config.tenantId}/models/${added}/branches`, 404);
    assert(!(await listed(editor)).some(({ id }) => id === added));

    // The editor's page was opened before editing was on.
    await editor.page.reload();
    await editor.page.getByText('Workspace ready.', { exact: true }).waitFor();
    await editor.workspace.getByRole('link', { name: 'Home', exact: true }).click();
    await checks.renameOpenModel(editor.workspace, 'Acme web shop');
    await editor.review.click();
    const review = await clickApi(editor, button(editor, 'Submit for review'),
      `${editor.modelPath}/branches/${imported.branch}/change-sets`, 'POST', 201);
    assert.equal(review.state, 'ready');
    const names = async () => (await listed(editor)).find(({ id }) => id === imported.id).names.map(({ value }) => value);
    assert.deepEqual(await names(), ['Acme online shop']);
    const curator = await openWorkspace(browser, imported, 'curator', false);
    let published;
    try {
      await curator.review.click();
      await inspectReview(curator, review);
      published = await clickApi(curator, button(curator, 'Publish'), `${editor.modelPath}/reviews/${review.id}/publish`, 'POST', 201);
      assert.deepEqual(curator.errors, []);
    } finally {
      await curator.context.close();
    }
    assert.deepEqual(await names(), ['Acme web shop']);
    // Neither browser page reported an error.
    for (const actor of [admin, editor]) assert.deepEqual(actor.errors, []);
    console.log(`PASS Workspace ${config.package.version} turns editing on for ${imported.id}, which the editor then renames, ` +
      `and removes ${added}, which nobody can open any more`);
    return { enabled: imported.id, removed: added, reviewId: review.id, versionId: published.id };
  } finally {
    for (const actor of [admin, editor]) await actor.context.close();
  }
}

const studioFile = 'metamodel-studio/index.html';
// The Metamodel Studio's page loads only its own files and is framed by this origin alone (PD-21).
const studioPolicy = "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; connect-src 'self'; " +
  "object-src 'none'; base-uri 'none'; frame-ancestors 'self'";

/**
 * The Metamodel Studio's page as the platform serves it from the Workspace build (PD-21): HTML under its own policy,
 * framed by this origin alone, with the bytes of the pinned package. Its scripts come from the same build.
 */
async function checkStudioPage(actor) {
  const page = actor.responses.get(buildPath + studioFile);
  assert(page, 'The browser framed the Metamodel Studio\'s page from the pinned Workspace build');
  const headers = page.headers();
  assert.match(headers['content-type'], /^text\/html;\s*charset=utf-8$/i);
  assert.equal(headers['content-security-policy'], studioPolicy);
  assert.equal(headers['x-frame-options'], 'SAMEORIGIN');
  assert.equal(headers['x-content-type-options'], 'nosniff');
  assert.equal(headers['x-workspace-version'], config.package.version);
  assert.match(headers['cache-control'] ?? '', /\bimmutable\b/);
  assert.equal(sha256(await page.body()), config.package.files[studioFile]);
  const script = actor.responses.get(`${buildPath}metamodel-studio/js/app.js`);
  assert(script, 'The Metamodel Studio\'s page loaded its scripts from the same build');
  assert.match(script.headers()['content-type'], /(?:java|ecma)script/);
  assert.equal(sha256(await script.body()), config.package.files['metamodel-studio/js/app.js']);
}

/** The licences of the Workspace build and of the two pages in it are answered as UTF-8 text, to anyone. */
async function checkLicences(anonymous) {
  for (const file of ['third-party-licences.txt', 'la-gram-session/third-party-licences.txt', 'metamodel-studio/LICENSE',
    'metamodel-studio/NOTICE', 'metamodel-studio/vendor/N3-LICENSE.md']) {
    const licence = await get(anonymous.request, buildPath + file);
    assert.match(licence.headers()['content-type'], /^text\/plain;\s*charset=utf-8$/i, file);
    assert.equal(sha256(await licence.body()), config.package.files[file], file);
  }
}

/**
 * An administrator makes sets in the Metamodel Studio's own page, which the platform serves from the Workspace build
 * (hosted W08, PD-21). Edit next revision reads the set's latest revision where the workspace keeps it, and the studio
 * opens it as it is: unchanged, it hands nothing over; with the documents' next version it does. The section tells the
 * revision they become and publishes them once the public reading is confirmed, and what was made stays in the same
 * page while the dialog is closed. A new extension of the language the model declares is made there and published at
 * an address of its own. Each set loads with the kernel the platform runs, and anyone reads what the studio made at
 * its documents' addresses and version IRIs. What is made and discarded sends nothing.
 */
async function qualifyStudio(browser, model, publication, latest) {
  const checks = await import(pathToFileURL(join(config.workspaceRoot, 'scripts', 'metamodel-set-checks.mjs')).href);
  const setsPath = `/api/v1/tenants/${config.tenantId}/workspaces/${publication.workspace}/asset-bundles`;
  const workspaceNamespace = `${publication.origin}/meta/${config.tenantId}/${publication.workspace}/`;
  const shown = { metamodel: 'Service operations Metamodel', version: '1.0', manifestIri: publication.manifestIri,
    namespace: publication.namespace, documents: publication.documents.map(({ iri, name }) => ({ name, address: iri.split('#')[0] })) };
  const languages = ['ArchiMate 4.0 Metamodel, version 4.0'];
  const heading = `Next revision of ${publication.namespace}`;
  const admin = await openWorkspace(browser, model, 'admin', false);
  const anonymous = await browser.newContext();
  try {
    const before = await json(admin, setsPath);
    assert.deepEqual(before.bundles.map(bundle => [bundle.namespace, bundle.revision]), [[publication.namespace, 1], [publication.namespace, 2]]);
    const stored = before.bundles.find(bundle => bundle.id === latest.id);

    // The studio opens revision 2 as the platform keeps it, read through the administrator's session. The documents
    // of revision 2 were written by scripts/studio-model-qualification.mjs with the engine of this studio's version,
    // which writes them as the studio does, its own descriptions included (PD-25). So the studio says that nothing has
    // changed, and it hands nothing over until the documents have a version other than 1.1.0.
    await checks.editNextRevision(admin.workspace, publication.namespace, 2);
    assert(admin.responses.has(`${setsPath}/${latest.id}`), 'Workspace read the index of the latest revision');
    for (const document of stored.documents)
      assert(admin.responses.has(`${setsPath}/${latest.id}/documents/${document.sha256}`), `Workspace read ${document.path}`);
    // Read while the page is in its frame: a frame that has gone may take its responses with it.
    await checkStudioPage(admin);
    await checkLicences(anonymous);
    await checks.checkStudioBlocked(admin.workspace, heading, ['Nothing has changed since revision 2.']);
    await checks.setStudioDocumentVersion(admin.workspace, heading, '1.1.1');
    const sendRevision = await checks.useStudioDocuments(admin.workspace, heading, { ...shown, latestRevision: 2 });
    await checks.continueInStudio(admin.workspace, heading, '1.1.1');
    const revision = await clickApi(admin, sendRevision, setsPath, 'POST', 201);
    assert.deepEqual([revision.namespace, revision.revision], [publication.namespace, 3]);
    assert.deepEqual(revision.metamodels, stored.metamodels);
    assert.deepEqual(revision.documents.map(document => document.path.slice(revision.id.length)).sort(),
      stored.documents.map(document => document.path.slice(stored.id.length)).sort());
    assert.deepEqual(revision.documents.map(document => document.iri).sort(), stored.documents.map(document => document.iri).sort());
    await checks.checkMetamodelSetPublished(admin.workspace, shown, { revision: 3 });
    await checks.checkStudioEnded(admin.workspace);

    // A new extension of the language the open model declares, with one type under one of the language's.
    await checks.startNewExtension(admin.workspace, languages);
    const made = await checks.makeExtensionInStudio(admin.workspace, workspaceNamespace, { title: 'Support levels', slug: 'support',
      element: { id: 'SupportedService', label: 'Supported service', parent: 'am4:ApplicationService' } });
    const extension = await clickApi(admin, await checks.useStudioDocuments(admin.workspace, 'New extension', made), setsPath, 'POST', 201);
    assert.deepEqual([extension.namespace, extension.revision], [made.namespace, 1]);
    assert.deepEqual(extension.metamodels, [{ iri: made.manifestIri, name: made.metamodel, version: made.version }]);
    assert.deepEqual(extension.documents.map(document => [document.iri, document.path.slice(extension.id.length + 1)]).sort(),
      made.documents.map(document => [document.address + '#', document.name]).sort());
    await checks.checkMetamodelSetPublished(admin.workspace, made);
    await checks.checkStudioEnded(admin.workspace);
    await checks.checkNextRevisionOffered(admin.workspace, [[publication.namespace, 3], [made.namespace, 1]]);

    // Each set loads with the kernel the platform runs, those the studio made too; the check stores nothing.
    const listed = await json(admin, setsPath);
    assert.deepEqual(listed.bundles.map(bundle => bundle.id), [...before.bundles.map(bundle => bundle.id), revision.id, extension.id]);
    await checks.checkMetamodelSetsLoad(admin.workspace, publication.namespace, [1, 2, 3]);
    for (const id of [revision.id, extension.id]) {
      const answer = admin.responses.get(`${setsPath}/${id}/check`);
      assert(answer, `The Workspace checked ${id}`);
      assert.equal((await answer.json()).loads, true);
    }
    assert.deepEqual((await json(admin, setsPath)).bundles, listed.bundles);

    // Anyone reads what the studio made at each document's address, and at its version IRI where it declares one. The
    // revision's documents carry the version given in the studio; the extension's ontology, its type under ArchiMate's.
    const versions = [];
    for (const document of [...revision.documents, ...extension.documents]) {
      const address = document.iri.split('#')[0];
      const body = await (await get(anonymous.request, new URL(address).pathname, 200, 'text/turtle')).body();
      assert.equal(sha256(body), document.sha256, address);
      const version = versionUrl(body.toString('utf8'));
      if (version) assert.equal(sha256(await (await get(anonymous.request, new URL(version).pathname, 200, 'text/turtle')).body()),
        document.sha256, version);
      if (address.startsWith(publication.namespace)) versions.push(version && version.slice(address.length));
      if (address === `${made.namespace}onto`) {
        assert.match(body.toString('utf8'), /SupportedService/);
        assert.match(body.toString('utf8'), /ApplicationService/);
      }
    }
    assert.deepEqual(versions.filter(Boolean), Array(4).fill('/1.1.1'));

    // What is made and not wanted is discarded: its documents leave the section, and nothing is sent.
    await checks.startNewExtension(admin.workspace, languages);
    const discarded = await checks.makeExtensionInStudio(admin.workspace, workspaceNamespace, { title: 'Retired services', slug: 'retired',
      element: { id: 'RetiredService', label: 'Retired service', parent: 'am4:ApplicationService' } });
    await checks.useStudioDocuments(admin.workspace, 'New extension', discarded);
    await checks.discardStudioSession(admin.workspace);
    assert.deepEqual((await json(admin, setsPath)).bundles, listed.bundles);
    assert.deepEqual(admin.errors, []);
    console.log(`PASS Workspace ${config.package.version} makes sets in the Metamodel Studio's page the platform serves: revision 3 ` +
      `of ${publication.namespace} as ${revision.id}, from revision 2 with the documents' next version and kept in the page while ` +
      `closed; a new extension at ${made.namespace} as ${extension.id}; each loading with the platform's kernel and read at its ` +
      'addresses by anyone; one discarded with nothing sent');
    const evidence = set => ({ id: set.id, sha256: set.sha256, namespace: set.namespace, revision: set.revision,
      metamodels: set.metamodels, documents: set.documents });
    return { revision: evidence(revision), extension: evidence(extension) };
  } finally {
    await anonymous.close();
    await admin.context.close();
  }
}

const issuerOrigin = new URL(config.issuerControlUrl).origin;
const signedOutPath = '/signed-out';

async function signOut(actor) {
  await Promise.all([actor.page.waitForURL(config.baseUrl + signedOutPath), button(actor, 'Sign out').click()]);
  await actor.page.getByRole('heading', { name: 'You are signed out', exact: true }).waitFor();
  await get(actor.context.request, '/api/v1/session', 401);
}

// Sign out in the Workspace's top bar ends the platform's session and the issuer's, and the browser lands on the
// signed-out page (TEN-02). Opening the Workspace page after that leads to the issuer, which asks for an account.
async function checkSignOut(actor) {
  const { page } = actor;
  assert.equal(await page.locator('#workspace-host').getAttribute('data-after-sign-out'), signedOutPath);
  await signOut(actor);
  // The issuer's session has ended, so the page has nothing to say about the identity provider.
  assert.equal(await page.getByText('identity provider').count(), 0);
  assert.equal(await page.getByRole('link', { name: 'Sign in', exact: true }).getAttribute('href'), '/oauth2/authorization/platform');
  const asked = await page.goto(config.baseUrl + hostPath);
  const address = new URL(asked.url());
  assert.equal(address.origin + address.pathname, issuerOrigin + '/authorize', 'A page opened signed out leads to sign-in');
  // The issuer has no sign-in form, so it answers 401 when it does not know the browser.
  assert.equal(asked.status(), 401);
  assert.deepEqual(await asked.json(), { error: 'login_required' });
}

// The platform's session can end before the person signs out, for example because it was idle for too long. The
// page then has no session to end and goes to the signed-out page. The issuer's session is still there, because
// the platform ends it only when it answers a sign-out, so opening the Workspace page signs the same account in.
async function checkSignOutWithoutSession(actor, subject) {
  const { page, context } = actor;
  await context.clearCookies({ name: 'JSESSIONID' });
  await signOut(actor);
  await page.goto(config.baseUrl + hostPath);
  assert.equal(page.url().split('#')[0], config.baseUrl + hostPath);
  await page.getByText('Workspace ready.', { exact: true }).waitFor();
  assert.equal((await json(actor, '/api/v1/session')).subject, subject);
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
    const { invitation, servicePrincipal } = await qualifyOptionalReview(browser, model, editor, viewer, defaultModel);
    await rename(editor, 'Payments', renamed);
    const workspaceChecks = file => import(pathToFileURL(join(config.workspaceRoot, 'scripts', file)).href);
    const diagramChecks = await workspaceChecks('review-diagram-checks.mjs');
    // A reviewed spreadsheet import and a diagram made from Inventory rows reach the platform in the same
    // change set as the edits above (E3: hosted W06 and W07).
    const importChecks = await workspaceChecks('spreadsheet-import-checks.mjs');
    const viewChecks = await workspaceChecks('view-creation-checks.mjs');
    const reportChecks = await workspaceChecks('report-version-checks.mjs');
    const sharedChecks = await workspaceChecks('shared-report-checks.mjs');
    await importChecks.importShopNames(editor.workspace);
    const created = await viewChecks.createShopDiagram(editor.workspace);
    const move = await diagramChecks.stageShopDiagramMove(editor.workspace);
    await editor.review.click();
    await editor.workspace.getByRole('textbox', { name: 'Review title', exact: true }).fill(renamed);
    const review = await clickApi(editor, button(editor, 'Submit for review'), branch + '/change-sets', 'POST', 201);
    assert.equal(review.state, 'ready');
    assert.equal(review.baseVersion, model.version);
    const reviewPath = `${editor.modelPath}/reviews/${review.id}`;
    const candidate = await get(curator.context.request, reviewPath + '/rdf', 200, 'application/trig');
    const candidateRdf = await candidate.body();
    assert.equal(sha256(candidateRdf), review.candidateSha256);
    assert(candidateRdf.includes(Buffer.from(`"${renamed}"`)));
    const draftTools = {
      view: created.iri,
      added: [viewChecks.createdDiagram.name, ...Object.values(importChecks.importedNames)],
      replaced: Object.keys(importChecks.importedNames),
    };
    for (const literal of draftTools.added) assert(candidateRdf.includes(Buffer.from(`"${literal}"`)), literal);
    await curator.review.click();
    const inspected = await inspectReview(curator, review);
    assert.equal(inspected.id, review.id);
    await curator.workspace.getByRole('heading', { name: 'Changes by element', exact: true }).waitFor();
    await diagramChecks.checkShopDiagramComparison(curator.workspace, move);
    await importChecks.checkImportInReview(curator.workspace);
    await viewChecks.checkShopDiagramInReview(curator.workspace);
    await curator.workspace.getByText(review.candidateSha256, { exact: true }).waitFor();
    const published = await clickApi(curator, button(curator, 'Publish'), reviewPath + '/publish', 'POST', 201);
    assert.deepEqual(published.parents, [model.version]);
    assert.deepEqual(published.assetBundle, seed.assetBundle);
    assert.deepEqual(published.graphs, seed.graphs);
    assert.equal(published.sha256, review.candidateSha256);
    const loadedRdf = await get(viewer.context.request, `${editor.modelPath}/versions/${published.id}/rdf`, 200, 'application/trig');
    assert.deepEqual(await loadedRdf.body(), candidateRdf);
    await curator.inventory.click();
    await name(curator, renamed).waitFor();
    await curator.review.click();
    await inspectReview(curator, review);
    await curator.workspace.getByRole('heading', { name: 'Published', exact: true }).waitFor();
    assert.equal(await button(curator, 'Publish').count(), 0);
    await diagramChecks.checkShopDiagramComparison(curator.workspace, move);
    // The viewer still has the seed open: its reports answer from that version, not from the new head.
    await reportChecks.checkSeedReports(viewer.workspace);
    await viewer.inventory.click();
    await button(viewer, 'Refresh version').click();
    await name(viewer, renamed).waitFor();
    // The viewer opened the seed: what it shows now comes from the published version alone.
    await importChecks.checkImportedNames(viewer.workspace);
    await viewChecks.checkShopDiagram(viewer.workspace, created);
    await reportChecks.checkPublishedReports(viewer.workspace, renamed);
    // An editor shares a report definition with the model's members. The viewer runs it on the version it has
    // open, where the new diagram leaves no element out of every view, and the curator removes it.
    const definitions = editor.modelPath + '/report-definitions';
    assert.deepEqual((await json(viewer, definitions)).definitions, []);
    await sharedChecks.shareUnshownElements(editor.workspace);
    const listed = (await json(viewer, definitions)).definitions;
    assert.deepEqual(listed.map(item => [item.name, item.own, item.definition.kind]), [[sharedChecks.sharedReportName, false, 'question']]);
    await sharedChecks.checkSharedReport(viewer.workspace, 0);
    await sharedChecks.removeSharedReport(curator.workspace);
    await sharedChecks.checkSharedReportRemoved(viewer.workspace);
    assert.deepEqual((await json(editor, definitions)).definitions, []);
    const sharedReport = { id: listed[0].id, name: listed[0].name };
    for (const actor of [editor, curator, viewer]) assert.deepEqual(actor.errors, []);
    // The sign-out checks run last, because signing out leaves the Workspace.
    if (defaultModel) {
      await checkSignOut(viewer);
      await checkSignOutWithoutSession(curator, 'curator');
    }
    console.log(`PASS ${backend} Workspace ${config.package.version} package ${config.package.sha256}, OIDC, pinned WASM and metamodel, staged editor, ` +
      'members, invitation, service principal key, reviewed import, created diagram, reports per version, shared report definition, ' +
      `exact publication and reload${defaultModel ? ', sign-out' : ''}`);
    return { reviewId: review.id, versionId: published.id, invitation, servicePrincipal, draftTools, sharedReport };
  } finally {
    for (const actor of [editor, curator, viewer]) await actor.context.close();
  }
}

const browser = await launch();
try {
  const evidence = {};
  // First, while the configured model has its Payments element, which is what opening a Workspace waits for. The run
  // renames that element below.
  await qualifyModelList(browser, config.models.git, config.otherWorkspaceModel);
  for (const backend of ['git', 'rdf4j']) {
    evidence[backend] = await qualify(browser, backend, config.models[backend]);
    if (config.extension)
      evidence[backend].extension = await qualifyExtension(browser, backend, config.extension.models[backend], config.extension);
  }
  // The sets are the workspace's, which every model of the run is in: published once. The administrator opens a
  // model whose Payments element the run has not renamed, which is what opening a Workspace waits for.
  if (config.extension?.publication) {
    evidence.metamodelSet = await qualifyMetamodelSets(browser, config.extension.models.git, config.extension.publication,
      config.extension.publishedDirectory);
    // A model of each store, on the bundled assets and changed by nothing above, takes the published set.
    for (const backend of ['git', 'rdf4j']) {
      evidence[backend].adoption = await qualifyAdoption(browser, backend, config.extension.adopting[backend],
        evidence.metamodelSet, config.extension.publication);
    }
    // The set's next revision is published once, and each of those models moves to it.
    evidence.metamodelRevision = await qualifyRevision(browser, config.extension.models.git, config.extension.publication,
      config.extension.publishedDirectory, evidence.metamodelSet);
    for (const backend of ['git', 'rdf4j']) {
      evidence[backend].move = await qualifyMove(browser, backend, config.extension.adopting[backend],
        evidence.metamodelRevision, config.extension.publication, evidence[backend].adoption);
    }
    // Last, sets made in the Metamodel Studio's own page: the next revision of the set, and a new extension.
    evidence.metamodelStudio = await qualifyStudio(browser, config.extension.models.git, config.extension.publication,
      evidence.metamodelRevision);
    evidence.addition = await qualifyAddition(browser, config.extension.models.git, config.extension.publication.namespace);
    evidence.management = await qualifyManagement(browser, config.extension.models.git, config.extension.imported, evidence.addition.file);
  }
  await writeFile(config.evidencePath, JSON.stringify(evidence) + '\n');
} finally {
  await browser.close();
}
