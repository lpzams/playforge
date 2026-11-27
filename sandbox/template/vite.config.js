import { defineConfig } from 'vite';

// base: './' keeps asset URLs relative. Games are served under a sub-path
// (/preview/<projectId>/ and /game/ during playtests); do not change it.
export default defineConfig({
  base: './',
  // es2022: top-level await (e.g. `await preload([...])` before the game starts) works in every current browser.
  build: { target: 'es2022' },
});
