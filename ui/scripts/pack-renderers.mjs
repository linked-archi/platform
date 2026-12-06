import { execFile } from 'node:child_process';
import { appendFile, cp, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { parseArgs, promisify } from 'node:util';
import vue from '@vitejs/plugin-vue';
import { build } from 'vite';

const run = promisify(execFile);
const root = fileURLToPath(new URL('../', import.meta.url));
const [renderer, ...args] = process.argv.slice(2);
const packages = {
  'capability-map': ['view-contracts', 'capability-map'],
  'graph-view': ['view-contracts', 'graph-core', 'graph-engine', 'graph-view'],
  'report-view': ['report-view'],
}[renderer];
if (!packages) throw new Error('Choose capability-map, graph-view or report-view.');
const { values, positionals } = parseArgs({
  args, allowPositionals: true, options: { 'public-npm': { type: 'boolean' } },
});
if (positionals.length > 1) throw new Error('Give one output directory.');
const publicNpm = values['public-npm'];
const destination = resolve(positionals[0] ?? join(root, 'packages', renderer, 'dist', publicNpm ? 'public-npm' : ''));
const staging = await mkdtemp(join(tmpdir(), 'linked-archi-renderers-'));
const types = join(staging, 'types');

try {
  await mkdir(destination, { recursive: true });
  await run(process.execPath, [
    join(root, 'node_modules/vue-tsc/bin/vue-tsc.js'), '-p', 'tsconfig.renderers.json', '--outDir', types,
  ], { cwd: root });

  for (const name of packages) {
    const source = join(root, 'packages', name);
    const dir = join(staging, name);
    const manifest = JSON.parse(await readFile(join(source, 'package.json'), 'utf8'));
    if (publicNpm) {
      delete manifest.private;
      manifest.publishConfig = { registry: 'https://registry.npmjs.org/', access: 'public' };
    }
    const usesVue = Object.hasOwn(manifest.peerDependencies ?? {}, 'vue');
    const styleSource = manifest.exports['./style.css'];
    await build({
      configFile: false,
      root,
      plugins: usesVue ? [vue()] : [],
      build: {
        outDir: dir,
        target: 'es2022',
        lib: {
          entry: join(source, 'src/index.ts'),
          formats: ['es'],
          fileName: () => 'index.js',
          cssFileName: 'style',
        },
        rollupOptions: {
          external: [...Object.keys(manifest.dependencies ?? {}), ...Object.keys(manifest.peerDependencies ?? {})],
        },
      },
    });
    manifest.exports = { '.': { types: './types/index.d.ts', import: './index.js' } };
    manifest.files = ['index.js', 'types', 'LICENSE', 'NOTICE'];
    if (usesVue) {
      if (styleSource) await appendFile(join(dir, 'style.css'), await readFile(join(source, styleSource)));
      manifest.exports['./style.css'] = './style.css';
      manifest.files.push('style.css');
    }
    if (name === 'graph-view') {
      // The Vue source loads scoped styles with the component. Preserve that in browser builds.
      await writeFile(join(dir, 'browser.js'), "import './style.css';\nexport * from './index.js';\n");
      manifest.exports['.'] = { types: './types/index.d.ts', browser: './browser.js', import: './index.js' };
      manifest.files.push('browser.js');
    }
    await cp(join(types, name, 'src'), join(dir, 'types'), { recursive: true });
    await cp(join(root, 'LICENSE'), join(dir, 'LICENSE'));
    const notice = name.startsWith('graph-') ? join(root, 'packages/graph-core/NOTICE')
      : join(name === 'report-view' ? source : root, 'NOTICE');
    await cp(notice, join(dir, 'NOTICE'));
    await writeFile(join(dir, 'package.json'), JSON.stringify(manifest, null, 2) + '\n');
    const { stdout } = await run(process.execPath, [
      process.env.npm_execpath, 'pack', dir, '--ignore-scripts', '--pack-destination', destination,
    ]);
    process.stdout.write(stdout);
  }
} catch (error) {
  if (error.stdout || error.stderr) process.stderr.write(error.stdout + error.stderr);
  throw error;
} finally {
  await rm(staging, { recursive: true, force: true });
}
