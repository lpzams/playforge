// The showcase's extra story lines (refused outbound requests, time and tokens). Mirrors the cases in
// web/src/story/story.test.ts so the static site words them exactly like the local app.
// Run: node --test showcase/story-lines.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import lines from './site/story-lines.js';

const { blockedLine, formatTokens, runCost, costLine, duration } = lines;

let seq = 0;
const t0 = Date.parse('2026-11-16T09:00:00Z');
const ev = (type, payload, atSec, source = 'system') =>
  ({ seq: ++seq, ts: new Date(t0 + atSec * 1000).toISOString(), type, source, payload });
const step = (type, at, extra = {}) => ev('STEP_STARTED', { type, trigger: 'NONE', round: 0, resume: false, ...extra }, at);
const done = (at) => ev('STEP_FINISHED', { status: 'DONE' }, at);

test('blocked line: sums the counts and lists distinct targets, with the port unless it is 443', () => {
  assert.equal(blockedLine([
    ev('NETWORK_BLOCKED', { requests: [{ host: 'evil.com', port: 443, count: 2 }, { host: 'x.io', port: 8080, count: 1 }] }, 9),
  ]), '拦截了 3 次外联：evil.com、x.io:8080');
});

test('blocked line: merges repeated targets across events; a missing count counts once', () => {
  assert.equal(blockedLine([
    ev('NETWORK_BLOCKED', { requests: [{ host: 'evil.com', port: 443, count: 2 }] }, 5),
    ev('TOOL_CALL', { name: 'Bash' }, 6),
    ev('NETWORK_BLOCKED', { requests: [{ host: 'evil.com', port: 443 }, { host: 'cdn.x', port: 80, count: 4 }] }, 9),
  ]), '拦截了 7 次外联：evil.com、cdn.x:80');
});

test('blocked line: empty without NETWORK_BLOCKED events (older runs)', () => {
  assert.equal(blockedLine([ev('TOOL_CALL', { name: 'Bash' }, 1)]), '');
  assert.equal(blockedLine([ev('NETWORK_BLOCKED', {}, 1)]), '');
  assert.equal(blockedLine([]), '');
});

test('formatTokens abbreviates with 万 / 千', () => {
  assert.equal(formatTokens(341_000), '34.1 万');
  assert.equal(formatTokens(8_700), '8.7 千');
  assert.equal(formatTokens(950), '950');
  assert.equal(formatTokens(0), '0');
  assert.equal(formatTokens(2_000_000), '200 万');
  assert.equal(formatTokens(1_000), '1 千');
  assert.equal(formatTokens(9_990), '1 万');
});

test('duration matches the app', () => {
  assert.equal(duration(400), '不到 1 秒');
  assert.equal(duration(45_000), '45 秒');
  assert.equal(duration(161_000), '2 分 41 秒');
});

test('cost: sums USAGE per engine (Claude first) and times the run as the sum of its steps', () => {
  const c = runCost([
    ev('RUN_STARTED', {}, 0),
    step('CODE', 1),
    ev('USAGE', { inputTokens: 300_000, outputTokens: 8_000 }, 60, 'claude'),
    done(61),
    step('REVIEW', 61),
    ev('USAGE', { inputTokens: 12_000, outputTokens: 950 }, 90, 'codex'),
    done(91),
    step('FIX', 91, { trigger: 'REVIEW' }),
    ev('USAGE', { inputTokens: 41_000, outputTokens: 700 }, 150, 'claude'),
    done(161),
    ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 162),
  ]);
  assert.equal(c.ms, 160_000);
  assert.deepEqual(c.engines, [
    { source: 'claude', label: 'Claude', inputTokens: 341_000, outputTokens: 8_700 },
    { source: 'codex', label: 'Codex', inputTokens: 12_000, outputTokens: 950 },
  ]);
  assert.equal(costLine(c), '用时 2 分 40 秒 · Claude 输入 34.1 万 / 输出 8.7 千 token · Codex 输入 1.2 万 / 输出 950 token');
});

test('cost: the downtime between an interrupted step and its resumption is not counted', () => {
  const c = runCost([
    ev('RUN_STARTED', {}, 0),
    step('CODE', 0),
    ev('TOOL_CALL', { name: 'Bash' }, 20), // last sign of life before the restart
    step('CODE', 500, { resume: true }),
    ev('USAGE', { inputTokens: 5_000, outputTokens: 400 }, 520, 'claude'),
    done(525),
    ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 526),
  ]);
  assert.equal(c.ms, 45_000);
  assert.equal(costLine(c), '用时 45 秒 · Claude 输入 5 千 / 输出 400 token');
});

test('cost: a prefix of the log (replay) counts the open step up to the latest event', () => {
  const c = runCost([
    ev('RUN_STARTED', {}, 0),
    step('CODE', 1),
    ev('USAGE', { inputTokens: 5_000, outputTokens: 400 }, 46, 'claude'),
  ]);
  assert.equal(costLine(c), '用时 45 秒 · Claude 输入 5 千 / 输出 400 token');
});

test('cost: no token part without USAGE; nothing at all without steps', () => {
  assert.equal(costLine(runCost([ev('RUN_STARTED', {}, 0), step('COMMIT', 0), done(2), ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 2)])), '用时 2 秒');
  assert.equal(costLine(runCost([ev('RUN_STARTED', {}, 0)])), '');
  assert.equal(costLine(runCost([])), '');
});
