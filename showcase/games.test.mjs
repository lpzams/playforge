import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mergeGame } from './games.mjs';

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
