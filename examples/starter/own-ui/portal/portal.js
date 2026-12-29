// A page of the installation's own with the Workspace in it. It is served on the platform's origin (here by
// own-ui/nginx.conf), so the platform's session cookie goes with its requests. The hosted guide's "Embed the
// Workspace in a page of your own" describes the steps.

const tenantId = 'example';
// The page opens the model that its address names, as in /portal/?model=shop, and the sample model without one.
const modelId = new URLSearchParams(location.search).get('model') ?? 'shop';

const status = document.getElementById('status');
const architecture = document.getElementById('architecture');

// Signs the person out, for the Workspace's Sign out button. The platform ends the session and answers with the
// address to go to next. Here that address is the identity provider's sign-out, which comes back to this page, as
// linked-archi.web.after-sign-out says. If the request fails, the error tells the Workspace to say so.
async function signOut() {
  // A request that changes something carries the session's CSRF token, which the session's description gives.
  const session = await fetch('/api/v1/session');
  if (session.ok) {
    const { csrfHeader, csrfToken } = await session.json();
    const answer = await fetch('/logout', { method: 'POST', headers: { [csrfHeader]: csrfToken } });
    if (answer.ok) {
      location.assign((await answer.json()).next);
      return;
    }
    if (answer.status !== 401) throw new Error(`The platform answered ${answer.status}.`);
  } else if (session.status !== 401) {
    throw new Error(`The platform answered ${session.status}.`);
  }
  // A 401 means that the session has already ended. The page then shows its sign-in link.
  location.reload();
}

async function open() {
  // Signed in? The platform answers 401 without a session. Its sign-in comes back to this page, as
  // linked-archi.web.after-sign-in says.
  const session = await fetch('/api/v1/session');
  // Only the status is of use here, so the answer's body is cancelled. A browser counts a request as under way
  // until the body of its answer is read or cancelled, and a test that waits for a quiet network would not end.
  await session.body?.cancel();
  if (session.status === 401) {
    document.getElementById('signed-out').hidden = false;
    return;
  }
  if (!session.ok) throw new Error(`The platform answered ${session.status}.`);

  // Where this installation's Workspace build and metamodel files are; they change with its releases.
  const delivery = await (await fetch('/workspace/delivery.json')).json();
  await import(`${delivery.build}la-workspace.js`);

  const workspace = document.createElement('la-workspace');
  workspace.config = {
    assetBase: delivery.build,
    branding: { name: 'Architecture' },
    // Each screen has an address under this page: /portal/#/inventory.
    routing: { mode: 'hash' },
    // The Workspace's top bar ends with Sign out. The Workspace asks first when there is unsaved work.
    signOut,
    // The model's name in the top bar opens a list of the models that the account can read. Each one is a link to
    // this page with that model.
    modelAddress: ({ id }) => `/portal/?${new URLSearchParams({ model: id })}`,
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
