const host = document.getElementById('workspace-host');
const status = document.getElementById('status');
const { tenant, model, build, metamodel, earlierMetamodels } = host.dataset;

try {
  await import(`${build}la-workspace.js`);
  const workspace = document.createElement('la-workspace');
  workspace.id = 'workspace';
  workspace.addEventListener('la-ready', () => { status.textContent = 'Workspace ready.'; });
  workspace.addEventListener('la-error', event => { status.textContent = event.detail.message; });
  workspace.config = {
    assetBase: build,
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
  host.append(workspace);
} catch {
  status.textContent = 'The installed Workspace build could not be opened.';
}
