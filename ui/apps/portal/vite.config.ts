import { defineConfig } from 'vite';
import vue from '@vitejs/plugin-vue';
import { fileURLToPath } from 'node:url';

export default defineConfig({
  root: fileURLToPath(new URL('.', import.meta.url)),
  cacheDir: process.env.LINKED_ARCHI_VITE_CACHE_DIR,
  plugins: [vue()],
  server: {
    host: '127.0.0.1', port: 5174, strictPort: true,
    // Preserve the browser-facing Host so the backend can validate Origin against it.
    proxy: { '/api': { target: process.env.PLATFORM_API_URL ?? 'http://127.0.0.1:18082', changeOrigin: false } },
  },
  build: { outDir: 'dist', emptyOutDir: true },
});
