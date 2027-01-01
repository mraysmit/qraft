/*
 * Copyright 2025 Mark Andrew Ray-Smith Cityline Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { fileURLToPath } from 'node:url';
import react from '@vitejs/plugin-react';
import { defineConfig } from 'vitest/config';

// The build writes below target/, which Maven stages as generated resources, so the files land below
// META-INF/qraft/ui/ in target/qraft.jar (design section 13.2). Nothing it writes is committed.
const outDir = fileURLToPath(new URL('../../../target/generated-resources/ui/META-INF/qraft/ui', import.meta.url));

// A local server for `npm run dev`: the interface calls the API on the listener that serves it.
const server = 'http://127.0.0.1:8080';

export default defineConfig({
  plugins: [react()],
  // Links relative to the page: the server's <base> resolves them below whatever path server.ui.path names.
  base: './',
  build: {
    outDir,
    emptyOutDir: true,
    assetsDir: 'assets',
    manifest: 'asset-manifest.json',
    sourcemap: false,
    // The application and its libraries in chunks of their own, so none passes Vite's 500 kB warning (UI-3 task
    // list, decision 4): the libraries' chunks keep their names, and their hashes, while only the application changes.
    rollupOptions: {
      output: {
        manualChunks(id) {
          if (!id.includes('node_modules')) return undefined;
          if (/node_modules[\\/](react|react-dom|scheduler)[\\/]/.test(id)) return 'react';
          if (/node_modules[\\/]antd[\\/]/.test(id)) return 'antd';
          if (/node_modules[\\/](@ant-design|@rc-component|rc-[^\\/]+)[\\/]/.test(id)) return 'antd-parts';
          if (/node_modules[\\/]zod[\\/]/.test(id)) return 'zod';
          return 'vendor';
        },
      },
    },
  },
  server: {
    proxy: { '/v1': server, '/raft': server, '/health': server },
  },
  test: {
    environment: 'jsdom',
    setupFiles: ['./src/setupTests.ts'],
    include: ['src/**/*.test.{ts,tsx}'],
    // A test renders the whole interface, Ant Design's tables included, in jsdom, and drives time with a scheduler it
    // fires by hand, so how long it runs is CPU alone: the slowest took 1.9 s by itself and 4.2 s with one worker for
    // each core but one at a12393d, and 6.2 s once UI-6's Sessions tests joined them (Sessions, Locks and Watches
    // task list, decision 13). The limit guards against a test that never ends, not against a slow machine. On
    // 2026-11-18 a machine short of CPU, other projects' tests beside the suite, ran two tests past 15 s; the limit is
    // now longer than several of the 15 s waits setupTests.ts allows, so a failing wait reports itself first.
    testTimeout: 60_000,
    // Measured and checked by `npm test`, the run Maven makes, as JaCoCo checks the Java code; a run of chosen files
    // measures nothing (UI test coverage task list, decisions 1 and 2). The report is written below target/.
    coverage: {
      provider: 'v8',
      include: ['src/**/*.{ts,tsx}'],
      // The tests, their helpers and fixtures, and the entry point that only mounts the interface into the page.
      exclude: ['src/**/*.test.{ts,tsx}', 'src/setupTests.ts', 'src/views/testing.ts', 'src/api/fixtures.ts', 'src/main.tsx'],
      reporter: ['text-summary', 'html', 'json-summary', 'json'],
      reportOnFailure: true,
      reportsDirectory: fileURLToPath(new URL('../../../target/site/ui-coverage', import.meta.url)),
      // About three points below what the tests reached on 2026-12-12 (lines 99.4%, functions 96.4%, branches 90.1%):
      // room for ordinary change, while a new file of some 200 untested lines fails the build (decision 3).
      thresholds: {
        lines: 97,
        statements: 97,
        functions: 93,
        branches: 87,
      },
    },
  },
});
