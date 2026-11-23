// Turns finished runs into evaluation metrics. Pure functions: the runner (run.mjs) does the I/O.

const mean = (xs) => (xs.length ? xs.reduce((a, b) => a + b, 0) / xs.length : 0);
const median = (xs) => {
  if (!xs.length) return 0;
  const s = [...xs].sort((a, b) => a - b);
  const m = Math.floor(s.length / 2);
  return s.length % 2 ? s[m] : (s[m - 1] + s[m]) / 2;
};
const pct = (x) => `${Math.round(x * 100)}%`;
const checkName = (n) => (n.startsWith('action:') ? `按键 ${n.slice(7)}` : n);

/** True when this playtest's hard checks passed but the AI player found a real (not waived) problem. */
function aiCaughtIn(e) {
  const p = e.payload ?? {};
  const hardOk = (p.checks ?? []).every((c) => c.passed);
  const ai = p.aiPlay;
  if (!hardOk || !ai || ai.skipped || ai.inconclusive || ai.waived) return false;
  return (ai.assertions ?? []).some((a) => !a.passed);
}

/** A short, groupable reason for a run that did not succeed; null when it did. */
export function failureReason(run, events) {
  if (run.status === 'SUCCEEDED') return null;
  if (run.status === 'CANCELLED') return '已取消';
  const err = run.error ?? '';
  if (err === 'run timeout') return '整体超时';
  if (err.startsWith('internal error')) return '平台内部错误';
  if (err.startsWith('sandbox lost')) return '沙箱容器反复失效';
  const step = /^(\w+) step failed/.exec(err);
  if (step) return `${step[1]} 步骤出错`;
  if (err.startsWith('playtest still failing')) {
    const last = [...events].reverse().find((e) => e.type === 'PLAYTEST_RESULT');
    const failed = (last?.payload?.checks ?? []).filter((c) => !c.passed).map((c) => checkName(c.name));
    return `试玩修复后仍未通过${failed.length ? '：' + failed.join('、') : ''}`;
  }
  return err ? err.slice(0, 40) : '未知原因';
}

/**
 * The shared reason when the last two finished runs failed the same way outside the game itself (an engine step
 * erroring, the platform crashing, sandboxes dying): an outage, so further runs would only burn quota. Else null.
 */
export function outage(recentFailures) {
  const [a, b] = recentFailures.slice(-2);
  if (!a || a !== b) return null;
  return /步骤出错$|^平台内部错误$|^沙箱容器反复失效$/.test(a) ? a : null;
}

const TERMINAL = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED']);
const finished = (saved) => !!(saved?.run && TERMINAL.has(saved.run.status));

/**
 * Whether a prompt's saved result (before and after evaluating it in this invocation) should feed {@link outage}:
 * only runs that finished just now. A result already finished in an earlier invocation is skipped, and old
 * failures must not stop a rerun before anything new has run.
 */
export function finishedNow(before, after) {
  return !finished(before) && finished(after) && Array.isArray(after.events);
}

/** One evaluated prompt: its run (RunView) and the run's event log. */
export function summarizeRun(meta, run, events) {
  const steps = run.steps ?? [];
  const done = (type, trigger) => steps.filter((s) => s.type === type && s.status === 'DONE' && (!trigger || s.trigger === trigger)).length;
  const playtests = events.filter((e) => e.type === 'PLAYTEST_RESULT');
  const aiCaught = playtests.filter(aiCaughtIn).length;
  const usage = events.filter((e) => e.type === 'USAGE');
  const scores = events.filter((e) => e.type === 'FUN_SCORE').map((e) => Object.values(e.payload?.scores ?? {}))
    .filter((v) => v.length).map(mean);
  const succeeded = run.status === 'SUCCEEDED';
  const reviewFixes = done('FIX', 'REVIEW');
  const playtestFixes = done('FIX', 'PLAYTEST');
  const seconds = run.startedAt && run.finishedAt ? Math.round((Date.parse(run.finishedAt) - Date.parse(run.startedAt)) / 1000) : null;
  return {
    id: meta.id, genre: meta.genre, level: meta.level,
    succeeded, seconds,
    reviews: done('REVIEW'), reviewFixes, playtestFixes,
    firstTry: succeeded && reviewFixes === 0 && playtestFixes === 0,
    aiCaught, aiCaughtFixed: aiCaught > 0 && succeeded,
    tokens: {
      input: usage.reduce((n, e) => n + (Number(e.payload?.inputTokens) || 0), 0),
      output: usage.reduce((n, e) => n + (Number(e.payload?.outputTokens) || 0), 0),
    },
    fun: scores.length ? mean(scores) : null,
    blocked: events.filter((e) => e.type === 'NETWORK_BLOCKED')
      .flatMap((e) => e.payload?.requests ?? []).reduce((n, r) => n + (Number(r.count) || 0), 0),
    failure: failureReason(run, events),
  };
}

function groupBy(summaries, key) {
  const out = {};
  for (const s of summaries) {
    const g = (out[s[key]] ??= { total: 0, succeeded: 0 });
    g.total++;
    if (s.succeeded) g.succeeded++;
  }
  return out;
}

export function aggregate(summaries) {
  const n = summaries.length;
  const ok = summaries.filter((s) => s.succeeded);
  const failures = {};
  for (const s of summaries) if (s.failure) failures[s.failure] = (failures[s.failure] ?? 0) + 1;
  const funs = summaries.map((s) => s.fun).filter((f) => f != null);
  const secs = summaries.map((s) => s.seconds).filter((x) => x != null);
  return {
    total: n,
    succeeded: ok.length,
    successRate: n ? ok.length / n : 0,
    firstTryRate: n ? summaries.filter((s) => s.firstTry).length / n : 0,
    medianSeconds: median(secs),
    meanSeconds: Math.round(mean(secs)),
    meanReviewFixes: mean(summaries.map((s) => s.reviewFixes)),
    meanPlaytestFixes: mean(summaries.map((s) => s.playtestFixes)),
    aiCaughtRuns: summaries.filter((s) => s.aiCaught > 0).length,
    aiCaughtFixedRuns: summaries.filter((s) => s.aiCaughtFixed).length,
    meanTokens: {
      input: Math.round(mean(summaries.map((s) => s.tokens.input))),
      output: Math.round(mean(summaries.map((s) => s.tokens.output))),
    },
    meanFun: funs.length ? Math.round(mean(funs) * 10) / 10 : null,
    blockedRuns: summaries.filter((s) => s.blocked > 0).length,
    failures,
    byGenre: groupBy(summaries, 'genre'),
    byLevel: groupBy(summaries, 'level'),
  };
}

const minSec = (s) => (s >= 60 ? `${Math.floor(s / 60)} 分 ${Math.round(s % 60)} 秒` : `${Math.round(s)} 秒`);

/** `--pipeline` of run.mjs: 'single' → 'SINGLE' (control group); absent or 'full' → null (the API default). */
export function pipelineArg(value) {
  if (value === undefined) return null;
  const v = typeof value === 'string' ? value.toLowerCase() : '';
  if (v === 'full') return null;
  if (v === 'single') return 'SINGLE';
  throw new Error(`--pipeline 只能是 single 或 full（收到 ${value}）`);
}

/** Body of POST /api/projects; the pipeline only when it is not the default. */
export function createProjectBody(prompt, pipeline) {
  return pipeline ? { prompt, pipeline } : { prompt };
}

export function renderMarkdown(a, { date, label, pipeline }, summaries = []) {
  const rows = (obj, name) => Object.entries(obj)
    .map(([k, v]) => `| ${name(k)} | ${v.succeeded}/${v.total} | ${pct(v.total ? v.succeeded / v.total : 0)} |`).join('\n');
  const single = pipeline === 'SINGLE';
  const lines = [
    `# PlayForge 评测报告（${date}${label ? '，' + label : ''}${single ? '，单 Agent 对照' : ''}）`,
    '',
    single ? '> 单 Agent 对照组：没有审查和修复，试玩只记录不卡门，所以"成功"只表示交付了；游戏质量看试玩结果和评委分。\n' : '',
    `- **成功率**：${a.succeeded}/${a.total}（${pct(a.successRate)}）`,
    `- **一次通过率**（审查和试玩都没有要求修改）：${pct(a.firstTryRate)}`,
    `- **用时**：中位数 ${minSec(a.medianSeconds)}，平均 ${minSec(a.meanSeconds)}`,
    `- **平均修复轮数**：按审查意见 ${a.meanReviewFixes.toFixed(1)} 轮，按试玩报告 ${a.meanPlaytestFixes.toFixed(1)} 轮`,
    `- **AI 试玩拦下的问题**：${a.aiCaughtRuns} 个游戏的硬性检查已经通过，但 AI 试玩员实际玩时发现了问题；其中 ${a.aiCaughtFixedRuns} 个最终被修好`,
    `- **平均 token**：输入 ${a.meanTokens.input}，输出 ${a.meanTokens.output}`,
    a.meanFun != null ? `- **AI 评委平均分**（1–5，仅供参考）：${a.meanFun}` : '',
    `- **网络拦截**：${a.blockedRuns} 个游戏的生成过程中有被出口网关拦下的外联`,
    '',
    '## 失败原因',
    '',
    Object.keys(a.failures).length
      ? Object.entries(a.failures).sort((x, y) => y[1] - x[1]).map(([k, v]) => `- ${k}：${v}`).join('\n')
      : '- 无',
    '',
    '## 按游戏类型',
    '',
    '| 类型 | 成功 | 成功率 |',
    '|---|---|---|',
    rows(a.byGenre, (k) => k),
    '',
    '## 按难度',
    '',
    '| 难度 | 成功 | 成功率 |',
    '|---|---|---|',
    rows(a.byLevel, (k) => ['', '易', '中', '难'][k] ?? k),
  ];
  if (summaries.length) {
    lines.push('', '## 逐条结果', '', '| 编号 | 结果 | 用时 | 审查修复 | 试玩修复 | AI 拦下 | 失败原因 |', '|---|---|---|---|---|---|---|');
    for (const s of summaries) {
      lines.push(`| ${s.id} | ${s.succeeded ? '成功' : '失败'} | ${s.seconds != null ? minSec(s.seconds) : '—'} | ${s.reviewFixes} | ${s.playtestFixes} | ${s.aiCaught} | ${s.failure ?? ''} |`);
    }
  }
  return lines.filter((l) => l !== null).join('\n') + '\n';
}
