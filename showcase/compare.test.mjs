// Compare (single agent vs PlayForge) and the architecture page's timeline, derived from the run events only.
// Run: node --test showcase/compare.test.mjs
import { test } from 'node:test';
import assert from 'node:assert/strict';
import Compare from './site/compare.js';

let seq = 0;
const t0 = Date.parse('2026-11-23T09:00:00Z');
const ev = (type, payload, atSec, source = 'system') =>
  ({ seq: ++seq, ts: new Date(t0 + atSec * 1000).toISOString(), type, source, payload });
const step = (type, at, extra = {}) => ev('STEP_STARTED', { type, trigger: 'NONE', round: 0, resume: false, stepId: seq + 100, ...extra }, at);
const done = (at) => ev('STEP_FINISHED', { status: 'DONE' }, at);

const CHECKS = ['build', 'load', 'probe', 'not_blank', 'action:left', 'action:right', 'restart', 'no_errors'];
const checks = (failing = {}) => CHECKS.map((name) => ({ name, passed: !(name in failing), detail: failing[name] || '' }));
const ai = (results, extra = {}) => ({
  ran: true, inconclusive: false, waived: false, skipped: false, error: null,
  assertions: results.map(([message, passed]) => ({ message, passed })), ...extra,
});
const playtest = (checkList, aiPlay) => ev('PLAYTEST_RESULT', { passed: checkList.every((c) => c.passed), checks: checkList, aiPlay }, 0);
const at = (e, sec) => ({ ...e, ts: new Date(t0 + sec * 1000).toISOString() });

const ASSERTS = ['Pressing left moves the basket left', 'Catching a coin increases the score', 'Space restarts after game over'];

/** PlayForge: CODE → REVIEW (2 blockers, 1 suggestion) → FIX 1 → REVIEW clean → PLAYTEST (AI 1 failed) → FIX 2 → PLAYTEST ok → COMMIT. */
function platformRun() {
  return {
    id: 1, status: 'SUCCEEDED', pipeline: 'FULL', steps: [],
    events: [
      ev('RUN_STARTED', {}, 0),
      step('CODE', 1),
      ev('FILE_CHANGED', { path: 'src/main.js' }, 5), ev('FILE_CHANGED', { path: 'src/scenes/Game.js' }, 6), ev('FILE_CHANGED', { path: 'src/main.js' }, 7),
      done(30),
      step('REVIEW', 30),
      ev('REVIEW_RESULT', { issues: [
        { severity: 'BLOCKER', file: 'src/main.js', line: 12, message: 'Space after game over only calls reset(). The player must press twice.' },
        { severity: 'BLOCKER', file: 'src/scenes/Game.js', line: null, message: 'Coins spawn outside the canvas' },
        { severity: 'SUGGESTION', file: 'src/main.js', line: 3, message: 'Extract constants' },
      ] }, 50),
      ev('NETWORK_BLOCKED', { requests: [{ host: 'ab.chatgpt.com', port: 443, count: 2 }, { host: '*.oaiusercontent.com', port: 443, count: 1 }] }, 51),
      done(52),
      step('FIX', 52, { round: 1, trigger: 'REVIEW' }), done(60),
      step('REVIEW', 60, { round: 1 }), ev('REVIEW_RESULT', { issues: [] }, 70), done(70),
      step('PLAYTEST', 70, { round: 1 }),
      at(playtest(checks(), ai([[ASSERTS[0], true], [ASSERTS[1], false], [ASSERTS[2], true]])), 90),
      done(91),
      step('FIX', 91, { round: 2, trigger: 'PLAYTEST' }), done(100),
      step('PLAYTEST', 100, { round: 2 }),
      at(playtest(checks(), ai(ASSERTS.map((m) => [m, true]))), 120),
      ev('FUN_SCORE', { scores: { fit: 5, difficulty: 3, visuals: 4, feedback: 3 }, summary: 'ok' }, 125),
      done(126),
      step('COMMIT', 126, { round: 2 }), done(127),
      ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 127),
    ],
  };
}

/** Single agent: CODE → PLAYTEST (report only: restart failed, AI 2 of 4 failed) → COMMIT. */
function baselineRun() {
  return {
    id: 2, status: 'SUCCEEDED', pipeline: 'SINGLE', steps: [],
    events: [
      ev('RUN_STARTED', {}, 0),
      step('CODE', 1), ev('FILE_CHANGED', { path: 'src/main.js' }, 5), done(28),
      step('PLAYTEST', 28),
      at(playtest(checks({ restart: 'state after restart differs' }), ai([
        ['Pressing left moves the basket left', true],
        ['Catching a coin increases the score', false],
        ['Missing three coins ends the game', false],
        ['The score is shown', true],
      ])), 50),
      ev('FUN_SCORE', { scores: { fit: 3, difficulty: 2, visuals: 3, feedback: 2 }, summary: 'meh' }, 55),
      done(56),
      step('COMMIT', 56), done(57),
      ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 57),
    ],
  };
}

test('metrics: hard checks, AI assertions and judge scores from the run\'s last playtest', () => {
  const m = Compare.metrics(baselineRun());
  assert.equal(m.checks.passed, 7);
  assert.equal(m.checks.total, 8);
  assert.deepEqual(m.checks.failed.map((c) => c.name), ['restart']);
  assert.equal(m.checks.failed[0].text, '重新开始后，游戏没有回到初始状态');
  assert.equal(m.ai.state, 'ran');
  assert.equal(m.ai.passed, 2);
  assert.equal(m.ai.total, 4);
  assert.deepEqual(m.ai.failed, ['Catching a coin increases the score', 'Missing three coins ends the game']);
  assert.deepEqual(m.fun.scores, { fit: 3, difficulty: 2, visuals: 3, feedback: 2 });

  const p = Compare.metrics(platformRun());
  assert.equal(p.checks.passed, 8);
  assert.equal(p.ai.passed, 3);
  assert.equal(p.ai.total, 3);
  assert.deepEqual(p.ai.failed, []);
  assert.equal(p.reviews, 2);
  assert.equal(p.fixes, 2);
  assert.equal(Compare.metrics(baselineRun()).reviews, 0);
});

test('metrics: AI play skipped or inconclusive, and a run without a playtest', () => {
  const run = (aiPlay) => ({ events: [step('PLAYTEST', 0), playtest(checks(), aiPlay)] });
  assert.equal(Compare.metrics(run(ai([], { skipped: true }))).ai.state, 'skipped');
  assert.equal(Compare.metrics(run(null)).ai.state, 'skipped');
  assert.equal(Compare.metrics(run(ai([], { inconclusive: true }))).ai.state, 'inconclusive');
  assert.equal(Compare.metrics(run(ai([['x', false]], { waived: true }))).ai.waived, true);
  const none = Compare.metrics({ events: [step('CODE', 0)] });
  assert.equal(none.checks.total, 0);
  assert.equal(none.ai.state, 'skipped');
  assert.equal(none.fun, null);
});

test('metric lines', () => {
  const m = Compare.metrics(baselineRun());
  assert.equal(Compare.checksLine(m), '硬性检查 7/8 项通过');
  assert.equal(Compare.aiLine(m), 'AI 实玩 2/4 项通过');
  assert.equal(Compare.aiLine({ ai: { state: 'skipped' } }), 'AI 实玩没有运行');
  assert.equal(Compare.aiLine({ ai: { state: 'inconclusive' } }), 'AI 实玩无结论（脚本没能跑完）');
});

test('differences: checks and identical assertions that pass on the right but failed on the left', () => {
  const d = Compare.differences(baselineRun(), platformRun());
  assert.deepEqual(d.fixed, [
    { layer: 'probe', label: '硬性检查（探针）', text: '重新开始后，游戏没有回到初始状态' },
    { layer: 'ai', label: 'AI 实玩', text: 'Catching a coin increases the score' },
  ]);
  // The two AI players write their own scripts: a left failure without the same assertion on the right is listed apart.
  assert.deepEqual(d.leftOnly, ['Missing three coins ends the game']);
});

test('differences: every issue the platform intercepted, with the layer that caught it and the fix round', () => {
  const d = Compare.differences(baselineRun(), platformRun());
  assert.deepEqual(d.intercepted, [
    { layer: 'review', label: '交叉审查（Codex）', text: 'Space after game over only calls reset().', loc: 'src/main.js:12', fix: '修复循环第 1 轮修好' },
    { layer: 'review', label: '交叉审查（Codex）', text: 'Coins spawn outside the canvas', loc: 'src/scenes/Game.js', fix: '修复循环第 1 轮修好' },
    { layer: 'ai', label: 'AI 实玩', text: 'Catching a coin increases the score', loc: null, fix: '修复循环第 2 轮修好' },
  ]);
});

test('intercepted: a failed hard check fixed over two rounds, a blocker repeated until rounds run out, a waived assertion', () => {
  const run = { events: [
    step('CODE', 0), done(1),
    step('REVIEW', 1), ev('REVIEW_RESULT', { issues: [{ severity: 'BLOCKER', file: 'a.js', line: 1, message: 'Bad' }] }, 2), done(2),
    step('FIX', 2, { round: 1, trigger: 'REVIEW' }), done(3),
    step('REVIEW', 3, { round: 1 }), ev('REVIEW_RESULT', { issues: [{ severity: 'BLOCKER', file: 'a.js', line: 1, message: 'Still bad' }] }, 4), done(4),
    step('PLAYTEST', 4, { round: 1 }), at(playtest(checks({ 'action:left': 'no reaction' }), ai([['Score goes up', false]])), 5), done(5),
    step('FIX', 5, { round: 2, trigger: 'PLAYTEST' }), done(6),
    step('PLAYTEST', 6, { round: 2 }), at(playtest(checks({ 'action:left': 'no reaction' }), ai([['Score goes up', false]])), 7), done(7),
    step('FIX', 7, { round: 3, trigger: 'PLAYTEST' }), done(8),
    step('PLAYTEST', 8, { round: 3 }), at(playtest(checks(), ai([['Score goes up', false]], { waived: true })), 9), done(9),
    step('COMMIT', 9), done(10),
  ] };
  const items = Compare.intercepted(run);
  assert.deepEqual(items.map((i) => [i.layer, i.text, i.fix]), [
    ['review', 'Bad', '修复循环第 1 轮后不再报这一条'],
    ['review', 'Still bad', '审查轮数用完，交给试玩结果仲裁'],
    ['probe', '按←键后，游戏没有任何反应', '修复循环第 2–3 轮修好'],
    ['ai', 'Score goes up', '修复轮数用完，按硬性检查放行'],
  ]);
});

test('intercepted: nothing for a single-agent run (no review, report-only playtest is not an interception)', () => {
  assert.deepEqual(Compare.intercepted(baselineRun()), []);
});

test('timeline: one row per step plus the gateway and the event log, each with its layer, diagram parts and text', () => {
  const rows = Compare.timeline(platformRun());
  assert.deepEqual(rows.map((r) => [r.tag, r.layer, r.text]), [
    ['CODE', 'write', 'CODE：状态机派 Claude 在沙箱里写第一版，改动 2 个文件 → REVIEW'],
    ['REVIEW', 'review', 'REVIEW 第 1 轮：Codex 指出 2 个必须修改的问题（另有 1 条建议） → 状态机进入 FIX'],
    ['NETWORK_BLOCKED', 'egress', 'NETWORK_BLOCKED → 网关拦下 3 次外联：ab.chatgpt.com、*.oaiusercontent.com'],
    ['FIX', 'fix', 'FIX 第 1 轮：Claude 按审查意见修改 → REVIEW'],
    ['REVIEW', 'review', 'REVIEW 第 2 轮：Codex 没有发现必须修改的问题 → 状态机进入 PLAYTEST'],
    ['PLAYTEST', 'playtest', 'PLAYTEST：8 项硬性检查通过，AI 实玩 1 项未过 → FIX'],
    ['FIX', 'fix', 'FIX 第 2 轮：Claude 按试玩报告修复 → PLAYTEST'],
    ['PLAYTEST', 'playtest', 'PLAYTEST：8 项硬性检查通过，AI 实玩 3 项全部通过；AI 评委打分（只报告） → COMMIT'],
    ['COMMIT', 'commit', 'COMMIT：提交到 Git，导出可以玩的预览'],
    ['EVENTS', 'events', `全程 ${platformRun().events.length} 条事件落库，回放就来自这里`],
  ]);
  assert.ok(rows[0].parts.includes('eng-claude') && rows[0].parts.includes('sandbox') && rows[0].parts.includes('planner'));
  assert.ok(rows[1].parts.includes('eng-codex') && rows[1].parts.includes('review'));
  assert.deepEqual(rows[2].parts, ['egress', 'sandbox']);
  assert.ok(rows[5].parts.includes('probe') && rows[5].parts.includes('aiplayer'));
  assert.ok(rows[7].parts.includes('eng-play'));
  assert.ok(rows[8].parts.includes('git'));
  assert.ok(rows[9].parts.includes('events'));
  assert.equal(rows[1].bad, true);
  assert.equal(rows[4].bad, false);
});

test('timeline: failed hard checks, the single-agent pipeline, a resumed step and a failed run', () => {
  const single = Compare.timeline(baselineRun());
  assert.deepEqual(single.map((r) => r.text).slice(0, 3), [
    'CODE：状态机派 Claude 在沙箱里写第一版，改动 1 个文件 → PLAYTEST',
    'PLAYTEST：硬性检查 1 项未过（重新开始），AI 实玩 2 项未过；AI 评委打分（只报告）。对照组只记录，不触发修复 → COMMIT',
    'COMMIT：提交到 Git，导出可以玩的预览',
  ]);
  const failed = Compare.timeline({ status: 'FAILED', events: [
    step('CODE', 0), done(1),
    step('PLAYTEST', 1), at(playtest(checks({ 'action:left': 'x', no_errors: 'TypeError' }), ai([], { skipped: true })), 2),
    step('PLAYTEST', 3, { resume: true }), at(playtest(checks({ 'action:left': 'x' }), null), 4),
    ev('RUN_FINISHED', { status: 'FAILED' }, 5),
  ] });
  assert.equal(failed[1].text, 'PLAYTEST：硬性检查 2 项未过（按键 left、无报错） → PLAYTEST');
  assert.equal(failed[2].text, 'PLAYTEST（服务重启后从断点续跑）：硬性检查 1 项未过（按键 left） → 运行失败');
  assert.ok(failed[2].parts.includes('planner'));
});

test('timeline: a follow-up run writes changes instead of a first version', () => {
  const rows = Compare.timeline({ instruction: 'make it faster', events: [step('CODE', 0), done(1)] }, 1);
  assert.equal(rows[0].text, 'CODE：状态机派 Claude 在沙箱里按修改需求改代码');
});

test('summary for the architecture page: what the single agent shipped and which layers caught it here', () => {
  assert.equal(Compare.summary(baselineRun(), platformRun()),
    '同样的模型单独交付时：硬性检查 7/8 项通过，AI 实玩 2/4 项通过（没过：重新开始后，游戏没有回到初始状态；Catching a coin increases the score；Missing three coins ends the game）。'
    + '在这里由交叉审查（Codex）拦下 2 个问题、AI 实玩拦下 1 个问题，经过 2 轮修复循环后交付：硬性检查 8/8 项通过，AI 实玩 3/3 项通过。');
});

test('layer labels are the ones shown on the pages', () => {
  assert.deepEqual(Compare.LAYER_LABELS, { review: '交叉审查（Codex）', probe: '硬性检查（探针）', ai: 'AI 实玩' });
});
