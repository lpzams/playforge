// Game page (game.html?id=...): the player, then the generation told as a short story. Helpers come from common.js.

/** The game shown on this page (screenshot paths need its id). */
let currentGame = null;

const ACTORS = {
  CODE: ['Claude', 'claude', 'C'],
  FIX: ['Claude', 'claude', 'C'],
  REVIEW: ['Codex', 'codex', 'X'],
  PLAYTEST: ['自动试玩', 'play', '试'],
  COMMIT: ['Git', 'git', 'G'],
};

/** One sentence (plus details) per step, in plain language. */
function entry(seg, reviewNo, showShots = false) {
  const [name, cls, mono] = ACTORS[seg.type] || [seg.type, '', '·'];
  const body = [];
  const said = (text, bad = false) => body.push(el('p', { class: `entry-text${bad ? ' bad' : ''}` }, text));

  if (seg.type === 'CODE') {
    const files = new Set(seg.events.filter((e) => e.type === 'FILE_CHANGED').map((e) => e.payload.path)).size;
    said(files ? `根据需求写出了第一版，改动 ${files} 个文件。` : '根据需求写出了第一版。');
  } else if (seg.type === 'FIX') {
    said(seg.trigger === 'PLAYTEST' ? '按试玩报告修复了问题。' : '按审查意见修改了代码。');
  } else if (seg.type === 'REVIEW') {
    const result = seg.events.find((e) => e.type === 'REVIEW_RESULT');
    const issues = result?.payload.issues || [];
    const blockers = issues.filter((i) => i.severity === 'BLOCKER');
    if (!issues.length) said(reviewNo > 1 ? '复查了修改，没有再发现问题。' : '审查通过，没有发现问题。');
    else said(blockers.length ? `指出 ${blockers.length} 个必须修改的问题：` : `提了 ${issues.length} 条改进建议：`);
    for (const it of issues) {
      const loc = it.file ? (it.line != null ? `${it.file}:${it.line}` : it.file) : null;
      body.push(el('div', { class: 'quote' },
        loc ? el('span', { class: 'loc' }, `${it.severity === 'BLOCKER' ? '' : '建议 · '}${loc}`) : null,
        el('p', {}, it.message)));
    }
  } else if (seg.type === 'PLAYTEST') {
    const result = seg.events.find((e) => e.type === 'PLAYTEST_RESULT');
    const checks = result?.payload.checks || [];
    const failedChecks = checks.filter((x) => !x.passed);
    if (!failedChecks.length) {
      said(`在浏览器里试玩了一遍，${checks.length} 项硬性检查全部通过。`);
      body.push(el('p', { class: 'checklist' }, checks.map((c) => checkName(c.name)).join(' · ')));
    } else {
      said('试玩没有通过：', true);
      const ul = el('ul', { class: 'failed' });
      for (const c of failedChecks) ul.append(el('li', {}, failText(c), c.detail ? el('span', {}, `（${checkName(c.name)}：${c.detail}）`) : null));
      body.push(ul);
    }
    body.push(...aiPlayBlock(seg, showShots));
  } else if (seg.type === 'COMMIT') {
    said('提交代码，游戏上线。');
  }
  const blocked = StoryLines.blockedLine(seg.events);
  if (blocked) body.push(el('p', { class: 'checklist' }, blocked));

  return el('li', { class: 'entry' },
    el('div', { class: `who ${cls}` }, mono),
    el('div', {},
      el('div', { class: 'entry-head' }, el('span', { class: 'name' }, name), el('span', {}, duration(seg.ms))),
      ...body));
}

/** What the AI player checked in its own round, with its screenshots (inside a playtest entry). */
/** @param showShots only the build's last playthrough has its screenshots on disk (earlier rounds were overwritten) */
function aiPlayBlock(seg, showShots) {
  const { ai } = playOf(seg);
  if (!ai || ai.skipped) return [];
  const out = [];
  const asserts = ai.assertions || [];
  if (ai.inconclusive) {
    out.push(el('p', { class: 'entry-text muted' }, 'AI 试玩员写的脚本没能跑完，这一项不影响结果。'));
  } else {
    const failed = asserts.filter((a) => !a.passed);
    out.push(el('p', { class: `entry-text${failed.length && !ai.waived ? ' bad' : ''}` },
      failed.length
        ? `AI 试玩员又亲自玩了一局，${asserts.length} 项检查里有 ${failed.length} 项没过${ai.waived ? '（修复轮数已用完，按硬性检查放行）' : '：'}`
        : `AI 试玩员又亲自玩了一局，${asserts.length} 项检查全部通过：`));
    out.push(el('ul', { class: 'ai-checks' }, ...asserts.map((a) => el('li', { class: a.passed ? '' : 'fail' }, a.message))));
  }
  const shots = showShots ? (ai.shots || []).filter((s) => s.file) : [];
  if (shots.length) {
    out.push(el('div', { class: 'shots' }, ...shots.map((s) => el('figure', {},
      el('img', { src: `games/${currentGame.id}/play/${s.file}`, alt: s.label, loading: 'lazy' }),
      el('figcaption', {}, s.label)))));
  }
  return out;
}

/** The judge's opinion, as its own entry after the playtest that produced the screenshots. */
function judgeEntry(seg) {
  const { fun } = playOf(seg);
  if (!fun) return null;
  return el('li', { class: 'entry' },
    el('div', { class: 'who judge' }, '评'),
    el('div', {},
      el('div', { class: 'entry-head' }, el('span', { class: 'name' }, 'AI 评委'), el('span', {}, '看截图打分，仅供参考')),
      el('p', { class: 'entry-text' }, scoreLine(fun.scores)),
      fun.summary ? el('p', { class: 'entry-text' }, fun.summary) : null,
      (fun.suggestions || []).length ? el('ul', { class: 'ai-checks hint' }, ...fun.suggestions.map((s) => el('li', {}, s))) : null));
}

/** The request that started a run, with what the run cost (time and tokens) underneath. */
function requestEntry(game, run, i) {
  const cost = StoryLines.costLine(StoryLines.runCost(run.events));
  return el('li', { class: 'entry' },
    el('div', { class: 'who user' }, '需'),
    el('div', {},
      el('div', { class: 'entry-head' }, el('span', { class: 'name' }, i ? '修改需求' : '一句话需求')),
      el('p', { class: 'entry-text' }, run.instruction || game.prompt),
      cost ? el('p', { class: 'cost' }, cost) : null));
}

function story(game) {
  const items = [];
  for (const [i, run] of game.runs.entries()) {
    let reviews = 0;
    items.push(requestEntry(game, run, i));
    const segs = segments(run);
    const lastPlaytest = run === game.runs[game.runs.length - 1] ? segs.filter((s) => s.type === 'PLAYTEST').pop() : null;
    for (const seg of segs) {
      if (seg.type === 'REVIEW') reviews++;
      items.push(entry(seg, reviews, seg === lastPlaytest));
      if (seg.type === 'PLAYTEST') {
        const j = judgeEntry(seg);
        if (j) items.push(j);
      }
    }
    const texts = coderTexts(run);
    if (texts.length) {
      const note = el('div', { class: 'note' }, texts[texts.length - 1].payload.text);
      note.hidden = true;
      const toggle = el('button', { class: 'pill plain more', type: 'button' }, '查看 Claude 的说明');
      toggle.addEventListener('click', () => {
        note.hidden = !note.hidden;
        toggle.textContent = note.hidden ? '查看 Claude 的说明' : '收起说明';
      });
      items.push(el('li', { class: 'entry' },
        el('div', { class: 'who claude' }, 'C'),
        el('div', {}, el('div', { class: 'entry-head' }, el('span', { class: 'name' }, 'Claude'), el('span', {}, '交付说明')), toggle, note)));
    }
  }
  return items;
}

const KEY_NAMES = { Space: '空格', ArrowLeft: '←', ArrowRight: '→', ArrowUp: '↑', ArrowDown: '↓', Enter: '回车' };

/** A failed playtest check in plain Chinese. */
function failText(c) {
  if (c.name.startsWith('action:')) {
    const key = (c.detail || '').match(/pressing (\w+)/)?.[1];
    return key ? `按${KEY_NAMES[key] || key}键后，游戏没有任何反应` : `「${c.name.slice(7)}」操作没有效果`;
  }
  return {
    restart: '重新开始后，游戏没有回到初始状态', not_blank: '游戏画面是一片空白', load: '游戏页面打不开',
    no_errors: '运行时有报错', probe: '游戏没有接入测试探针', build: '代码构建失败',
  }[c.name] || `${checkName(c.name)}没有通过`;
}

const firstSentence = (s) => (s.match(/^[\s\S]*?[.。](?=\s|$)/)?.[0] || s).trim();

/**
 * What the platform caught: the same request handed straight to an AI (Claude stops at its first version) next to
 * what PlayForge did with that version — every review and playtest gate in order, and what each one stopped.
 */
function guard(game) {
  const events = game.runs.flatMap((r) => r.events);
  const firstText = game.runs.flatMap(coderTexts)[0];
  let aiRounds = 0;
  let fun = null;
  const gates = [];
  const problems = [];
  const seen = new Set();
  let fixes = 0;
  for (const run of game.runs) {
    for (const seg of segments(run)) {
      if (seg.type === 'FIX') fixes++;
      if (seg.type === 'REVIEW') {
        const issues = (seg.events.find((e) => e.type === 'REVIEW_RESULT')?.payload.issues || []).filter((i) => i.severity === 'BLOCKER');
        for (const i of issues) problems.push({ by: 'Codex 审查发现', text: firstSentence(i.message), loc: i.file ? `${i.file}${i.line != null ? ':' + i.line : ''}` : null });
        gates.push({ who: 'Codex 审查', blocked: issues.length > 0,
          text: issues.length ? `拦下 ${issues.length} 个必须修改的问题，打回给 Claude` : '通过' });
      } else if (seg.type === 'PLAYTEST') {
        const p = seg.events.find((e) => e.type === 'PLAYTEST_RESULT')?.payload;
        if (!p) continue;
        const failed = (p.checks || []).filter((c) => !c.passed);
        const again = failed.length > 0 && failed.every((c) => seen.has(c.name));
        for (const c of failed) if (!seen.has(c.name)) { seen.add(c.name); problems.push({ by: '自动试玩发现', text: failText(c) }); }
        gates.push({ who: '自动试玩', blocked: failed.length > 0,
          text: failed.length ? `${again ? '修完再试，问题还在，再次打回' : `拦下：${failed.map(failText).join('；')}，打回给 Claude`}`
            : `${(p.checks || []).length} 项硬性检查全部通过` });
        const { ai, fun: f } = playOf(seg);
        if (f) fun = f;
        if (ai && !ai.skipped && !ai.inconclusive) {
          aiRounds++;
          const missed = (ai.assertions || []).filter((a) => !a.passed);
          for (const a of missed) if (!seen.has(`ai:${a.message}`)) { seen.add(`ai:${a.message}`); problems.push({ by: 'AI 实玩发现', text: a.message }); }
          gates.push({ who: 'AI 实玩', blocked: missed.length > 0 && !ai.waived,
            text: missed.length
              ? (ai.waived ? `${missed.length} 项未过，修复轮数已用完，按硬性检查放行` : `拦下：${missed.map((a) => a.message).join('；')}，打回给 Claude`)
              : `亲自玩了一局，${(ai.assertions || []).length} 项检查全部通过，才允许提交上线` });
        }
      }
    }
  }

  const said = firstText ? plain(firstText.payload.text.split('\n\n')[0]) : '第一版写好了。';
  const n = problems.length;
  const before = el('div', { class: 'cmp before' },
    el('div', { class: 'cmp-title' }, '直接让 AI 写'),
    el('p', { class: 'cmp-lead' }, 'Claude 交付第一版时说：'),
    el('blockquote', {}, said),
    el('p', { class: 'cmp-lead' }, n ? `到这里就结束了。这一版其实带着 ${n} 个问题：` : '到这里就结束了，没有人审查，也没有人真的玩过。'),
    n ? el('ul', { class: 'cmp-problems' }, ...problems.map((p) => el('li', {}, p.text, p.loc ? el('span', { class: 'loc' }, p.loc) : null))) : null,
    el('p', { class: 'cmp-result' }, n ? `结果：带着 ${n} 个问题交到你手上` : '结果：能不能玩，要你自己去试'));
  const after = el('div', { class: 'cmp after' },
    el('div', { class: 'cmp-title' }, '经过 PlayForge'),
    el('p', { class: 'cmp-lead' }, `同一个第一版，接着要过${aiRounds ? '三' : '两'}道关，不过就自动打回修改：`),
    el('ol', { class: 'gates' }, ...gates.map((g) => el('li', { class: g.blocked ? 'blocked' : 'passed' },
      el('span', { class: 'gate-who' }, g.who), el('span', { class: 'gate-text' }, g.text)))),
    el('p', { class: 'cmp-result' }, [n ? `${n} 个问题在上线前修掉` : `${aiRounds ? '三' : '两'}道关都一次通过`, fixes ? `自动修复 ${fixes} 轮，没有人插手` : null,
      `全程 ${duration(analyse(game).totalMs)}`].filter(Boolean).join(' · ')),
    fun ? el('p', { class: 'cmp-fun' }, `AI 评委打分（仅供参考）：${scoreLine(fun.scores)}${fun.summary ? '。' + fun.summary : ''}`) : null);
  return [el('h2', {}, '平台拦下了什么'), el('p', { class: 'story-sub' }, '同一个需求：直接让 AI 写，和交给 PlayForge 写。'), el('div', { class: 'compare' }, before, after)];
}

const archUrl = (g) => `architecture.html?id=${encodeURIComponent(g.id)}`;
const layerTag = (item) => el('span', { class: `layer-tag ${item.layer}` }, item.label);

/** One side of the comparison: the result as delivered, with the same measures on both sides. */
function sideMetrics(m, run, process, review) {
  const item = (t) => (typeof t === 'string' ? el('li', {}, t) : el('li', {}, t.text, t.loc ? el('span', { class: 'loc' }, t.loc) : null));
  const row = (k, v, bad, list) => el('div', { class: 'metric' },
    el('dt', {}, k),
    el('dd', {}, el('span', { class: bad ? 'bad' : 'good' }, v),
      list && list.length ? el('ul', { class: 'metric-fails' }, ...list.map(item)) : null));
  const ms = StoryLines.runCost(run.events).ms;
  return el('dl', { class: 'metrics' },
    row('硬性检查', `${m.checks.passed}/${m.checks.total} 项通过`, m.checks.passed < m.checks.total, m.checks.failed.map((c) => c.text)),
    row('AI 实玩', Compare.aiLine(m).replace(/^AI 实玩 ?/, ''), m.ai.state === 'ran' && m.ai.passed < m.ai.total, m.ai.failed),
    m.fun ? row('AI 评委', scoreLine(m.fun.scores), false) : null,
    review ? row(review.label, review.value, review.bad, review.list) : null,
    el('div', { class: 'metric' }, el('dt', {}, '过程'), el('dd', {}, [process, ms != null ? `用时 ${duration(ms)}` : null].filter(Boolean).join(' · '))));
}

/**
 * The real comparison, when the game has a single-agent control run of the same request: what one agent delivers on
 * its own (playable) next to what PlayForge delivered, then where every difference came from — all from the events.
 */
function compareSection(game, baseline) {
  const left = baseline.runs[0];
  const right = game.runs[0];
  const d = Compare.differences(left, right);
  // The same Codex review on both sides: an audit of what the single agent shipped, the platform's in-loop review.
  const audit = d.audit && {
    left: { label: 'Codex 审计', value: d.audit.left.line.replace(/^.*?审计：/, ''), bad: !d.audit.left.parsed || d.audit.left.blockers > 0, list: d.audit.left.items },
    right: { label: 'Codex 审查', value: d.audit.right.line.replace(/^PlayForge：Codex 审查/, ''), bad: !d.audit.right.passed },
  };

  const frame = el('iframe', { src: playUrl(baseline), sandbox: SANDBOX, title: `${shortTitle(baseline.title)}（单 Agent 版本）`, allow: 'fullscreen', loading: 'lazy' });
  const before = el('div', { class: 'side before' },
    el('div', { class: 'side-title' }, '单 Agent 直接交付'),
    el('p', { class: 'side-sub' }, audit ? '同一句需求，Claude 写完就交付：试玩只记录、不打回；交付的代码再用 Codex 审计一遍，只报告、不修复。'
      : '同一句需求，Claude 写完就交付：没有审查，试玩只记录、不打回。'),
    el('div', { class: 'mini-stage' }, frame),
    el('p', { class: 'mini-hint' }, '可以直接玩：点一下画面，再用键盘操作'),
    sideMetrics(d.left, left, audit ? 'Codex 只审计 · 没有修复' : '没有审查 · 没有修复', audit && audit.left));

  const cover = thumb(game, 'mini-stage cover');
  const toTop = el('a', { class: 'mini-hint', href: '#stage' }, '就是页面顶部这个游戏，回到上面去玩');
  const after = el('div', { class: 'side after' },
    el('div', { class: 'side-title' }, '经过 PlayForge'),
    el('p', { class: 'side-sub' }, '同一句需求，要过 Codex 审查和浏览器试玩，没过就自动打回修改。'),
    cover, toTop,
    sideMetrics(d.right, right, `Codex 审查 ${d.right.reviews} 轮 · 修复 ${d.right.fixes} 轮`, audit && audit.right));

  const why = [el('h3', { class: 'why-title' }, '差别从哪来')];
  if (d.fixed.length) {
    why.push(el('p', { class: 'why-lead' }, 'PlayForge 版本通过、单 Agent 版本没通过的检查：'),
      el('ul', { class: 'why-list' }, ...d.fixed.map((x) => el('li', {}, layerTag(x), el('span', { class: 'why-text' }, x.text)))));
  }
  if (d.leftOnly.length) {
    why.push(el('p', { class: 'why-lead' }, `单 Agent 版本 AI 实玩还有这些没过（PlayForge 一侧的试玩脚本没有完全相同的断言，它的 ${Compare.aiLine(d.right).replace(/^AI 实玩 ?/, '')}）：`),
      el('ul', { class: 'why-list' }, ...d.leftOnly.map((t) => el('li', {}, layerTag({ layer: 'ai', label: Compare.LAYER_LABELS.ai }), el('span', { class: 'why-text' }, t)))));
  }
  if (d.intercepted.length) {
    why.push(el('p', { class: 'why-lead' }, 'PlayForge 在生成过程中拦下的问题，每条是哪一环拦下的：'),
      el('ul', { class: 'why-list' }, ...d.intercepted.map((x) => el('li', {}, layerTag(x),
        el('span', { class: 'why-text' }, x.text, x.loc ? el('span', { class: 'loc' }, x.loc) : null,
          el('span', { class: 'why-fix' }, `→ ${x.fix}`))))));
  } else {
    why.push(el('p', { class: 'why-lead' }, 'PlayForge 这次生成过程中没有拦下问题，每道关都一次通过。'));
  }
  const notes = ['两边用同一个模型、同一套提示词和同一套硬性检查；AI 试玩员各自读自己这一边的代码写试玩脚本，所以两边的 AI 实玩断言不完全相同。'];
  if (d.audit) notes.push('两边用同一个 Codex 审查标准：平台版本在循环里修复，对照组只审计不修复。');
  if (game.runs.length > 1) notes.push('对比的是第 1 版（同一句需求）；页面顶部能玩的是最新一版。');

  return [
    el('div', { class: 'guard-head' },
      el('div', {}, el('h2', {}, '单 Agent 和 PlayForge 的对照'), el('p', { class: 'story-sub' }, '同一句需求，分别交给一个 Agent 直接写，和交给 PlayForge 写。')),
      el('a', { class: 'pill tonal', href: archUrl(game) }, '它是怎么做到的')),
    el('div', { class: 'duel' }, before, after),
    el('div', { class: 'why' }, ...why),
    el('p', { class: 'fine-print' }, notes.join(' ')),
  ];
}

const PAD = 10; // px of the game page background kept around its canvas (see hidpi.js)

/**
 * Plays the game as large as the page allows. The stage takes the canvas aspect ratio (plus a small pad) and the
 * iframe fills it; inside, hidpi.js sizes the canvas to the frame and renders it at full resolution, so the game is
 * sharp instead of a small bitmap stretched up.
 */
function mountGame(game, size) {
  const stage = document.getElementById('stage');
  if (size) document.querySelector('.game-layout').style.setProperty('--ar', ((size.width + PAD * 2) / (size.height + PAD * 2)).toFixed(4));

  const load = () => {
    const frame = el('iframe', { src: playUrl(game), sandbox: SANDBOX, title: shortTitle(game.title), allow: 'fullscreen' });
    // Give the game keyboard focus once it loads, so the arrow keys work without an extra click.
    frame.addEventListener('load', () => { try { frame.contentWindow.focus(); } catch { /* ignore */ } });
    stage.replaceChildren(frame);
  };

  load();
  document.getElementById('reload').addEventListener('click', load);
  document.getElementById('fullscreen').addEventListener('click', () => {
    if (document.fullscreenElement) document.exitFullscreen();
    else stage.requestFullscreen?.();
  });
}

async function canvasSize(game) {
  try {
    const s = await (await fetch(`games/${game.id}/play/cover.json`)).json();
    return s.width > 0 && s.height > 0 ? s : null;
  } catch {
    return null;
  }
}

async function main() {
  const data = await loadData();
  const id = new URLSearchParams(location.search).get('id');
  const game = data.games.find((g) => g.id === id) || data.games[data.games.length - 1];
  currentGame = game;
  if (!game) throw new Error('没有找到这个游戏');

  const a = analyse(game);
  document.title = `${shortTitle(game.title)} · PlayForge`;
  document.getElementById('game-title').textContent = shortTitle(game.title);
  document.getElementById('game-meta').textContent = [
    `用时 ${duration(a.totalMs)}`,
    a.blockers.length ? `审查中改掉 ${a.blockers.length} 个问题` : '审查一次通过',
    `试玩 ${a.checks.filter((c) => c.passed).length}/${a.checks.length} 项通过`,
  ].join(' · ');
  document.getElementById('game-prompt').textContent = game.prompt;
  mountGame(game, await canvasSize(game));
  const g = document.getElementById('guard');
  const baseline = game.baseline ? data.baselines?.[game.baseline] : null;
  g.replaceChildren(...(baseline ? compareSection(game, baseline) : guard(game)));
  document.getElementById('arch-link').href = archUrl(game);
  g.hidden = false;

  document.getElementById('story-sub').textContent = `从一句话到能玩，一共 ${duration(a.totalMs)}。`;
  document.getElementById('feed').replaceChildren(...story(game));
  setupReplay(game, () => story(game));
}

main().catch((e) => {
  document.querySelector('.game-layout').replaceChildren(el('p', { class: 'muted' }, `加载失败：${e.message}`), el('a', { href: './' }, '返回游戏广场'));
});
