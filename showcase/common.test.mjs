// The showcase's per-game summary (common.js is a classic browser script, loaded here into a sandbox).
// Run: node --test showcase/common.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import { createRequire } from 'node:module';

// jsdom comes with the web app's dev dependencies (npm install in web/).
const { JSDOM } = createRequire(new URL('../web/package.json', import.meta.url))('jsdom');
const dom = new JSDOM('<!doctype html><html><head></head><body></body></html>', { runScripts: 'outside-only' });
// Evaluated outside a <script> tag there is no document.currentScript; stand in for its URL.
const source = fs.readFileSync(new URL('./site/common.js', import.meta.url), 'utf8')
  .replace('document.currentScript.src', "'https://example.github.io/playforge/common.js?v=test'");
dom.window.eval(source + '\n;window.analyse = analyse;');
const { analyse } = dom.window;

const run = (startIso, finishSec) => {
  const t0 = Date.parse(startIso);
  const at = (s) => new Date(t0 + s * 1000).toISOString();
  return { events: [
    { seq: 1, ts: at(0), type: 'RUN_STARTED', source: 'system', payload: {} },
    { seq: 2, ts: at(finishSec), type: 'RUN_FINISHED', source: 'system', payload: { status: 'SUCCEEDED' } },
  ] };
};

test('total time adds up each version, not the gap between versions', () => {
  // version 1 took 4 min 10 s on one day, version 2 took 3 min 23 s the next day
  const game = { runs: [run('2026-11-23T05:00:00Z', 250), run('2026-11-24T08:30:00Z', 203)] };
  assert.equal(analyse(game).totalMs, (250 + 203) * 1000);
});

test('a version without RUN_FINISHED adds nothing', () => {
  const unfinished = { events: [run('2026-11-24T08:30:00Z', 10).events[0]] };
  assert.equal(analyse({ runs: [run('2026-11-23T05:00:00Z', 60), unfinished] }).totalMs, 60_000);
});
