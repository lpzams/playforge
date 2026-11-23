// Pure derivations for the single-agent comparison (game page) and the architecture page, all from run events:
// the metrics of a run's last playtest, what the platform caught and which layer caught it, and one timeline row per
// step with the diagram parts it used. A classic script (the site has no build step): in the browser it defines the
// global Compare, in Node (showcase/compare.test.mjs) it is the module's export.
const Compare = (() => {
  const arr = (v) => (Array.isArray(v) ? v : []);

  const LAYER_LABELS = { review: '交叉审查（Codex）', probe: '硬性检查（探针）', ai: 'AI 实玩' };

  const CHECK_NAMES = {
    build: '构建', load: '加载', probe: '探针', not_blank: '画面', no_errors: '无报错', restart: '重新开始', harness: '试玩脚本',
  };
  const checkName = (n) => (n.startsWith('action:') ? `按键 ${n.slice(7)}` : CHECK_NAMES[n] || n);
  const KEY_NAMES = { Space: '空格', ArrowLeft: '←', ArrowRight: '→', ArrowUp: '↑', ArrowDown: '↓', Enter: '回车',
    left: '←', right: '→', up: '↑', down: '↓', space: '空格' };

  /** A failed playtest check in plain Chinese. */
  function failText(c) {
    if (c.name.startsWith('action:')) {
      const key = (c.detail || '').match(/pressing (\w+)/)?.[1] || c.name.slice(7);
      return key ? `按${KEY_NAMES[key] || key}键后，游戏没有任何反应` : `「${c.name.slice(7)}」操作没有效果`;
    }
    return {
      restart: '重新开始后，游戏没有回到初始状态', not_blank: '游戏画面是一片空白', load: '游戏页面打不开',
      no_errors: '运行时有报错', probe: '游戏没有接入测试探针', build: '代码构建失败',
    }[c.name] || `${checkName(c.name)}没有通过`;
  }

  const firstSentence = (s) => (String(s).match(/^[\s\S]*?[.。](?=\s|$)/)?.[0] || String(s)).trim();

  /** A run's steps, each with the events that happened during it. */
  function steps(run) {
    const out = [];
    for (const e of arr(run && run.events)) {
      if (e.type === 'STEP_STARTED') {
        const p = e.payload || {};
        out.push({ type: p.type, round: p.round || 0, trigger: p.trigger, resume: !!p.resume, events: [] });
      } else if (out.length) {
        out[out.length - 1].events.push(e);
      }
    }
    return out;
  }

  const payloadOf = (s, type) => s.events.find((e) => e.type === type)?.payload || null;
  const blockersOf = (s) => arr(payloadOf(s, 'REVIEW_RESULT')?.issues).filter((i) => i.severity === 'BLOCKER');
  const locOf = (i) => (i.file ? `${i.file}${i.line != null ? ':' + i.line : ''}` : null);
  /** The control group's REVIEW step is a Codex audit (report only), not a step of a fix loop. */
  const isAudit = (run, s) => s.type === 'REVIEW' && (!!(run && run.pipeline === 'SINGLE') || payloadOf(s, 'REVIEW_RESULT')?.audit === true);
  const loopReviews = (run, ss) => ss.filter((s) => s.type === 'REVIEW' && !isAudit(run, s));

  /**
   * The Codex audit of a control run (report only), from its last REVIEW_RESULT marked audit — inside the run or
   * added after RUN_FINISHED. Null when the run was never audited.
   */
  function audit(run) {
    const found = arr(run && run.events).filter((e) => e.type === 'REVIEW_RESULT' && e.payload && e.payload.audit === true);
    if (!found.length) return null;
    const p = found[found.length - 1].payload;
    const issues = arr(p.issues).map((i) => ({ severity: i.severity, loc: locOf(i), text: firstSentence(i.message || '') }));
    const blockers = issues.filter((i) => i.severity === 'BLOCKER').length;
    return { parsed: p.parsed !== false, blockers, suggestions: issues.length - blockers, issues };
  }
  const aiOf = (p) => {
    const a = p && p.aiPlay;
    if (!a || a.skipped) return null;
    return a;
  };

  /**
   * The run's result as delivered: its last playtest's hard checks and AI assertions, the judge's scores, and how
   * many review and fix steps it went through.
   */
  function metrics(run) {
    const ss = steps(run);
    const tests = ss.filter((s) => s.type === 'PLAYTEST' && payloadOf(s, 'PLAYTEST_RESULT'));
    const last = tests.length ? payloadOf(tests[tests.length - 1], 'PLAYTEST_RESULT') : null;
    const list = arr(last && last.checks);
    const failed = list.filter((c) => !c.passed).map((c) => ({ name: c.name, text: failText(c), detail: c.detail || '' }));
    const a = aiOf(last);
    let ai = { state: 'skipped', passed: 0, total: 0, failed: [], waived: false };
    if (a && a.inconclusive) ai = { ...ai, state: 'inconclusive' };
    else if (a) {
      const as = arr(a.assertions);
      ai = { state: 'ran', passed: as.filter((x) => x.passed).length, total: as.length,
        failed: as.filter((x) => !x.passed).map((x) => x.message), waived: !!a.waived };
    }
    const funs = ss.flatMap((s) => s.events.filter((e) => e.type === 'FUN_SCORE'));
    const fun = funs.length ? funs[funs.length - 1].payload : null;
    return {
      checks: { passed: list.length - failed.length, total: list.length, failed },
      ai,
      fun: fun ? { scores: fun.scores || {}, summary: fun.summary || '' } : null,
      reviews: loopReviews(run, ss).length,
      audit: audit(run),
      fixes: ss.filter((s) => s.type === 'FIX').length,
    };
  }

  const checksLine = (m) => `硬性检查 ${m.checks.passed}/${m.checks.total} 项通过`;
  const aiLine = (m) => (m.ai.state === 'skipped' ? 'AI 实玩没有运行'
    : m.ai.state === 'inconclusive' ? 'AI 实玩无结论（脚本没能跑完）' : `AI 实玩 ${m.ai.passed}/${m.ai.total} 项通过`);

  const roundsText = (rounds) => (rounds[0] === rounds[rounds.length - 1] ? `第 ${rounds[0]} 轮` : `第 ${rounds[0]}–${rounds[rounds.length - 1]} 轮`);

  /**
   * Every problem the platform stopped during the run, in order, with the layer that caught it and how it ended:
   * REVIEW blockers (Codex), failed hard checks (probe) and failed AI assertions — each followed through the fix loop.
   */
  function intercepted(run) {
    if (run && run.pipeline === 'SINGLE') return []; // report-only playtest: nothing is stopped
    const ss = steps(run);
    const out = [];
    const seenReview = new Set();
    for (let i = 0; i < ss.length; i++) {
      if (ss[i].type !== 'REVIEW' || isAudit(run, ss[i])) continue;
      for (const b of blockersOf(ss[i])) {
        if (seenReview.has(b.message)) continue;
        seenReview.add(b.message);
        const rounds = [];
        let fix = '';
        for (let j = i + 1; j < ss.length && !fix; j++) {
          const s = ss[j];
          if (s.type === 'FIX') rounds.push(s.round);
          else if (s.type === 'REVIEW' && rounds.length) {
            const again = blockersOf(s);
            if (!again.length) fix = `修复循环${roundsText(rounds)}修好`;
            else if (!again.some((x) => x.message === b.message)) fix = `修复循环${roundsText(rounds)}后不再报这一条`;
          } else if (s.type === 'PLAYTEST' || s.type === 'COMMIT') break;
        }
        if (!fix) fix = '审查轮数用完，交给试玩结果仲裁';
        out.push({ layer: 'review', label: LAYER_LABELS.review, text: firstSentence(b.message),
          loc: locOf(b), fix, at: i, order: 0 });
      }
    }

    // Hard checks and AI assertions: from the first playtest that failed one to the first later playtest it passed.
    const tracked = new Map();
    for (let i = 0; i < ss.length; i++) {
      const s = ss[i];
      if (s.type !== 'PLAYTEST') continue;
      const p = payloadOf(s, 'PLAYTEST_RESULT');
      if (!p) continue;
      const a = aiOf(p);
      const results = arr(p.checks).map((c) => ({ key: `check:${c.name}`, layer: 'probe', text: failText(c), passed: c.passed }));
      if (a && !a.inconclusive) {
        for (const x of arr(a.assertions)) results.push({ key: `ai:${x.message}`, layer: 'ai', text: x.message, passed: x.passed, waived: !!a.waived });
      }
      for (const r of results) {
        const t = tracked.get(r.key);
        if (!t) {
          if (!r.passed && !r.waived) tracked.set(r.key, { ...r, at: i, end: null, last: r });
        } else if (t.end == null) {
          t.last = r;
          if (r.passed) t.end = i;
        }
      }
    }
    for (const t of tracked.values()) {
      const until = t.end == null ? ss.length : t.end;
      const rounds = ss.slice(t.at + 1, until).filter((s) => s.type === 'FIX').map((s) => s.round);
      let fix;
      if (t.end != null) fix = rounds.length ? `修复循环${roundsText(rounds)}修好` : '重新试玩时通过';
      else if (t.last.waived) fix = '修复轮数用完，按硬性检查放行';
      else fix = '最终没有修好';
      out.push({ layer: t.layer, label: LAYER_LABELS[t.layer], text: t.text, loc: null, fix, at: t.at, order: t.layer === 'probe' ? 1 : 2 });
    }
    return out.sort((x, y) => x.at - y.at || x.order - y.order)
      .map(({ layer, label, text, loc, fix }) => ({ layer, label, text, loc, fix }));
  }

  /** "单 Agent 交付的代码经 Codex 审计：…" for the left column. */
  function auditLine(a) {
    const head = '单 Agent 交付的代码经 Codex 审计：';
    if (!a.parsed) return `${head}Codex 没有给出结论`;
    return a.blockers ? `${head}${a.blockers} 个必须修改的问题（未修复）` : `${head}没有必须修改的问题`;
  }

  /** "PlayForge：Codex 审查拦下 M 个…，修复循环 K 轮后复查通过" for the right column. */
  function reviewLine(r) {
    if (!r.blockers) return 'PlayForge：Codex 审查一次通过，没有必须修改的问题';
    return `PlayForge：Codex 审查拦下 ${r.blockers} 个必须修改的问题，修复循环 ${r.rounds} 轮后${r.passed ? '复查通过' : '仍有问题，交给试玩结果仲裁'}`;
  }

  /**
   * The same Codex review standard on both sides: the audit blockers the single agent shipped (left, not fixed) and
   * the review blockers the platform caught in its loop (right, all rounds). Not paired one to one: two reviews word
   * the same problem differently, and matching them by wording would be a guess.
   */
  function reviewComparison(left, platformRun, caught) {
    if (!left.audit) return null;
    const ss = steps(platformRun);
    const reviews = loopReviews(platformRun, ss);
    const lastReview = reviews[reviews.length - 1];
    const items = caught.filter((i) => i.layer === 'review').map((i) => ({ ...i,
      status: /修好|不再报/.test(i.fix) ? '拦下并修好' : '拦下，审查轮数用完' }));
    const right = { blockers: items.length,
      rounds: ss.filter((s) => s.type === 'FIX' && s.trigger === 'REVIEW').length,
      passed: !lastReview || !blockersOf(lastReview).length, items };
    right.line = reviewLine(right);
    const a = left.audit;
    return {
      left: { parsed: a.parsed, blockers: a.blockers, suggestions: a.suggestions, line: auditLine(a),
        items: a.issues.filter((i) => i.severity === 'BLOCKER').map((i) => ({ text: i.text, loc: i.loc, status: '交付时仍带着' })) },
      right,
    };
  }

  /**
   * Single agent (left) vs PlayForge (right): checks and identical AI assertions that pass on the right but failed on
   * the left; the left's failed assertions that the right's own script has no identical counterpart for; and what
   * the platform intercepted on the way.
   */
  function differences(baselineRun, platformRun) {
    const left = metrics(baselineRun);
    const right = metrics(platformRun);
    const ss = steps(platformRun).filter((s) => s.type === 'PLAYTEST' && payloadOf(s, 'PLAYTEST_RESULT'));
    const last = ss.length ? payloadOf(ss[ss.length - 1], 'PLAYTEST_RESULT') : null;
    const rightChecks = new Map(arr(last && last.checks).map((c) => [c.name, c.passed]));
    const rightAi = right.ai.state === 'ran' ? new Map(arr(aiOf(last).assertions).map((x) => [x.message, x.passed])) : new Map();
    const fixed = [];
    for (const c of left.checks.failed) if (rightChecks.get(c.name) === true) fixed.push({ layer: 'probe', label: LAYER_LABELS.probe, text: c.text });
    const leftOnly = [];
    if (left.ai.state === 'ran') {
      for (const m of left.ai.failed) {
        if (rightAi.get(m) === true) fixed.push({ layer: 'ai', label: LAYER_LABELS.ai, text: m });
        else if (!rightAi.has(m)) leftOnly.push(m);
      }
    }
    const caught = intercepted(platformRun);
    return { left, right, fixed, leftOnly, intercepted: caught, audit: reviewComparison(left, platformRun, caught) };
  }

  /** "同样的模型单独交付时：…。在这里由 … 拦下，…后交付：…。" for the architecture page. */
  function summary(baselineRun, platformRun) {
    const d = differences(baselineRun, platformRun);
    const misses = [...d.left.checks.failed.map((c) => c.text), ...(d.left.ai.state === 'ran' ? d.left.ai.failed : [])];
    const leftText = `同样的模型单独交付时：${checksLine(d.left)}，${aiLine(d.left)}${misses.length ? `（没过：${misses.join('；')}）` : ''}。`;
    const counts = ['review', 'probe', 'ai'].map((l) => [l, d.intercepted.filter((i) => i.layer === l).length]).filter(([, n]) => n);
    const caught = counts.length ? `在这里由${counts.map(([l, n]) => `${LAYER_LABELS[l]}拦下 ${n} 个问题`).join('、')}` : '在这里每道关都一次通过';
    const loop = d.right.fixes ? `，经过 ${d.right.fixes} 轮修复循环后交付` : '，直接交付';
    let audited = '';
    if (d.audit) {
      const l = d.audit.left;
      const r = d.audit.right;
      const leftPart = !l.parsed ? '单 Agent 交付的代码做了审计，但 Codex 没有给出结论'
        : l.blockers ? `单 Agent 交付的代码审计出 ${l.blockers} 个必须修改的问题，没有修复` : '单 Agent 交付的代码审计没有必须修改的问题';
      const rightPart = !r.blockers ? 'PlayForge 的审查一次通过'
        : `PlayForge 的审查拦下 ${r.blockers} 个，修复循环 ${r.rounds} 轮后${r.passed ? '复查通过' : '仍有问题，交给试玩结果仲裁'}`;
      audited = `用同一个 Codex 审查标准衡量：${leftPart}；${rightPart}。`;
    }
    return `${leftText}${caught}${loop}：${checksLine(d.right)}，${aiLine(d.right)}。${audited}`;
  }

  /** Diagram parts (see architecture.js) each kind of step uses. */
  const PARTS = {
    CODE: ['planner', 'engine', 'eng-claude', 'sandbox'],
    REVIEW: ['planner', 'engine', 'eng-codex', 'review', 'sandbox'],
    FIX: ['planner', 'engine', 'eng-claude', 'sandbox'],
    PLAYTEST: ['planner', 'playtest', 'probe', 'sandbox'],
    COMMIT: ['planner', 'git'],
  };
  const LAYER_OF = { CODE: 'write', REVIEW: 'review', FIX: 'fix', PLAYTEST: 'playtest', COMMIT: 'commit' };

  function auditFound(p) {
    if (!p || p.parsed === false) return 'Codex 没有给出结论';
    const issues = arr(p.issues);
    const blockers = issues.filter((x) => x.severity === 'BLOCKER').length;
    const others = issues.length - blockers;
    return blockers ? `Codex 指出 ${blockers} 个必须修改的问题${others ? `（另有 ${others} 条建议）` : ''}`
      : `Codex 没有发现必须修改的问题${others ? `（${others} 条建议）` : ''}`;
  }

  function blockedSummary(events) {
    const reqs = events.filter((e) => e.type === 'NETWORK_BLOCKED').flatMap((e) => arr(e.payload && e.payload.requests));
    if (!reqs.length) return null;
    const total = reqs.reduce((n, r) => n + (Number(r.count) || 1), 0);
    const targets = [...new Set(reqs.map((r) => (Number(r.port) === 443 ? r.host : `${r.host}:${r.port}`)))];
    return `NETWORK_BLOCKED → 网关拦下 ${total} 次外联：${targets.join('、')}`;
  }

  /**
   * The architecture page's timeline of one run: a row per step (plus refused outbound requests and the event log),
   * each with its layer, the diagram parts involved and one sentence derived from the events.
   * @param runIndex 0 for the first version (written from the one-sentence request), later runs are changes
   */
  function timeline(run, runIndex = 0) {
    const ss = steps(run);
    const single = run && run.pipeline === 'SINGLE';
    const failedRun = run && run.status === 'FAILED'
      || arr(run && run.events).some((e) => e.type === 'RUN_FINISHED' && e.payload && e.payload.status === 'FAILED');
    const rows = [];
    let reviews = 0;
    ss.forEach((s, i) => {
      const next = ss[i + 1];
      const arrow = next ? ` → ${s.type === 'REVIEW' && !isAudit(run, s) ? '状态机进入 ' : ''}${next.type}` : failedRun ? ' → 运行失败' : '';
      const resumed = s.resume ? '（服务重启后从断点续跑）' : '';
      const parts = [...(PARTS[s.type] || ['planner'])];
      let text;
      let bad = false;
      if (s.type === 'CODE') {
        const files = new Set(s.events.filter((e) => e.type === 'FILE_CHANGED').map((e) => e.payload && e.payload.path)).size;
        const what = runIndex ? '按修改需求改代码' : `写第一版${files ? `，改动 ${files} 个文件` : ''}`;
        text = `CODE${resumed}：状态机派 Claude 在沙箱里${what}${arrow}`;
      } else if (s.type === 'REVIEW' && isAudit(run, s)) {
        parts.splice(parts.indexOf('review'), 1); // an audit uses Codex, not the review loop
        text = `REVIEW（审计）${resumed}：${auditFound(payloadOf(s, 'REVIEW_RESULT'))}。对照组只审计，不修复${arrow}`;
      } else if (s.type === 'REVIEW') {
        reviews++;
        const r = payloadOf(s, 'REVIEW_RESULT');
        const issues = arr(r && r.issues);
        const blockers = issues.filter((x) => x.severity === 'BLOCKER').length;
        const others = issues.length - blockers;
        const found = !r ? 'Codex 没有给出结论'
          : blockers ? `Codex 指出 ${blockers} 个必须修改的问题${others ? `（另有 ${others} 条建议）` : ''}`
            : others ? `Codex 只提了 ${others} 条建议，没有必须修改的问题` : 'Codex 没有发现必须修改的问题';
        bad = blockers > 0;
        text = `REVIEW 第 ${reviews} 轮${resumed}：${found}${arrow}`;
      } else if (s.type === 'FIX') {
        parts.push(s.trigger === 'PLAYTEST' ? 'playtest' : 'review');
        text = `FIX 第 ${s.round} 轮${resumed}：Claude ${s.trigger === 'PLAYTEST' ? '按试玩报告修复' : '按审查意见修改'}${arrow}`;
      } else if (s.type === 'PLAYTEST') {
        const p = payloadOf(s, 'PLAYTEST_RESULT');
        const list = arr(p && p.checks);
        const failedChecks = list.filter((c) => !c.passed);
        const bits = [];
        if (!p) bits.push('没有拿到试玩结果');
        else if (failedChecks.length) bits.push(`硬性检查 ${failedChecks.length} 项未过（${failedChecks.map((c) => checkName(c.name)).join('、')}）`);
        else bits.push(`${list.length} 项硬性检查通过`);
        const a = aiOf(p);
        if (a) {
          parts.push('aiplayer', 'eng-play');
          const as = arr(a.assertions);
          const missed = as.filter((x) => !x.passed).length;
          if (a.inconclusive) bits.push('AI 实玩无结论（不影响结果）');
          else if (missed) bits.push(`AI 实玩 ${missed} 项未过${a.waived ? '（修复轮数用完，按硬性检查放行）' : ''}`);
          else bits.push(`AI 实玩 ${as.length} 项全部通过`);
          if (missed && !a.waived && !a.inconclusive) bad = true;
        }
        if (failedChecks.length || !p) bad = true;
        let line = bits.join('，');
        if (s.events.some((e) => e.type === 'FUN_SCORE')) {
          if (!parts.includes('eng-play')) parts.push('eng-play');
          line += '；AI 评委打分（只报告）';
        }
        if (single) line += '。对照组只记录，不触发修复';
        text = `PLAYTEST${resumed}：${line}${arrow}`;
      } else if (s.type === 'COMMIT') {
        text = `COMMIT${resumed}：提交到 Git，导出可以玩的预览`;
      } else {
        text = `${s.type}${resumed}${arrow}`;
      }
      if (s.resume && !parts.includes('planner')) parts.unshift('planner');
      rows.push({ tag: s.type, layer: LAYER_OF[s.type] || 'planner', parts, text, bad, resume: s.resume });
      const blocked = blockedSummary(s.events);
      if (blocked) rows.push({ tag: 'NETWORK_BLOCKED', layer: 'egress', parts: ['egress', 'sandbox'], text: blocked, bad: false, resume: false });
    });
    const evs = arr(run && run.events);
    const finishedAt = evs.findIndex((e) => e.type === 'RUN_FINISHED');
    const late = finishedAt < 0 ? [] : evs.slice(finishedAt + 1).filter((e) => e.type === 'REVIEW_RESULT' && e.payload && e.payload.audit === true);
    if (late.length) {
      rows.push({ tag: 'AUDIT', layer: 'review', parts: ['engine', 'eng-codex', 'sandbox'], bad: false, resume: false,
        text: `事后审计：运行结束后用同一个 Codex 审查标准审计交付的代码，${auditFound(late[late.length - 1].payload)}，只报告不修复` });
    }
    const n = evs.length;
    if (n) rows.push({ tag: 'EVENTS', layer: 'events', parts: ['events', 'planner'], text: `全程 ${n} 条事件落库，回放就来自这里`, bad: false, resume: false });
    return rows;
  }

  return { LAYER_LABELS, checkName, failText, steps, metrics, checksLine, aiLine, auditLine, reviewLine, intercepted, differences, summary, timeline };
})();

if (typeof module !== 'undefined' && module.exports) module.exports = Compare;
