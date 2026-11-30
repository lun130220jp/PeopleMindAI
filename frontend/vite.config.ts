/// <reference types="vitest/config" />
import react from '@vitejs/plugin-react';
import { defineConfig } from 'vite';

export default defineConfig({
  plugins: [react()],
  server: {
    // Stable public API gateway selects Docker or IDE Java; /internal/** is never proxied.
    proxy: { '/api': 'http://127.0.0.1:18080' },
  },
  // the ECharts chunk (~1.1 MB) is lazy-loaded with the Reports page only
  build: { sourcemap: false, chunkSizeWarningLimit: 1200 },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/test/setup.ts'],
    include: ['src/**/*.test.{ts,tsx}'],
  },
});
