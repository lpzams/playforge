import { describe, expect, it } from 'vitest';
import type { RunEvent } from '../api/types';
import { AUDIT_ACTOR, adviceFor, buildStory, checkName, costLine, duration, failText, failureKind, formatTokens, runCost, scoreLine } from './story';

let seq = 0;
const t0 = Date.parse('2026-11-16T09:00:00Z');
function ev(type: string, payload: Record<string, unknown>, atSec: number, source = 'system'): RunEvent {
  return { runId: 1, seq: ++seq, ts: new Date(t0 + atSec * 1000).toISOString(), type, source, payload };
}
const step = (type: string, at: number, trigger = 'NONE') => ev('STEP_STARTED', { type, trigger, round: 0 }, at);

describe('story', () => {
  it('a single-agent run: the playtest only records, and a failing one is still committed', () => {
    const events = [
      ev('RUN_STARTED', {}, 0),
      step('CODE', 1),
      ev('STEP_FINISHED', { status: 'DONE' }, 20),
      step('PLAYTEST', 20),
      ev('PLAYTEST_RESULT', { passed: false, reportOnly: true, checks: [{ name: 'load', passed: true }, { name: 'restart', passed: false }] }, 30),
      ev('STEP_FINISHED', { status: 'DONE' }, 31),
      step('COMMIT', 31),
      ev('RUN_FINISHED', { status: 'SUCCEEDED', commit: 'abc1234def' }, 32),
    ];
    const s = buildStory(events, { previewBase: null, single: true });
    expect(s.entries.map((e) => e.actor)).toEqual(['Claude', '自动试玩', 'Git']);
    expect(s.entries[1].time).toBe('11 秒 · 仅记录，不触发修复');
    expect(s.entries[1].lines).toEqual(['试玩没有通过：']);
    expect(s.entries[1].failures).toHaveLength(1);
    expect(s.entries[2].lines[0]).toBe('提交 abc1234，游戏上线。');
    // The flag on the event alone is enough (replays without the run at hand).
    expect(buildStory(events, { previewBase: null }).entries[1].time).toContain('仅记录，不触发修复');
  });

  it("a single-agent run's review is an audit: listed like a review, never leading to a fix", () => {
    const events = [
      ev('RUN_STARTED', {}, 0),
      step('CODE', 1),
      ev('STEP_FINISHED', { status: 'DONE' }, 20),
      step('PLAYTEST', 20),
      ev('PLAYTEST_RESULT', { passed: true, reportOnly: true, checks: [{ name: 'load', passed: true }] }, 30),
      ev('STEP_FINISHED', { status: 'DONE' }, 31),
      step('REVIEW', 31),
      ev('REVIEW_RESULT', { audit: true, parsed: true, blockers: 1, issues: [
        { severity: 'BLOCKER', file: 'src/main.js', line: 7, message: '重开后分数没清零' },
        { severity: 'SUGGESTION', file: null, line: null, message: '加点音效' },
      ] }, 51),
      ev('STEP_FINISHED', { status: 'DONE' }, 51),
      step('COMMIT', 51),
      ev('STEP_FINISHED', { status: 'DONE' }, 52),
      ev('RUN_FINISHED', { status: 'SUCCEEDED', commit: 'abc1234def' }, 52),
    ];
    const s = buildStory(events, { previewBase: null, single: true });
    expect(s.entries.map((e) => e.actor)).toEqual(['Claude', '自动试玩', AUDIT_ACTOR, 'Git']);
    expect(AUDIT_ACTOR).toBe('Codex 审计（仅记录，不修复）');
    expect(s.entries[2].time).toBe('20 秒');
    expect(s.entries[2].lines).toEqual(['指出 1 个必须修改的问题，没有修复：']);
    expect(s.entries[2].quotes).toEqual([{ loc: 'src/main.js:7', text: '重开后分数没清零' }, { loc: null, text: '加点音效' }]);
    expect(s.entries[3].lines[0]).toBe('提交 abc1234，游戏上线。');
    // The flag on the event alone is enough.
    expect(buildStory(events, { previewBase: null }).entries[2].actor).toBe(AUDIT_ACTOR);
  });

  it('a clean, a running and a failed audit', () => {
    const clean = buildStory([step('REVIEW', 0), ev('REVIEW_RESULT', { audit: true, issues: [] }, 9), ev('STEP_FINISHED', { status: 'DONE' }, 9)],
      { previewBase: null, single: true });
    expect(clean.entries[0].lines).toEqual(['审计没有发现问题。']);
    const running = buildStory([step('REVIEW', 0)], { previewBase: null, single: true });
    expect(running.entries[0]).toMatchObject({ actor: AUDIT_ACTOR, running: true, lines: ['正在审计代码…'] });
    const failed = buildStory([step('REVIEW', 0), ev('STEP_FINISHED', { status: 'FAILED', error: 'codex down' }, 3), step('COMMIT', 3)],
      { previewBase: null, single: true });
    expect(failed.entries[0]).toMatchObject({ actor: AUDIT_ACTOR, bad: true });
    expect(failed.entries[0].lines[0]).toBe('审计没有完成（不影响交付）：codex down');
  });

  it('an audit done after the run finished is its own entry after the commit', () => {
    const events = [
      ev('RUN_STARTED', {}, 0),
      step('CODE', 1),
      ev('STEP_FINISHED', { status: 'DONE' }, 20),
      step('PLAYTEST', 20),
      ev('PLAYTEST_RESULT', { passed: true, reportOnly: true, checks: [{ name: 'load', passed: true }] }, 30),
      ev('STEP_FINISHED', { status: 'DONE' }, 31),
      step('COMMIT', 31),
      ev('STEP_FINISHED', { status: 'DONE' }, 32),
      ev('RUN_FINISHED', { status: 'SUCCEEDED', commit: 'abc1234def' }, 32),
      ev('REVIEW_RESULT', { audit: true, parsed: true, blockers: 1, issues: [{ severity: 'BLOCKER', file: 'a.js', line: null, message: '没有接入探针' }] }, 9000),
      ev('LOG', { message: '审计审查：发现 1 个必须修改的问题，共 1 条意见（仅记录，不修复）' }, 9000),
    ];
    const s = buildStory(events, { previewBase: null, single: true });
    expect(s.entries.map((e) => e.actor)).toEqual(['Claude', '自动试玩', 'Git', AUDIT_ACTOR]);
    expect(s.entries[2].time).toBe('1 秒'); // the commit is not stretched to the audit
    expect(s.entries[3]).toMatchObject({ running: false, time: '事后补做', lines: ['指出 1 个必须修改的问题，没有修复：'] });
    expect(s.entries[3].quotes).toEqual([{ loc: 'a.js', text: '没有接入探针' }]);
    expect(s.finished).toBe('SUCCEEDED');
    expect(runCost(events).ms).toBe(31_000); // nor does it add to the run's time
  });

  it('an audit after the run that failed is told as such; without one nothing is added', () => {
    const base = [step('COMMIT', 0), ev('STEP_FINISHED', { status: 'DONE' }, 1), ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 1)];
    expect(buildStory(base, { previewBase: null, single: true }).entries).toHaveLength(1);
    const s = buildStory([...base, ev('LOG', { message: '审计审查失败：codex down' }, 50)], { previewBase: null, single: true });
    expect(s.entries[1]).toMatchObject({ actor: AUDIT_ACTOR, bad: true, lines: ['审计没有完成：codex down'] });
  });

  it('a normal run never says its playtest is record-only', () => {
    const s = buildStory([step('PLAYTEST', 0), ev('PLAYTEST_RESULT', { passed: true, checks: [{ name: 'load', passed: true }] }, 5)],
      { previewBase: null });
    expect(JSON.stringify(s.entries[0])).not.toContain('仅记录');
  });

  it('tells which outbound requests the sandbox network refused in a step', () => {
    const s = buildStory([
      ev('RUN_STARTED', {}, 0),
      step('CODE', 1),
      ev('NETWORK_BLOCKED', { requests: [{ host: 'evil.com', port: 443, count: 2 }, { host: 'x.io', port: 8080, count: 1 }] }, 9),
      ev('STEP_FINISHED', { status: 'DONE' }, 10),
      step('REVIEW', 10),
      ev('REVIEW_RESULT', { issues: [] }, 20),
      ev('STEP_FINISHED', { status: 'DONE' }, 20),
    ], { previewBase: null });
    expect(s.entries[0].blocked).toBe('拦截了 3 次外联：evil.com、x.io:8080');
    expect(s.entries[1].blocked).toBe('');
  });

  it('tells a finished run step by step with durations', () => {
    const s = buildStory([
      ev('RUN_STARTED', {}, 0),
      step('CODE', 1),
      ev('FILE_CHANGED', { path: 'src/main.js' }, 5, 'claude'),
      ev('FILE_CHANGED', { path: 'src/game.js' }, 6, 'claude'),
      ev('AGENT_TEXT', { text: '写好了贪吃蛇。' }, 20, 'claude'),
      step('REVIEW', 30),
      ev('REVIEW_RESULT', { issues: [{ severity: 'BLOCKER', file: 'src/main.js', line: 12, message: '空格不能重开' }] }, 50),
      step('FIX', 50, 'REVIEW'),
      step('REVIEW', 60),
      ev('REVIEW_RESULT', { issues: [] }, 70),
      step('PLAYTEST', 70),
      ev('PLAYTEST_RESULT', { passed: true, checks: [{ name: 'load', passed: true }, { name: 'action:left', passed: true }] }, 90),
      step('COMMIT', 90),
      ev('RUN_FINISHED', { status: 'SUCCEEDED', commit: 'abc1234def' }, 91),
    ], { previewBase: '/preview/p/' });

    expect(s.entries.map((e) => e.actor)).toEqual(['Claude', 'Codex', 'Claude', 'Codex', '自动试玩', 'Git']);
    expect(s.entries[0].lines[0]).toBe('根据需求写出了第一版，改动 2 个文件。');
    expect(s.entries[0].time).toBe('29 秒');
    expect(s.entries[1].lines[0]).toBe('指出 1 个必须修改的问题：');
    expect(s.entries[1].quotes).toEqual([{ loc: 'src/main.js:12', text: '空格不能重开' }]);
    expect(s.entries[2].lines[0]).toBe('按审查意见修改了代码。');
    expect(s.entries[3].lines[0]).toBe('复查了修改，没有再发现问题。');
    expect(s.entries[4].lines[0]).toBe('在浏览器里试玩了一遍，2 项硬性检查全部通过。');
    expect(s.entries[5].lines[0]).toBe('提交 abc1234，游戏上线。');
    expect(s.entries.every((e) => !e.running)).toBe(true);
    expect(s.note).toBe('写好了贪吃蛇。');
    expect(s.finished).toBe('SUCCEEDED');
  });

  it('marks the step in progress', () => {
    const s = buildStory([ev('RUN_STARTED', {}, 0), step('CODE', 1)], { previewBase: '/preview/p/' });
    expect(s.entries).toHaveLength(1);
    expect(s.entries[0].running).toBe(true);
    expect(s.entries[0].lines[0]).toBe('正在写代码…');
    expect(s.finished).toBeNull();
  });

  it('explains failed hard checks, the AI round and the judge', () => {
    const s = buildStory([
      step('PLAYTEST', 0),
      ev('PLAYTEST_RESULT', {
        passed: false,
        checks: [{ name: 'action:left', passed: false, detail: 'pressing ArrowLeft for 400ms changed no entities' }],
      }, 5),
      step('FIX', 5, 'PLAYTEST'),
      step('PLAYTEST', 20),
      ev('PLAYTEST_RESULT', {
        passed: true, checks: [{ name: 'load', passed: true }],
        aiPlay: {
          ran: true, inconclusive: false, waived: false,
          assertions: [{ message: '按 ← 键后篮子向左移动', passed: true }, { message: '漏掉三个金币后游戏结束', passed: true }],
          shots: [{ file: 'playtest/01-start.png', label: 'start' }],
        },
      }, 30),
      ev('FUN_SCORE', { scores: { fit: 5, difficulty: 3, visuals: 3, feedback: 4 }, summary: '能玩', suggestions: ['加音效'] }, 40),
    ], { previewBase: '/preview/p/' });

    const first = s.entries[0];
    expect(first.bad).toBe(true);
    expect(first.failures).toEqual([{ text: '按←键后，游戏没有任何反应', detail: '按键 left：pressing ArrowLeft for 400ms changed no entities' }]);
    expect(s.entries[1].lines[0]).toBe('按试玩报告修复了问题。');
    const ai = s.entries[2].ai!;
    expect(ai.lead).toBe('AI 试玩员又亲自玩了一局，2 项检查全部通过：');
    expect(ai.items.map((i) => i.text)).toEqual(['按 ← 键后篮子向左移动', '漏掉三个金币后游戏结束']);
    expect(ai.shots).toEqual([{ src: '/preview/p/playtest/01-start.png', label: 'start' }]);
    const judge = s.entries[3];
    expect(judge.actor).toBe('AI 评委');
    expect(judge.lines).toEqual(['契合度 5 · 难度 3 · 画面 3 · 反馈感 4', '能玩']);
    expect(judge.hints).toEqual(['加音效']);
  });

  it('only the latest build has screenshots on disk', () => {
    const events = [step('PLAYTEST', 0), ev('PLAYTEST_RESULT', {
      passed: true, checks: [], aiPlay: { ran: true, assertions: [{ message: 'x', passed: true }], shots: [{ file: 'playtest/01-start.png', label: 'start' }] },
    }, 5)];
    expect(buildStory(events, { previewBase: null }).entries[0].ai!.shots).toEqual([]);
  });

  it('says why the AI round did not count', () => {
    const inconclusive = buildStory([step('PLAYTEST', 0), ev('PLAYTEST_RESULT', {
      passed: true, checks: [], aiPlay: { ran: false, inconclusive: true, error: 'boom', assertions: [], shots: [] },
    }, 5)], { previewBase: null });
    expect(inconclusive.entries[0].ai!.lead).toBe('AI 试玩员写的脚本没能跑完，这一项不影响结果。');

    const waived = buildStory([step('PLAYTEST', 0), ev('PLAYTEST_RESULT', {
      passed: true, checks: [], aiPlay: { ran: true, inconclusive: false, waived: true, assertions: [{ message: '显示最高分', passed: false }], shots: [] },
    }, 5)], { previewBase: null });
    expect(waived.entries[0].ai!.lead).toBe('AI 试玩员又亲自玩了一局，1 项检查里有 1 项没过（修复轮数已用完，按硬性检查放行）');
    expect(waived.entries[0].bad).toBeFalsy();

    const skipped = buildStory([step('PLAYTEST', 0), ev('PLAYTEST_RESULT', { passed: false, checks: [], aiPlay: { skipped: 'hard checks failed' } }, 5)], { previewBase: null });
    expect(skipped.entries[0].ai).toBeNull();
  });

  it('reports a failed or cancelled run', () => {
    const failed = buildStory([step('CODE', 0), ev('STEP_FINISHED', { status: 'FAILED', error: 'claude timed out' }, 10),
      ev('RUN_FINISHED', { status: 'FAILED', reason: 'CODE step failed: claude timed out' }, 10)], { previewBase: null });
    expect(failed.entries[0].bad).toBe(true);
    expect(failed.entries[0].lines).toContain('这一步失败了：claude timed out');
    expect(failed.finished).toBe('FAILED');
    expect(failed.reason).toBe('CODE step failed: claude timed out');

    const cancelled = buildStory([step('CODE', 0), ev('RUN_FINISHED', { status: 'CANCELLED' }, 3)], { previewBase: null });
    expect(cancelled.entries[0].running).toBe(false);
    expect(cancelled.finished).toBe('CANCELLED');
  });

  it('a restored version is one line: nothing was generated', () => {
    const s = buildStory([ev('RUN_STARTED', { resumed: false }, 0),
      ev('RUN_FINISHED', { status: 'SUCCEEDED', commit: 'abc1234', restoredFrom: 5 }, 1)], { previewBase: null, restoredVersion: 2 });
    expect(s.entries).toHaveLength(1);
    expect(s.entries[0].lines).toEqual(['直接恢复了第 2 版的代码和游戏，没有重新生成，也没有消耗额度。']);
    expect(s.entries[0].running).toBe(false);
    expect(s.finished).toBe('SUCCEEDED');
    expect(s.note).toBeNull();
  });

  it('a continued version says it kept the code, then starts at the review', () => {
    const s = buildStory([ev('RUN_STARTED', { resumed: false, continueOf: 6 }, 0),
      step('REVIEW', 1), ev('REVIEW_RESULT', { issues: [] }, 20), ev('STEP_FINISHED', { status: 'DONE' }, 20),
      step('PLAYTEST', 20), ev('PLAYTEST_RESULT', { passed: true, checks: [{ name: 'load', passed: true }] }, 30),
      ev('STEP_FINISHED', { status: 'DONE' }, 30), step('COMMIT', 30),
      ev('RUN_FINISHED', { status: 'SUCCEEDED', commit: 'abc1234' }, 31)], { previewBase: null, continuedVersion: 2 });
    expect(s.entries.map((e) => e.actor)).toEqual(['Git', 'Codex', '自动试玩', 'Git']);
    expect(s.entries[0].lines).toEqual(['接着第 2 版的代码继续修，没有重写代码。']);
    expect(s.entries[0].running).toBe(false);
    expect(s.entries[1].lines).toEqual(['审查通过，没有发现问题。']);
  });

  it('a version that writes on from unfinished code says so, then writes code', () => {
    const s = buildStory([ev('RUN_STARTED', { resumed: false, continueOf: 6, continueCode: true }, 0),
      step('CODE', 1), ev('FILE_CHANGED', { path: 'src/boss.js' }, 4, 'claude'), ev('STEP_FINISHED', { status: 'DONE' }, 20)],
    { previewBase: null, followUp: true, continuedVersion: 2, continuedCode: true });
    expect(s.entries[0].actor).toBe('Git');
    expect(s.entries[0].lines).toEqual(['接着第 2 版没写完的代码继续写，没有从头重写。']);
    expect(s.entries[1].actor).toBe('Claude');
  });

  it('a step cut short by cancelling is not told as done', () => {
    const s = buildStory([step('CODE', 0), ev('FILE_CHANGED', { path: 'src/a.js' }, 4, 'claude'),
      ev('RUN_FINISHED', { status: 'CANCELLED', reason: 'cancelled' }, 10)], { previewBase: null, followUp: true });
    expect(s.entries[0].lines).toEqual(['被取消，没有完成。']);
    expect(s.reason).toBe('你取消了这一版，游戏保持上一版不变。');
  });

  it('a cancelled step closed in the log, and a step interrupted by a restart, are not told as done', () => {
    const s = buildStory([
      step('REVIEW', 0), ev('STEP_STARTED', { type: 'REVIEW', trigger: 'NONE', round: 0, resume: true }, 5), // interrupted by a restart, resumed
      ev('STEP_FINISHED', { status: 'FAILED', error: 'cancelled' }, 9),
      ev('RUN_FINISHED', { status: 'CANCELLED', reason: 'cancelled' }, 9),
    ], { previewBase: null });
    expect(s.entries[0].lines).toEqual(['中断后从这里重新开始。']);
    expect(s.entries[1].lines).toEqual(['被取消，没有完成。']);
    expect(s.entries[1].bad).toBeFalsy();
  });

  it('screenshots belong to the last playtest of the build only', () => {
    const shotsOf = { ran: true, assertions: [{ message: 'x', passed: true }], shots: [{ file: 'playtest/01-start.png', label: 'start' }] };
    const s = buildStory([
      step('PLAYTEST', 0), ev('PLAYTEST_RESULT', { passed: false, checks: [], aiPlay: { ...shotsOf, assertions: [{ message: 'x', passed: false }] } }, 5),
      step('FIX', 5, 'PLAYTEST'),
      step('PLAYTEST', 10), ev('PLAYTEST_RESULT', { passed: true, checks: [], aiPlay: shotsOf }, 15),
    ], { previewBase: '/preview/p/' });
    expect(s.entries[0].ai!.shots).toEqual([]);
    expect(s.entries[2].ai!.shots).toHaveLength(1);
  });

  it('a follow-up version changes the code instead of writing a first version', () => {
    const s = buildStory([step('CODE', 0), ev('FILE_CHANGED', { path: 'src/a.js' }, 4, 'claude'), step('REVIEW', 10)],
      { previewBase: null, followUp: true });
    expect(s.entries[0].lines[0]).toBe('按修改需求改好了代码，改动 1 个文件。');
  });

  it('keeps the coder note, not the player or judge replies', () => {
    const s = buildStory([
      step('CODE', 0), ev('AGENT_TEXT', { text: '第一版说明' }, 5, 'claude'),
      step('PLAYTEST', 6), ev('AGENT_TEXT', { text: '```js\nexport default async function play(t) {}\n```' }, 7, 'claude'),
      ev('PLAYTEST_RESULT', { passed: true, checks: [] }, 9), ev('AGENT_TEXT', { text: '{"scores":{}}' }, 10, 'claude'),
    ], { previewBase: null });
    expect(s.note).toBe('第一版说明');
  });

  it('helpers', () => {
    expect(duration(400)).toBe('不到 1 秒');
    expect(duration(61_000)).toBe('1 分 1 秒');
    expect(checkName('not_blank')).toBe('画面');
    expect(checkName('action:jump')).toBe('按键 jump');
    expect(failText({ name: 'restart', passed: false })).toBe('重新开始后，游戏没有回到初始状态');
    expect(scoreLine({ fit: 4, visuals: 2 })).toBe('契合度 4 · 画面 2');
  });
});

describe('failure advice', () => {
  it('classifies the run error the way the eval does', () => {
    expect(failureKind('run timeout')).toBe('timeout');
    expect(failureKind('playtest still failing after 2 fix attempts')).toBe('playtest');
    expect(failureKind('CODE step failed: claude exited with code 1')).toBe('step');
    expect(failureKind('FIX step failed: codex timed out')).toBe('step');
    expect(failureKind('REVIEW step failed: rate limited')).toBe('step');
    // not the model service: no advice rather than misleading advice
    expect(failureKind('PLAYTEST step failed: chromium crashed')).toBe('other');
    expect(failureKind('COMMIT step failed: git lock')).toBe('other');
    expect(failureKind('sandbox lost 3 times: container gone')).toBe('sandbox');
    expect(failureKind('internal error: NullPointerException')).toBe('other');
    expect(failureKind('')).toBe('other');
    expect(failureKind(null)).toBe('other');
  });

  it('gives one piece of advice per kind, none for the rest', () => {
    expect(adviceFor('timeout')).toBe('这次需求可能太大了，试试拆成两步：先做核心玩法，再追加细节。');
    expect(adviceFor('playtest')).toBe('AI 试了几次都没修好这个问题，可以换个说法，或者在需求里说清楚操作方式。');
    expect(adviceFor('step')).toBe('模型服务出了问题，先到「自检」看看连通性，再重试。');
    expect(adviceFor('sandbox')).toBe('Docker 不太稳定，确认 Docker Desktop 正常后再重试。');
    expect(adviceFor('other')).toBeNull();
  });
});

describe('cost', () => {
  it('abbreviates token counts with 万 / 千', () => {
    expect(formatTokens(341_000)).toBe('34.1 万');
    expect(formatTokens(8_700)).toBe('8.7 千');
    expect(formatTokens(950)).toBe('950');
    expect(formatTokens(0)).toBe('0');
    expect(formatTokens(2_000_000)).toBe('200 万');
    expect(formatTokens(1_000)).toBe('1 千');
    expect(formatTokens(9_990)).toBe('1 万');
  });

  it('sums USAGE per engine and times the run as the sum of its steps', () => {
    const c = runCost([
      ev('RUN_STARTED', {}, 0),
      step('CODE', 1),
      ev('USAGE', { inputTokens: 300_000, outputTokens: 8_000 }, 60, 'claude'),
      step('REVIEW', 70),
      ev('USAGE', { inputTokens: 12_000, outputTokens: 950 }, 90, 'codex'),
      step('FIX', 100, 'REVIEW'),
      ev('USAGE', { inputTokens: 41_000, outputTokens: 700 }, 150, 'claude'),
      ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 161),
    ]);
    expect(c.ms).toBe(160_000); // the steps run from 1 s to 161 s; the second before the first step is not counted
    expect(c.engines).toEqual([
      { source: 'claude', label: 'Claude', inputTokens: 341_000, outputTokens: 8_700 },
      { source: 'codex', label: 'Codex', inputTokens: 12_000, outputTokens: 950 },
    ]);
    expect(costLine(c)).toBe('用时 2 分 40 秒 · Claude 输入 34.1 万 / 输出 8.7 千 token · Codex 输入 1.2 万 / 输出 950 token');
  });

  it('while running, counts up to now; only the engines used so far appear', () => {
    const c = runCost([
      ev('RUN_STARTED', {}, 0),
      step('CODE', 1),
      ev('USAGE', { inputTokens: 5_000, outputTokens: 400 }, 20, 'claude'),
    ], t0 + 45_000);
    expect(c.ms).toBe(44_000);
    expect(costLine(c)).toBe('用时 44 秒 · Claude 输入 5 千 / 输出 400 token');
  });

  it('leaves the token part out without USAGE events, and says nothing without events', () => {
    expect(costLine(runCost([ev('RUN_STARTED', {}, 0), ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 2)]))).toBe('用时 2 秒');
    expect(costLine(runCost([]))).toBe('');
  });

  // "用时" is the steps' working time: downtime between an interruption and its resumption doesn't count.
  const H = 3600;
  const resume = (type: string, at: number) => ev('STEP_STARTED', { type, trigger: 'NONE', round: 0, resume: true }, at);
  const msOf = (time: string) => {
    const m = /^(?:(\d+) 分 )?(\d+) 秒$/.exec(time);
    return m ? (Number(m[1] ?? 0) * 60 + Number(m[2])) * 1000 : 0;
  };
  const stepTotal = (events: RunEvent[]) => buildStory(events, { previewBase: null }).entries
    .filter((e) => !e.key.endsWith('-judge')).reduce((n, e) => n + msOf(e.time), 0);

  it('a normal run takes as long as its steps together, and agrees with the steps told', () => {
    const events = [
      ev('RUN_STARTED', {}, 0),
      step('CODE', 2), ev('STEP_FINISHED', { status: 'DONE' }, 62),
      step('REVIEW', 62), ev('REVIEW_RESULT', { issues: [] }, 80), ev('STEP_FINISHED', { status: 'DONE' }, 80),
      step('COMMIT', 80), ev('STEP_FINISHED', { status: 'DONE' }, 81),
      ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 83),
    ];
    expect(runCost(events).ms).toBe(79_000);
    expect(stepTotal(events)).toBe(79_000);
  });

  it('a restart between two steps: the hours the server was down do not count', () => {
    const events = [
      ev('RUN_STARTED', { resumed: false }, 0),
      step('CODE', 1), ev('USAGE', { inputTokens: 1000, outputTokens: 10 }, 50, 'claude'), ev('STEP_FINISHED', { status: 'DONE' }, 61),
      ev('RUN_STARTED', { resumed: true }, 61 + 2 * H), // back two hours later
      step('REVIEW', 62 + 2 * H), ev('REVIEW_RESULT', { issues: [] }, 92 + 2 * H), ev('STEP_FINISHED', { status: 'DONE' }, 92 + 2 * H),
      ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 93 + 2 * H),
    ];
    expect(runCost(events).ms).toBe(90_000);
    expect(costLine(runCost(events))).toMatch(/^用时 1 分 30 秒 · /);
    expect(stepTotal(events)).toBe(90_000);
  });

  it('a restart in the middle of a step: it counts up to its last sign of work, then again from its resumption', () => {
    const events = [
      ev('RUN_STARTED', { resumed: false }, 0),
      step('CODE', 1),
      ev('AGENT_TEXT', { text: '开始写…' }, 20, 'claude'),
      ev('FILE_CHANGED', { path: 'src/main.js' }, 31, 'claude'), // the server stops here
      ev('RUN_STARTED', { resumed: true }, 3 * H),
      resume('CODE', 3 * H + 1), ev('STEP_FINISHED', { status: 'DONE' }, 3 * H + 41),
      ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 3 * H + 42),
    ];
    expect(runCost(events).ms).toBe(70_000); // 30 s before the restart + 40 s after
    expect(buildStory(events, { previewBase: null }).entries.map((e) => e.time)).toEqual(['30 秒', '40 秒']);
    expect(stepTotal(events)).toBe(70_000);
  });

  it('a lost sandbox: waiting for Docker to come back does not count either', () => {
    const events = [
      step('PLAYTEST', 0),
      ev('TOOL_CALL', {}, 10, 'claude'), // the container dies after this
      ev('LOG', { message: '沙箱容器意外退出，换一个新容器从当前步骤继续（第 1 次）' }, 11),
      ev('LOG', { message: '等待 Docker 恢复…（60 秒后重试）' }, 12),
      ev('LOG', { message: '等待 Docker 恢复…（120 秒后重试）' }, 72),
      resume('PLAYTEST', 200), ev('PLAYTEST_RESULT', { passed: true, checks: [] }, 220), ev('STEP_FINISHED', { status: 'DONE' }, 220),
      ev('RUN_FINISHED', { status: 'SUCCEEDED' }, 221),
    ];
    expect(runCost(events).ms).toBe(30_000);
    expect(stepTotal(events)).toBe(30_000);
  });

  it('a live run still ticks with the clock, also in a step resumed after a restart', () => {
    const events = [
      step('CODE', 0), ev('FILE_CHANGED', { path: 'a.js' }, 10, 'claude'),
      ev('RUN_STARTED', { resumed: true }, H),
      resume('CODE', H + 1),
    ];
    expect(runCost(events, t0 + (H + 6) * 1000).ms).toBe(15_000);
    expect(runCost(events, t0 + (H + 21) * 1000).ms).toBe(30_000);
  });

  it('a restore has no steps: it keeps its few seconds from start to finish', () => {
    const events = [ev('RUN_STARTED', { resumed: false }, 0), ev('RUN_FINISHED', { status: 'SUCCEEDED', commit: 'abc' }, 1.5)];
    expect(runCost(events).ms).toBe(1_500);
    expect(costLine(runCost(events))).toBe('用时 2 秒');
    expect(costLine(runCost([ev('RUN_STARTED', {}, 0)], t0 + 400))).toBe('用时 不到 1 秒');
  });
});
