import { defineConfig } from 'vitest/config';
import { defineConfig as defineViteConfig } from 'vite';
import react from '@vitejs/plugin-react';

// In dev, `/v1` requests are proxied to the local Core API so the SPA never
// needs CORS. The static bundle deployed to production talks to the API
// directly through the gateway (same-origin in production).
// vitest/config's defineConfig is Vite's plus the `test` section; re-export
// the Vite type surface for the server/proxy config below.
// vitest/config's defineConfig accepts Vite's UserConfig plus the `test`
// section; the inner spread keeps the Vite server/proxy typing intact.
export default defineConfig({
  ...defineViteConfig({
    plugins: [react()],
    server: {
      port: 5173,
      proxy: {
        '/v1': {
          target: process.env.VITE_API_PROXY ?? 'http://localhost:8080',
          changeOrigin: true,
        },
      },
    },
  }),
  test: {
    environment: 'jsdom',
    globals: false,
    setupFiles: ['./src/test/setup.ts'],
    css: false,
  },
});
