import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mergeGame, mergeExport } from './games.mjs';

const a = { id: 'a', title: 'A' };
const b = { id: 'b', title: 'B' };
const c = { id: 'c', title: 'C' };

test('appends a new game after the existing ones', () => {
  assert.deepEqual(mergeGame([a, b], c), [a, b, c]);
});

test('replaces an existing game in place, keeping the order', () => {
  const b2 = { id: 'b', title: 'B2' };
  assert.deepEqual(mergeGame([a, b, c], b2), [a, b2, c]);
});

test('works on an empty or missing list', () => {
  assert.deepEqual(mergeGame([], a), [a]);
  assert.deepEqual(mergeGame(undefined, a), [a]);
});

test('does not mutate the input list', () => {
  const list = [a, b];
  mergeGame(list, { id: 'a', title: 'A2' });
  assert.deepEqual(list, [a, b]);
});

// --add <game> [--baseline <control>]
const base = { id: 'z', title: 'Z (single agent)' };

test('merge export: without a baseline it only merges the game and keeps the existing baselines', () => {
  const out = mergeExport({ games: [a, b], baselines: { z: base } }, c);
  assert.deepEqual(out, { games: [a, b, c], baselines: { z: base } });
});

test('merge export: a baseline goes into baselines (not the list) and the game points at it', () => {
  const out = mergeExport({ games: [a, b] }, c, base);
  assert.deepEqual(out.games, [a, b, { ...c, baseline: 'z' }]);
  assert.deepEqual(out.baselines, { z: base });
});

test('merge export: refreshing a game without --baseline keeps the baseline it already had', () => {
  const out = mergeExport({ games: [{ ...a, baseline: 'z' }, b], baselines: { z: base } }, { id: 'a', title: 'A2' });
  assert.deepEqual(out.games[0], { id: 'a', title: 'A2', baseline: 'z' });
  assert.deepEqual(out.baselines, { z: base });
});

test('merge export: a baseline replaces the previous one with the same id and leaves the games list if it was there', () => {
  const out = mergeExport({ games: [a, { id: 'z', title: 'old' }], baselines: { z: { id: 'z', title: 'old' } } }, b, base);
  assert.deepEqual(out.games, [a, { ...b, baseline: 'z' }]);
  assert.deepEqual(out.baselines, { z: base });
});

test('merge export: works on a missing file and does not mutate the input', () => {
  assert.deepEqual(mergeExport(undefined, a), { games: [a], baselines: {} });
  const existing = { games: [a], baselines: {} };
  mergeExport(existing, b, base);
  assert.deepEqual(existing, { games: [a], baselines: {} });
});
