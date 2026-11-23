// Run: node --test eval/metrics.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { summarizeRun, aggregate, failureReason, renderMarkdown, outage, finishedNow, pipelineArg, createProjectBody } from './metrics.mjs';

const T0 = Date.parse('2026-11-21T10:00:00Z');
const at = (s) => new Date(T0 + s * 1000).toISOString();
const step = (type, status = 'DONE', trigger = 'NONE', ok = null) => ({ type, status, trigger, ok, round: 0, id: 0 });
const ev = (type, payload, source = 'system') => ({ type, payload, source, seq: 0, runId: 1, ts: at(0) });
const run = (status, steps, error = null, secs = 120) =>
  ({ id: 1, status, error, startedAt: at(0), finishedAt: at(secs), steps });
const playtest = (hardOk, ai) => ev('PLAYTEST_RESULT', {
  passed: hardOk && !(ai && ai.assertions && ai.assertions.some((a) => !a.passed) && !ai.waived),
  checks: [{ name: 'build', passed: true }, { name: 'action:left', passed: hardOk, detail: hardOk ? '' : '没反应' }],
  aiPlay: ai,
});
const meta = { id: 'snake-1', genre: '贪吃蛇', level: 1 };

test('a clean first-try success', () => {
  const s = summarizeRun(meta, run('SUCCEEDED', [step('CODE'), step('REVIEW'), step('PLAYTEST'), step('COMMIT')]), [
    ev('USAGE', { inputTokens: 1000, outputTokens: 200 }, 'claude'),
    ev('USAGE', { inputTokens: 500, outputTokens: 50 }, 'codex'),
    playtest(true, { assertions: [{ message: '能转向', passed: true }] }),
    ev('FUN_SCORE', { scores: { fit: 4, difficulty: 3, visuals: 3, feedback: 4 } }),
  ]);
  assert.equal(s.succeeded, true);
  assert.equal(s.seconds, 120);
  assert.equal(s.reviews, 1);
  assert.equal(s.reviewFixes, 0);
  assert.equal(s.playtestFixes, 0);
  assert.equal(s.firstTry, true);
  assert.equal(s.aiCaught, 0);
  assert.deepEqual(s.tokens, { input: 1500, output: 250 });
  assert.equal(s.fun, 3.5);
  assert.equal(s.failure, null);
});

test('the AI player catches a bug the hard checks let through, and it gets fixed', () => {
  const s = summarizeRun(meta, run('SUCCEEDED', [
    step('CODE'), step('REVIEW'), step('FIX', 'DONE', 'REVIEW'), step('REVIEW'),
    step('PLAYTEST'), step('FIX', 'DONE', 'PLAYTEST'), step('PLAYTEST'), step('COMMIT'),
  ]), [
    playtest(true, { assertions: [{ message: '吃到食物变长', passed: false }] }),
    playtest(true, { assertions: [{ message: '吃到食物变长', passed: true }] }),
    ev('NETWORK_BLOCKED', { requests: [{ host: '*.chatgpt.com', port: 443, count: 2 }, { host: 'x.io', port: 443, count: 1 }] }),
  ]);
  assert.equal(s.reviews, 2);
  assert.equal(s.reviewFixes, 1);
  assert.equal(s.playtestFixes, 1);
  assert.equal(s.firstTry, false);
  assert.equal(s.aiCaught, 1);
  assert.equal(s.aiCaughtFixed, true);
  assert.equal(s.blocked, 3);
});

test('AI findings that were waived, inconclusive or skipped are not counted as caught', () => {
  const s = summarizeRun(meta, run('SUCCEEDED', [step('CODE'), step('PLAYTEST'), step('COMMIT')]), [
    playtest(true, { assertions: [{ message: 'x', passed: false }], waived: true }),
    playtest(true, { inconclusive: true }),
    playtest(false, { skipped: 'hard checks failed' }),
  ]);
  assert.equal(s.aiCaught, 0);
});

test('failure reasons are grouped into a few readable kinds', () => {
  assert.equal(failureReason({ status: 'FAILED', error: 'run timeout' }, []), '整体超时');
  assert.equal(failureReason({ status: 'FAILED', error: 'CODE step failed: rate limited' }, []), 'CODE 步骤出错');
  assert.equal(failureReason({ status: 'FAILED', error: 'internal error: boom' }, []), '平台内部错误');
  assert.equal(failureReason({ status: 'CANCELLED', error: null }, []), '已取消');
  assert.equal(failureReason({ status: 'FAILED', error: 'sandbox lost 3 times: CODE step lost its sandbox' }, []), '沙箱容器反复失效');
  assert.equal(failureReason({ status: 'FAILED', error: 'playtest still failing after 2 fix attempts' },
    [playtest(false, null)]), '试玩修复后仍未通过：按键 left');
  assert.equal(failureReason({ status: 'SUCCEEDED', error: null }, []), null);
});

test('aggregate: rates, timing, AI catches, failure kinds, per genre and level', () => {
  const ok = (id, genre, level, secs, extra = {}) =>
    ({ id, genre, level, succeeded: true, seconds: secs, reviews: 1, reviewFixes: 0, playtestFixes: 0, firstTry: true,
      aiCaught: 0, aiCaughtFixed: false, tokens: { input: 100, output: 10 }, fun: 3, blocked: 0, failure: null, ...extra });
  const bad = (id, genre, level, failure) =>
    ({ ...ok(id, genre, level, 600), succeeded: false, firstTry: false, fun: null, failure });
  const a = aggregate([
    ok('a', '贪吃蛇', 1, 100),
    ok('b', '贪吃蛇', 2, 200, { aiCaught: 2, aiCaughtFixed: true, firstTry: false, playtestFixes: 2 }),
    ok('c', '射击', 3, 300, { reviewFixes: 2, firstTry: false }),
    bad('d', '射击', 3, '整体超时'),
  ]);
  assert.equal(a.total, 4);
  assert.equal(a.succeeded, 3);
  assert.equal(a.successRate, 0.75);
  assert.equal(a.firstTryRate, 0.25);
  assert.equal(a.medianSeconds, 250);
  assert.equal(a.aiCaughtRuns, 1);
  assert.equal(a.aiCaughtFixedRuns, 1);
  assert.equal(a.meanPlaytestFixes, 0.5);
  assert.deepEqual(a.failures, { 整体超时: 1 });
  assert.deepEqual(a.byGenre['射击'], { total: 2, succeeded: 1 });
  assert.deepEqual(a.byLevel[3], { total: 2, succeeded: 1 });
  assert.equal(a.meanFun, 3);
});

test('two runs in a row failing on the same engine step stop the batch (outage, not the games)', () => {
  assert.equal(outage(['REVIEW 步骤出错', 'REVIEW 步骤出错']), 'REVIEW 步骤出错');
  assert.equal(outage([null, 'REVIEW 步骤出错']), null);
  assert.equal(outage(['REVIEW 步骤出错', null, 'REVIEW 步骤出错']), null);
  assert.equal(outage(['试玩修复后仍未通过：按键 left', '试玩修复后仍未通过：按键 left']), null); // a game problem
  assert.equal(outage(['平台内部错误', '平台内部错误']), '平台内部错误');
  assert.equal(outage(['CODE 步骤出错']), null);
});

test('the markdown report states the headline numbers', () => {
  const md = renderMarkdown(aggregate([
    { id: 'a', genre: '贪吃蛇', level: 1, succeeded: true, seconds: 100, reviews: 1, reviewFixes: 0, playtestFixes: 1,
      firstTry: false, aiCaught: 1, aiCaughtFixed: true, tokens: { input: 100, output: 10 }, fun: 4, blocked: 0, failure: null },
  ]), { date: '2026-11-21', label: 'test' });
  assert.match(md, /成功率.*100%/);
  assert.match(md, /AI 试玩/);
  assert.match(md, /贪吃蛇/);
});

test('only runs that finish during this invocation feed the outage check', () => {
  const done = (status) => ({ run: { status }, events: [] });
  const started = { runId: 7 }; // created earlier, still going
  // finished in an earlier invocation and skipped now: does not count
  assert.equal(finishedNow(done('FAILED'), done('FAILED')), false);
  assert.equal(finishedNow(done('SUCCEEDED'), done('SUCCEEDED')), false);
  // finished now: a fresh prompt, or a run an earlier invocation left going
  assert.equal(finishedNow(null, done('FAILED')), true);
  assert.equal(finishedNow(started, done('SUCCEEDED')), true);
  assert.equal(finishedNow({ run: { status: 'RUNNING' } }, done('CANCELLED')), true);
  // not finished (or its events are missing): nothing to count
  assert.equal(finishedNow(null, started), false);
  assert.equal(finishedNow(null, null), false);
  assert.equal(finishedNow(null, { run: { status: 'FAILED' } }), false);
});

test('--pipeline single makes the projects single-agent control groups; the default sends nothing', () => {
  assert.equal(pipelineArg(undefined), null);
  assert.equal(pipelineArg('full'), null);
  assert.equal(pipelineArg('single'), 'SINGLE');
  assert.equal(pipelineArg('SINGLE'), 'SINGLE');
  assert.throws(() => pipelineArg('solo'), /--pipeline/);
  assert.throws(() => pipelineArg(true), /--pipeline/); // flag given without a value
  assert.deepEqual(createProjectBody('贪吃蛇', null), { prompt: '贪吃蛇' });
  assert.deepEqual(createProjectBody('贪吃蛇', 'SINGLE'), { prompt: '贪吃蛇', pipeline: 'SINGLE' });
});

test('a control-group report says so in its title', () => {
  const agg = aggregate([]);
  assert.match(renderMarkdown(agg, { date: '2026-11-23', label: 'solo', pipeline: 'SINGLE' }).split('\n')[0], /单 Agent 对照/);
  assert.doesNotMatch(renderMarkdown(agg, { date: '2026-11-23', label: 'full' }), /单 Agent 对照/);
});
