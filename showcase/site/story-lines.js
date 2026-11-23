// Pure wording shared by the game page and the replay: refused outbound requests per step, and the run's time and
// tokens. Same rules and wording as web/src/story/story.ts. A classic script (the site has no build step): in the
// browser it defines the global StoryLines, in Node (showcase/story-lines.test.mjs) it is the module's export.
const StoryLines = (() => {
  const arr = (v) => (Array.isArray(v) ? v : []);

  const duration = (ms) => (ms < 1000 ? '不到 1 秒' : ms < 60_000 ? `${Math.round(ms / 1000)} 秒`
    : `${Math.floor(ms / 60_000)} 分 ${Math.round((ms % 60_000) / 1000)} 秒`);

  /** "拦截了 3 次外联：evil.com、x.io:8080" for a step's NETWORK_BLOCKED events; '' when there are none. */
  function blockedLine(events) {
    const reqs = events.filter((e) => e.type === 'NETWORK_BLOCKED').flatMap((e) => arr(e.payload && e.payload.requests));
    if (!reqs.length) return '';
    const total = reqs.reduce((n, r) => n + (Number(r.count) || 1), 0);
    const targets = [...new Set(reqs.map((r) => (Number(r.port) === 443 ? r.host : `${r.host}:${r.port}`)))];
    return `拦截了 ${total} 次外联：${targets.join('、')}`;
  }

  const ENGINE_LABELS = { claude: 'Claude', codex: 'Codex' };

  /**
   * Time and tokens of a run (or of a prefix of its log, during the replay).
   * ms: the sum of the steps' own durations — STEP_STARTED to its STEP_FINISHED; a step without one ends where the
   * next step starts, except when that is a resumption after a restart (the downtime doesn't count), and the open
   * step ends at its latest event. null without steps. engines: summed USAGE per source, Claude first.
   */
  function runCost(events) {
    const segs = [];
    for (const e of events) {
      const t = Date.parse(e.ts);
      if (e.type === 'STEP_STARTED') segs.push({ start: t, last: t, finished: null, resume: !!(e.payload && e.payload.resume) });
      else if (segs.length) {
        const s = segs[segs.length - 1];
        s.last = t;
        if (e.type === 'STEP_FINISHED' && s.finished == null) s.finished = t;
      }
    }
    const ms = segs.length ? segs.reduce((sum, s, i) => {
      const next = segs[i + 1];
      const end = s.finished != null ? s.finished : next && !next.resume ? next.start : s.last;
      return sum + Math.max(0, end - s.start);
    }, 0) : null;

    const bySource = new Map();
    for (const e of events) {
      if (e.type !== 'USAGE') continue;
      const u = bySource.get(e.source) || { source: e.source, label: ENGINE_LABELS[e.source] || e.source, inputTokens: 0, outputTokens: 0 };
      u.inputTokens += Number(e.payload.inputTokens) || 0;
      u.outputTokens += Number(e.payload.outputTokens) || 0;
      bySource.set(e.source, u);
    }
    const rank = (s) => { const i = Object.keys(ENGINE_LABELS).indexOf(s); return i < 0 ? 99 : i; };
    return { ms, engines: [...bySource.values()].sort((a, b) => rank(a.source) - rank(b.source)) };
  }

  const oneDecimal = (n) => String(Math.round(n * 10) / 10);

  /** 341000 → "34.1 万", 8700 → "8.7 千", 950 → "950". */
  function formatTokens(n) {
    if (Math.round((n / 1000) * 10) / 10 >= 10) return `${oneDecimal(n / 10_000)} 万`;
    if (n >= 1000) return `${oneDecimal(n / 1000)} 千`;
    return String(n);
  }

  /** "用时 2 分 41 秒 · Claude 输入 34.1 万 / 输出 8.7 千 token"; '' without steps. */
  function costLine(c) {
    if (c.ms == null) return '';
    return [`用时 ${duration(c.ms)}`,
      ...c.engines.map((u) => `${u.label} 输入 ${formatTokens(u.inputTokens)} / 输出 ${formatTokens(u.outputTokens)} token`)].join(' · ');
  }

  return { duration, blockedLine, runCost, formatTokens, costLine };
})();

if (typeof module !== 'undefined' && module.exports) module.exports = StoryLines;
