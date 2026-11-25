// Turns a run's event log into a short story: one entry per step, in plain Chinese, the way the showcase tells it.
// Pure functions, so the wording is unit-tested and the page only renders.
import type { RunEvent, RunStatus } from '../api/types';

export interface Quote { loc: string | null; text: string }
export interface Failure { text: string; detail: string }
export interface AiBlock { lead: string; bad: boolean; items: { text: string; passed: boolean }[]; shots: { src: string; label: string }[] }

export interface Entry {
  key: string;
  actor: string;
  /** Avatar style and letter. */
  cls: string;
  mono: string;
  running: boolean;
  /** Duration of a finished step ("29 秒"), empty while running. */
  time: string;
  lines: string[];
  bad?: boolean;
  quotes: Quote[];
  failures: Failure[];
  /** Names of the passed hard checks, joined. */
  checks: string;
  ai: AiBlock | null;
  hints: string[];
  /** Outbound requests the sandbox network refused in this step ('' when none). */
  blocked: string;
}

export interface Story {
  entries: Entry[];
  /** Claude's last note as the coder (CODE/FIX steps). */
  note: string | null;
  finished: RunStatus | null;
  reason: string | null;
}

interface Check { name: string; passed: boolean; detail?: string }

const ACTORS: Record<string, [string, string, string, string]> = {
  CODE: ['Claude', 'claude', 'C', '正在写代码…'],
  FIX: ['Claude', 'claude', 'C', '正在修改…'],
  REVIEW: ['Codex', 'codex', 'X', '正在审查代码…'],
  PLAYTEST: ['自动试玩', 'play', '试', '正在浏览器里试玩…'],
  COMMIT: ['Git', 'git', 'G', '正在提交…'],
};

const CHECK_NAMES: Record<string, string> = {
  build: '构建', load: '加载', probe: '探针', not_blank: '画面', no_errors: '无报错', restart: '重新开始', harness: '试玩脚本',
};
const KEY_NAMES: Record<string, string> = { Space: '空格', ArrowLeft: '←', ArrowRight: '→', ArrowUp: '↑', ArrowDown: '↓', Enter: '回车' };
const FAIL_TEXT: Record<string, string> = {
  restart: '重新开始后，游戏没有回到初始状态', not_blank: '游戏画面是一片空白', load: '游戏页面打不开',
  no_errors: '运行时有报错', probe: '游戏没有接入测试探针', build: '代码构建失败',
};
/** A single-agent run's playtest: same checks, but nothing acts on them. */
export const REPORT_ONLY = '仅记录，不触发修复';
/** A single-agent run's review: the same Codex review as the full pipeline's first round, recorded, never fixed. */
export const AUDIT_ACTOR = 'Codex 审计（仅记录，不修复）';
const AUDIT_FAILED_LOG = '审计审查失败：';

type Issue = { severity: string; file: string | null; line: number | null; message: string };

const quotesOf = (issues: Issue[]): Quote[] => issues.map((x) => ({
  loc: x.file ? (x.line != null ? `${x.file}:${x.line}` : x.file) : null, text: x.message,
}));

/** The audit's verdict line; its issues are quoted like a review's. */
function auditLine(issues: Issue[]) {
  const blockers = issues.filter((x) => x.severity === 'BLOCKER').length;
  if (!issues.length) return '审计没有发现问题。';
  return blockers ? `指出 ${blockers} 个必须修改的问题，没有修复：` : `提了 ${issues.length} 条改进建议，没有修改：`;
}
const SCORE_NAMES: Record<string, string> ={ fit: '契合度', difficulty: '难度', visuals: '画面', feedback: '反馈感' };

export const duration = (ms: number) =>
  ms < 1000 ? '不到 1 秒' : ms < 60_000 ? `${Math.round(ms / 1000)} 秒` : `${Math.floor(ms / 60_000)} 分 ${Math.round((ms % 60_000) / 1000)} 秒`;

export const checkName = (n: string) => (n.startsWith('action:') ? `按键 ${n.slice(7)}` : CHECK_NAMES[n] ?? n);

/** A failed hard check in plain Chinese. */
export function failText(c: Check) {
  if (c.name.startsWith('action:')) {
    const key = (c.detail ?? '').match(/pressing (\w+)/)?.[1];
    return key ? `按${KEY_NAMES[key] ?? key}键后，游戏没有任何反应` : `「${c.name.slice(7)}」操作没有效果`;
  }
  return FAIL_TEXT[c.name] ?? `${checkName(c.name)}没有通过`;
}

export const scoreLine = (scores: Record<string, number> | undefined) =>
  Object.keys(SCORE_NAMES).filter((k) => scores && k in scores).map((k) => `${SCORE_NAMES[k]} ${scores![k]}`).join(' · ');

interface Segment { type: string; trigger: string; start: number; resume: boolean; events: RunEvent[] }

function segmentsOf(events: RunEvent[]): Segment[] {
  const out: Segment[] = [];
  for (const e of events) {
    if (e.type === 'STEP_STARTED') {
      out.push({ type: String(e.payload.type), trigger: String(e.payload.trigger ?? 'NONE'), start: Date.parse(e.ts), resume: e.payload.resume === true, events: [] });
    } else if (out.length) {
      out[out.length - 1].events.push(e);
    }
    // Anything later (an audit added after the fact) belongs to no step.
    if (e.type === 'RUN_FINISHED') break;
  }
  return out;
}

/** Events appended after the run finished (an audit done later); none while it runs. */
function afterFinish(events: RunEvent[]): RunEvent[] {
  const i = events.findIndex((e) => e.type === 'RUN_FINISHED');
  return i < 0 ? [] : events.slice(i + 1);
}

/** The step was cut off (restart or lost sandbox) and resumed: the next segment is the same step starting again. */
const interruptedAt = (segs: Segment[], i: number) =>
  i + 1 < segs.length && segs[i + 1].resume && !segs[i].events.some((e) => e.type === 'STEP_FINISHED');

// Not work of the step: the server coming back up, and notes about replacing the sandbox / waiting for Docker.
const IDLE_EVENTS = new Set(['RUN_STARTED', 'LOG']);

/**
 * When the step stopped working (ms), or null while it is still running. A finished step ends at its
 * STEP_FINISHED; an interrupted one at its last sign of work, so the downtime before its resumption is
 * left out; otherwise at the next step's start or at the run's end.
 */
function segmentEnd(segs: Segment[], i: number, finishedEvent: RunEvent | undefined): number | null {
  const seg = segs[i];
  const stepFinished = seg.events.find((e) => e.type === 'STEP_FINISHED');
  if (stepFinished) return Date.parse(stepFinished.ts);
  if (interruptedAt(segs, i)) {
    const work = seg.events.filter((e) => !IDLE_EVENTS.has(e.type));
    return work.length ? Date.parse(work[work.length - 1].ts) : seg.start;
  }
  if (i + 1 < segs.length) return segs[i + 1].start;
  return finishedEvent ? Date.parse(finishedEvent.ts) : null;
}

const arr =<T>(v: unknown) => (Array.isArray(v) ? (v as T[]) : []);

/**
 * @param opts.followUp   a version after the first: Claude changes existing code instead of writing a first version
 * @param previewBase where the latest build is served ("/preview/<id>/"), for the AI player's screenshots;
 *                    null for older versions, whose screenshots were replaced by the latest build's
 * @param opts.restoredVersion for a RESTORE run, the number of the version it brought back
 * @param opts.continuedVersion for a run that kept a failed version's code ("接着修"): that version's number. It
 *                    has no CODE step, so the story says where its code came from before the first review.
 * @param opts.continuedCode with continuedVersion: that version never finished its code ("接着写"), so this run
 *                    writes on from it, starting with CODE.
 * @param opts.single a single-agent (control group) run: no review or fix, the playtest only records. The
 *                    PLAYTEST_RESULT event's reportOnly flag says the same for replays without the run.
 */
export function buildStory(
  events: RunEvent[],
  opts: {
    previewBase: string | null; followUp?: boolean; restoredVersion?: number | null; single?: boolean;
    continuedVersion?: number | null; continuedCode?: boolean;
  },
): Story {
  const segs = segmentsOf(events);
  const finishedEvent = events.find((e) => e.type === 'RUN_FINISHED');
  const finished = (finishedEvent?.payload.status as RunStatus | undefined) ?? null;
  if (opts.restoredVersion != null) {
    // A restore copies an archived version back: there are no steps to tell.
    return {
      entries: [{
        key: 'restore', actor: 'Git', cls: 'git', mono: 'G', running: false, time: '',
        lines: [`直接恢复了第 ${opts.restoredVersion} 版的代码和游戏，没有重新生成，也没有消耗额度。`],
        quotes: [], failures: [], checks: '', ai: null, hints: [], blocked: '',
      }],
      note: null, finished, reason: (finishedEvent?.payload.reason as string | null | undefined) ?? null,
    };
  }
  const entries: Entry[] = [];
  if (opts.continuedVersion != null) {
    entries.push({
      key: 'continue', actor: 'Git', cls: 'git', mono: 'G', running: false, time: '',
      lines: [opts.continuedCode
        ? `接着第 ${opts.continuedVersion} 版没写完的代码继续写，没有从头重写。`
        : `接着第 ${opts.continuedVersion} 版的代码继续修，没有重写代码。`],
      quotes: [], failures: [], checks: '', ai: null, hints: [], blocked: '',
    });
  }
  let reviews = 0;
  let note: string | null = null;
  // The screenshots on disk are those of the build's last playthrough; earlier rounds were overwritten.
  const lastPlaytest = segs.map((x) => x.type).lastIndexOf('PLAYTEST');

  segs.forEach((seg, i) => {
    // A single-agent run's review is an audit (the event's flag says so in replays without the run at hand).
    const audit = seg.type === 'REVIEW'
      && (opts.single === true || seg.events.some((e) => e.type === 'REVIEW_RESULT' && e.payload.audit === true));
    const [actor, cls, mono, doing] = audit ? [AUDIT_ACTOR, 'codex', 'X', '正在审计代码…']
      : ACTORS[seg.type] ?? [seg.type, '', '·', '进行中…'];
    const failedStep = seg.events.find((e) => e.type === 'STEP_FINISHED' && e.payload.status === 'FAILED');
    const stepDone = seg.events.some((e) => e.type === 'STEP_FINISHED');
    const end = segmentEnd(segs, i, finishedEvent);
    const running = end == null;
    const cutShort = (i === segs.length - 1 && finished === 'CANCELLED' && !stepDone)
      || failedStep?.payload.error === 'cancelled';
    // A playtest reports before its step ends (the judge is still looking): show results as soon as they exist.
    const hasResult = seg.events.some((e) => e.type === 'REVIEW_RESULT' || e.type === 'PLAYTEST_RESULT');
    const interrupted = interruptedAt(segs, i);
    const entry: Entry = {
      key: `${i}`, actor, cls, mono, running, time: end == null ? '' : duration(Math.max(0, end - seg.start)),
      lines: [], quotes: [], failures: [], checks: '', ai: null, hints: [], blocked: blockedLine(seg.events),
    };
    const say = (s: string) => entry.lines.push(s);

    if (seg.type === 'REVIEW' && !audit) reviews++;
    if (seg.type === 'CODE' || seg.type === 'FIX') {
      for (const e of seg.events) if (e.type === 'AGENT_TEXT' && e.source === 'claude') note = String(e.payload.text ?? '');
    }

    if (cutShort) {
      say('被取消，没有完成。');
    } else if (failedStep) {
      entry.bad = true;
      say(audit ? `审计没有完成（不影响交付）：${String(failedStep.payload.error ?? '')}`
        : `这一步失败了：${String(failedStep.payload.error ?? '')}`);
    } else if (interrupted) {
      say('中断后从这里重新开始。');
    } else if (running && !hasResult) {
      say(doing);
    } else if (seg.type === 'CODE') {
      const files = new Set(seg.events.filter((e) => e.type === 'FILE_CHANGED').map((e) => e.payload.path)).size;
      if (opts.followUp) say(files ? `按修改需求改好了代码，改动 ${files} 个文件。` : '按修改需求改好了代码。');
      else say(files ? `根据需求写出了第一版，改动 ${files} 个文件。` : '根据需求写出了第一版。');
    } else if (seg.type === 'FIX') {
      say(seg.trigger === 'PLAYTEST' ? '按试玩报告修复了问题。' : '按审查意见修改了代码。');
    } else if (seg.type === 'REVIEW') {
      const result = seg.events.find((e) => e.type === 'REVIEW_RESULT');
      const issues = arr<Issue>(result?.payload.issues);
      const blockers = issues.filter((x) => x.severity === 'BLOCKER');
      if (audit) say(auditLine(issues));
      else if (!issues.length) say(reviews > 1 ? '复查了修改，没有再发现问题。' : '审查通过，没有发现问题。');
      else say(blockers.length ? `指出 ${blockers.length} 个必须修改的问题：` : `提了 ${issues.length} 条改进建议：`);
      entry.quotes = quotesOf(issues);
    } else if (seg.type === 'PLAYTEST') {
      const result = seg.events.find((e) => e.type === 'PLAYTEST_RESULT')?.payload;
      const checks = arr<Check>(result?.checks);
      const failed = checks.filter((c) => !c.passed);
      if (failed.length) {
        entry.bad = true;
        say('试玩没有通过：');
        entry.failures = failed.map((c) => ({ text: failText(c), detail: c.detail ? `${checkName(c.name)}：${c.detail}` : '' }));
      } else {
        say(`在浏览器里试玩了一遍，${checks.length} 项硬性检查全部通过。`);
        entry.checks = checks.map((c) => checkName(c.name)).join(' · ');
      }
      // In the header, beside the duration, so the failure line keeps leading into its list.
      if (opts.single || result?.reportOnly === true) entry.time = [entry.time, REPORT_ONLY].filter(Boolean).join(' · ');
      entry.ai = aiBlock(result?.aiPlay as Record<string, unknown> | undefined, i === lastPlaytest ? opts.previewBase : null);
      if (entry.ai?.bad) entry.bad = true;
    } else if (seg.type === 'COMMIT') {
      const commit = finishedEvent?.payload.commit as string | undefined;
      say(commit ? `提交 ${commit.slice(0, 7)}，游戏上线。` : '提交代码，游戏上线。');
    }
    entries.push(entry);

    const fun = seg.events.find((e) => e.type === 'FUN_SCORE')?.payload;
    if (fun) {
      entries.push({
        key: `${i}-judge`, actor: 'AI 评委', cls: 'judge', mono: '评', running: false, time: '看截图打分，仅供参考',
        lines: [scoreLine(fun.scores as Record<string, number>), String(fun.summary ?? '')].filter(Boolean),
        quotes: [], failures: [], checks: '', ai: null, hints: arr<string>(fun.suggestions).map(String), blocked: '',
      });
    }
  });

  const later = laterAudit(afterFinish(events));
  if (later) entries.push(later);

  const raw = (finishedEvent?.payload.reason as string | null | undefined) ?? null;
  const reason = finished === 'CANCELLED' ? '你取消了这一版，游戏保持上一版不变。' : raw;
  return { entries, note, finished, reason };
}

/**
 * The audit of a finished run, done after the fact: its latest result, else its latest failure; null when the
 * run was never audited afterwards.
 */
function laterAudit(after: RunEvent[]): Entry | null {
  const base = { key: 'audit', actor: AUDIT_ACTOR, cls: 'codex', mono: 'X', running: false, time: '事后补做',
    quotes: [] as Quote[], failures: [], checks: '', ai: null, hints: [], blocked: '' };
  const result = after.filter((e) => e.type === 'REVIEW_RESULT' && e.payload.audit === true).pop();
  if (result) {
    const issues = arr<Issue>(result.payload.issues);
    return { ...base, lines: [auditLine(issues)], quotes: quotesOf(issues) };
  }
  const failure = after.filter((e) => e.type === 'LOG' && String(e.payload.message ?? '').startsWith(AUDIT_FAILED_LOG)).pop();
  if (failure) {
    return { ...base, bad: true, lines: [`审计没有完成：${String(failure.payload.message).slice(AUDIT_FAILED_LOG.length)}`] };
  }
  return null;
}

/** "拦截了 3 次外联：evil.com、x.io:8080" for the step's NETWORK_BLOCKED events. */
function blockedLine(events: RunEvent[]): string {
  const reqs = events.filter((e) => e.type === 'NETWORK_BLOCKED')
    .flatMap((e) => arr<{ host: string; port: number; count: number }>(e.payload.requests));
  if (!reqs.length) return '';
  const total = reqs.reduce((n, r) => n + (Number(r.count) || 1), 0);
  const targets = [...new Set(reqs.map((r) => (Number(r.port) === 443 ? r.host : `${r.host}:${r.port}`)))];
  return `拦截了 ${total} 次外联：${targets.join('、')}`;
}

function aiBlock(ai: Record<string, unknown> | undefined, previewBase: string | null): AiBlock | null {
  if (!ai || ai.skipped) return null;
  const shots = previewBase
    ? arr<{ file: string; label: string }>(ai.shots).filter((s) => s.file).map((s) => ({ src: previewBase + s.file, label: s.label }))
    : [];
  if (ai.inconclusive) return { lead: 'AI 试玩员写的脚本没能跑完，这一项不影响结果。', bad: false, items: [], shots };
  const items = arr<{ message: string; passed: boolean }>(ai.assertions).map((a) => ({ text: a.message, passed: !!a.passed }));
  const missed = items.filter((a) => !a.passed).length;
  const lead = missed
    ? `AI 试玩员又亲自玩了一局，${items.length} 项检查里有 ${missed} 项没过${ai.waived ? '（修复轮数已用完，按硬性检查放行）' : '：'}`
    : `AI 试玩员又亲自玩了一局，${items.length} 项检查全部通过：`;
  return { lead, bad: missed > 0 && !ai.waived, items, shots };
}

// ---------- after a failure: what to try next ----------

export type FailureKind = 'timeout' | 'playtest' | 'step' | 'sandbox' | 'other';

/** Classifies a failed run's error the way eval/metrics.mjs failureReason does. */
export function failureKind(error: string | null | undefined): FailureKind {
  const err = error ?? '';
  if (err === 'run timeout') return 'timeout';
  if (err.startsWith('playtest still failing')) return 'playtest';
  // Only the steps that call a model engine; PLAYTEST/COMMIT failing says nothing about the model service.
  if (/^(CODE|FIX|REVIEW) step failed/.test(err)) return 'step';
  if (err.startsWith('sandbox lost')) return 'sandbox';
  return 'other';
}

const ADVICE: Record<FailureKind, string | null> = {
  timeout: '这次需求可能太大了，试试拆成两步：先做核心玩法，再追加细节。',
  playtest: 'AI 试了几次都没修好这个问题，可以换个说法，或者在需求里说清楚操作方式。',
  step: '模型服务出了问题，先到「自检」看看连通性，再重试。',
  sandbox: 'Docker 不太稳定，确认 Docker Desktop 正常后再重试。',
  other: null,
};

export const adviceFor = (kind: FailureKind) => ADVICE[kind];

// ---------- cost: time and tokens ----------

export interface EngineUsage { source: string; label: string; inputTokens: number; outputTokens: number }
/**
 * ms: the steps' working time summed, as the story tells them (a running step counts up to now), so the
 * downtime of a restart or a lost sandbox is left out. A run without steps (a restore) counts from its first
 * event to RUN_FINISHED or now. null without events.
 */
export interface RunCost { ms: number | null; engines: EngineUsage[] }

const ENGINE_LABELS: Record<string, string> = { claude: 'Claude', codex: 'Codex' };

/** Time spent and tokens used per engine (summed USAGE events), from a run's event log. */
export function runCost(events: RunEvent[], now = Date.now()): RunCost {
  if (!events.length) return { ms: null, engines: [] };
  const finished = events.find((e) => e.type === 'RUN_FINISHED');
  const live = () => Math.max(now, Date.parse(events[events.length - 1].ts));
  const segs = segmentsOf(events);
  const ms = segs.length
    ? segs.reduce((sum, seg, i) => sum + Math.max(0, (segmentEnd(segs, i, finished) ?? live()) - seg.start), 0)
    : Math.max(0, (finished ? Date.parse(finished.ts) : live()) - Date.parse(events[0].ts));
  const bySource = new Map<string, EngineUsage>();
  for (const e of events) {
    if (e.type !== 'USAGE') continue;
    const u = bySource.get(e.source) ?? { source: e.source, label: ENGINE_LABELS[e.source] ?? e.source, inputTokens: 0, outputTokens: 0 };
    u.inputTokens += Number(e.payload.inputTokens) || 0;
    u.outputTokens += Number(e.payload.outputTokens) || 0;
    bySource.set(e.source, u);
  }
  const rank = (s: string) => { const i = Object.keys(ENGINE_LABELS).indexOf(s); return i < 0 ? 99 : i; };
  const engines = [...bySource.values()].sort((a, b) => rank(a.source) - rank(b.source));
  return { ms, engines };
}

const oneDecimal = (n: number) => String(Math.round(n * 10) / 10);

/** 341000 → "34.1 万", 8700 → "8.7 千", 950 → "950". */
export function formatTokens(n: number) {
  if (Math.round(n / 1000 * 10) / 10 >= 10) return `${oneDecimal(n / 10_000)} 万`;
  if (n >= 1000) return `${oneDecimal(n / 1000)} 千`;
  return String(n);
}

/** "用时 2 分 41 秒 · Claude 输入 34.1 万 / 输出 8.7 千 token"; '' without events. */
export function costLine(c: RunCost) {
  if (c.ms == null) return '';
  return [`用时 ${duration(c.ms)}`,
    ...c.engines.map((u) => `${u.label} 输入 ${formatTokens(u.inputTokens)} / 输出 ${formatTokens(u.outputTokens)} token`)].join(' · ');
}
