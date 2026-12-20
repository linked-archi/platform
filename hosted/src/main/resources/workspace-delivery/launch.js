const host = document.getElementById('workspace-host');
const status = document.getElementById('status');
const { tenant, model, build, metamodel, earlierMetamodels, extension } = host.dataset;

function say(text, problem = false) {
  status.textContent = text;
  status.classList.toggle('is-problem', problem);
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
