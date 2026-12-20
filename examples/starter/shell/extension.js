// The installation's extension of the Workspace page, which imports it beside the Workspace. Change the name,
// the screens and their content here; extension.css holds the colours. A change shows when the page is
// reloaded. The hosted guide's "Extend the Workspace page" describes both functions.

const name = 'Acme Architecture';
const screens = [{ id: 'guidelines', label: 'Guidelines' }];

// Before the Workspace opens: the configuration the page made, and the one to use.
export function configure(config) {
  document.title = name;
  return {
    ...config,
    branding: { name, mark: '/workspace/extension/mark.svg' },
    screens,
  };
}

// Once the Workspace, the <la-workspace> element, is in the page.
export function mounted(workspace) {
  // A screen of the installation's own: markup given to the element with slot="screen-<id>", shown while its
  // entry in the bar is chosen, at /workspace/#/x/guidelines. It is styled by extension.css.
  const guidelines = document.createElement('section');
  guidelines.slot = 'screen-guidelines';
  guidelines.className = 'acme-screen';
  guidelines.innerHTML = `
    <h1 tabindex="-1">Architecture guidelines</h1>
    <p>How Acme describes its applications, the processes they serve and the changes to them.</p>
    <ol>
      <li><strong>Every application has an owner.</strong> Name the business owner in its fact sheet.</li>
      <li><strong>An interface is modelled once,</strong> by the application that provides it.</li>
      <li><strong>Changes are reviewed.</strong> Submit your draft; an administrator publishes it.</li>
    </ol>
    <p>Questions: <a href="mailto:architecture@example.org">architecture@example.org</a></p>`;
  workspace.append(guidelines);

  // The Workspace's events tell the page what happens in it: here the tab's title follows the screen.
  workspace.addEventListener('la-navigate', event => {
    const screen = screens.find(({ id }) => event.detail.path === `/x/${id}`);
    document.title = screen ? `${screen.label} · ${name}` : name;
  });
}
