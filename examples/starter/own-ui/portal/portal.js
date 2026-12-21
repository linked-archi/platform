// A page of the installation's own with the Workspace in it. It is served on the platform's origin (here by
// own-ui/nginx.conf), so the platform's session cookie goes with its requests. The hosted guide's "Embed the
// Workspace in a page of your own" describes the steps.

const tenantId = 'example';
const modelId = 'shop';

const status = document.getElementById('status');
const signOut = document.getElementById('sign-out');
const architecture = document.getElementById('architecture');

async function open() {
  // Signed in? The platform answers 401 without a session. Its sign-in comes back to this page, as
  // linked-archi.web.after-sign-in says.
  const session = await fetch('/api/v1/session');
  if (session.status === 401) {
    document.getElementById('signed-out').hidden = false;
    return;
  }
  if (!session.ok) throw new Error(`The platform answered ${session.status}.`);
  const { csrfHeader, csrfToken } = await session.json();

  // A request that changes something carries the session's CSRF token, as signing out does.
  signOut.hidden = false;
  signOut.addEventListener('click', async () => {
    await fetch('/logout', { method: 'POST', headers: { [csrfHeader]: csrfToken } });
    location.reload();
  });

  // Where this installation's Workspace build and metamodel files are; they change with its releases.
  const delivery = await (await fetch('/workspace/delivery.json')).json();
  await import(`${delivery.build}la-workspace.js`);

  const workspace = document.createElement('la-workspace');
  workspace.config = {
    assetBase: delivery.build,
    branding: { name: 'Architecture' },
    // Each screen has an address under this page: /portal/#/inventory.
    routing: { mode: 'hash' },
    source: {
      kind: 'platform',
      authentication: 'session',
      url: '/api/v1/',
      tenantId,
      modelId,
      assetBase: delivery.metamodel,
      assetManifestUrl: `${delivery.metamodel}files.json`,
      earlierAssetDigests: delivery.earlierMetamodels,
    },
  };
  // The Workspace's events tell the page what happens in it.
  workspace.addEventListener('la-ready', () => { status.textContent = 'Ready.'; });
  workspace.addEventListener('la-error', event => { status.textContent = event.detail.message; });
  architecture.append(workspace);
}

open().catch(error => {
  status.textContent = `The architecture could not be opened: ${error.message}`;
});
