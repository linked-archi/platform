import { readdir, readFile } from 'node:fs/promises';
import { resolve, relative, dirname } from 'node:path';
import { fileURLToPath } from 'node:url';
const root = fileURLToPath(new URL('..', import.meta.url));
const errors = [];
async function files(directory) {
  const result = [];
  for (const item of await readdir(directory, { withFileTypes: true })) {
    if (['node_modules', 'dist', 'test-results', 'coverage'].includes(item.name)) continue;
    const path = resolve(directory, item.name);
    if (item.isDirectory()) result.push(...await files(path)); else result.push(path);
  }
  return result;
}
for (const path of [...await files(resolve(root, 'packages')), ...await files(resolve(root, 'apps'))]) {
  if (!/\.(ts|vue|css|html|json)$/.test(path)) continue;
  const content = await readFile(path, 'utf8'), name = relative(root, path);
  if (/\/Users\/|archi-atlas|business-architecture-core|\btui\b/i.test(content)) errors.push(`${name}: private reference marker`);
  if (path.endsWith('package.json')) {
    const pkg = JSON.parse(content);
    if (!pkg.private) errors.push(`${name}: the platform UI workspace packages are private`);
  }
  if (/^packages\/graph-(core|engine)\//.test(name) && /from ['"]vue['"]/.test(content)) errors.push(`${name}: portable graph modules must not depend on Vue`);
  const packageRoot = name.startsWith('packages/') ? resolve(root, 'packages', name.split('/')[1]) : null;
  if (!packageRoot || name.startsWith('packages/view-adapters/')) continue;
  if (/\b(?:fetch|XMLHttpRequest|localStorage|sessionStorage)\b/.test(content)) errors.push(`${name}: renderer/contracts contain IO`);
  for (const match of content.matchAll(/(?:from\s+|import\s*)['"]([^'"]+)['"]/g)) {
    const dependency = match[1];
    if (dependency.startsWith('.') && !resolve(dirname(path), dependency).startsWith(packageRoot + '/')) errors.push(`${name}: relative import escapes package`);
    if (!dependency.startsWith('.') && !['vue', 'd3-hierarchy', 'cytoscape', 'cytoscape-fcose', '@linked.archi/view-contracts', '@linked.archi/graph-core', '@linked.archi/graph-engine'].includes(dependency)) errors.push(`${name}: unexpected dependency ${dependency}`);
  }
}
if (errors.length) { console.error(errors.join('\n')); process.exitCode = 1; }
else console.log('Module boundaries passed: renderers have no platform IO or private reference markers; packages remain private.');
