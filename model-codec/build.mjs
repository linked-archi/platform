import { build } from 'esbuild';
import { fileURLToPath } from 'node:url';

await build({
  absWorkingDir: fileURLToPath(new URL('.', import.meta.url)),
  entryPoints: ['src/model-codec.ts'],
  outfile: 'dist/model-codec.cjs',
  bundle: true,
  platform: 'node',
  target: 'node22',
  format: 'cjs',
  external: ['@linked.archi/kernel/package.json', 'oxigraph'],
  define: { 'import.meta.url': 'codecModuleUrl' },
  banner: { js: 'const codecModuleUrl = require("node:url").pathToFileURL(__filename).href;' },
});
