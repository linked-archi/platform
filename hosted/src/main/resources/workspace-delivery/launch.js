const host = document.getElementById('workspace-host');
const status = document.getElementById('status');
const { tenant, model, build, metamodel, earlierMetamodels, extension, afterSignOut } = host.dataset;

function say(text, problem = false) {
  status.textContent = text;
  status.classList.toggle('is-problem', problem);
}

// Signs the person out of the platform, for the Workspace's Sign out button. `POST /logout` ends the session and
// answers with the address that the browser goes to next, which is the identity provider's sign-out address or
// the page after sign-out. A failure is thrown, so that the Workspace says that signing out failed and the person
// can try again.
async function signOut() {
  location.assign(await afterEndingSession());
}

// Ends the session and returns the address the browser goes to next.
async function afterEndingSession() {
  // `POST /logout` needs the session's CSRF token, which the session's description carries.
  const session = await fetch('/api/v1/session', { headers: { Accept: 'application/json' } });
  // A 401 means that the session has already ended, for example because it was idle for too long. There is
  // nothing to end then, so the browser goes to the page after sign-out.
  if (session.status === 401) return afterSignOut;
  if (!session.ok) throw new Error(`The platform answered ${session.status} when asked for the session.`);
  const { csrfHeader, csrfToken } = await session.json();
  const answer = await fetch('/logout', { method: 'POST', headers: { Accept: 'application/json', [csrfHeader]: csrfToken } });
  if (answer.status === 401) return afterSignOut;
  if (!answer.ok) throw new Error(`The platform answered ${answer.status} to the sign-out.`);
  const { next } = await answer.json();
  if (typeof next !== 'string' || !next) throw new Error('The platform did not say where to go after the sign-out.');
  return next;
}

// Returns the address of this page with another model of the installation, for the list of models that the Workspace
// opens from the model's name in its top bar.
function modelAddress({ id }) {
  return `/workspace/?${new URLSearchParams({ tenant, model: id })}`;
}

// The installation's extension module, when its folder has one: it may change the configuration before the
// Workspace opens and act on the element once it is in the page. A failure there leaves the Workspace as it is.
let extensionFailure;
function failed(error) {
  extensionFailure ??= error;
}
async function extensionModule() {
  if (!extension) return undefined;
  try {
    return await import(extension);
  } catch (error) {
    failed(error);
    return undefined;
  }
}

try {
  const [, module] = await Promise.all([import(`${build}la-workspace.js`), extensionModule()]);
  const workspace = document.createElement('la-workspace');
  workspace.id = 'workspace';
  workspace.addEventListener('la-ready', () => { if (!extensionFailure) say('Workspace ready.'); });
  workspace.addEventListener('la-error', event => { say(event.detail.message, true); });
  let config = {
    assetBase: build,
    // Each screen has an address: /workspace/#/inventory.
    routing: { mode: 'hash' },
    // The Workspace's top bar ends with Sign out, which calls this function.
    signOut,
    modelAddress,
    source: {
      kind: 'platform',
      authentication: 'session',
      url: '/api/v1/',
      tenantId: tenant,
      modelId: model,
      assetBase: metamodel,
      assetManifestUrl: `${metamodel}files.json`,
      // Bundled sets of earlier kernel releases: a version pinned to one opens on this page's set.
      earlierAssetDigests: earlierMetamodels ? earlierMetamodels.split(' ') : [],
    },
  };
  if (typeof module?.configure === 'function') {
    try {
      config = (await module.configure(config)) ?? config;
    } catch (error) {
      failed(error);
    }
  }
  workspace.config = config;
  host.append(workspace);
  if (typeof module?.mounted === 'function') {
    try {
      await module.mounted(workspace);
    } catch (error) {
      failed(error);
    }
  }
  if (extensionFailure) {
    say(`The installation's extension failed: ${extensionFailure?.message ?? extensionFailure}`, true);
  }
} catch {
  say('The installed Workspace build could not be opened.', true);
}
