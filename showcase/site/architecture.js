// Architecture page (architecture.html?id=...): an inline-SVG diagram of PlayForge's layers, then this game's real
// timeline from its events (Compare.timeline). Hovering or tapping a row lights up the parts that step used.
// Helpers come from common.js; all text from the data is set with textContent only.

const SVG_NS = 'http://www.w3.org/2000/svg';

/** The diagram's parts: colour key, title and small print (`tall` overrides for the phone layout). */
const PARTS = {
  planner: { c: 'planner', title: '编排状态机 RunPlanner', sub: ['每一步落库 · 断点续跑 · 取消与重试'] },
  engine: { c: 'frame', title: '引擎抽象层 AgentEngine', frame: true },
  'eng-claude': { c: 'claude', title: 'Claude 写代码', tall: ['Claude', '写代码'] },
  'eng-codex': { c: 'codex', title: 'Codex 只读审查', tall: ['Codex', '只读审查'] },
  'eng-play': { c: 'claude', title: 'Claude 试玩与评分', tall: ['Claude', '试玩与评分'] },
  review: { c: 'codex', title: '审查循环', sub: ['阻塞级必须修 · 最多 3 轮'] },
  playtest: { c: 'frame', title: '试玩', frame: true },
  probe: { c: 'play', title: '探针硬性检查', sub: ['固定脚本，不花模型额度'], tallSub: ['不花模型额度'] },
  aiplayer: { c: 'play', title: 'AI 试玩员', sub: ['写脚本，平台执行断言'] },
  sandbox: { c: 'sandbox', title: 'Docker 沙箱池', sub: ['预热容器 · 凭证只读 · 资源限制'] },
  egress: { c: 'egress', title: '出口网关', sub: ['只放行白名单域名'] },
  internet: { c: 'outside', title: '外网 / 模型 API', sub: ['其余外联一律拒绝'], outside: true },
  events: { c: 'events', title: '事件流 / 回放', sub: ['SSE 实时推送', '全部事件落库', '作品展回放的数据源'], tallSub: ['SSE 推送 · 回放'] },
  git: { c: 'git', title: 'Git 提交', sub: ['导出可以玩的预览'] },
};

/** [x, y, w, h] of every part, and the connectors, for a wide screen and for a phone. */
const LAYOUTS = {
  wide: {
    w: 960, h: 480,
    box: {
      planner: [20, 20, 700, 84], events: [740, 20, 200, 214],
      engine: [20, 124, 700, 110], 'eng-claude': [36, 160, 213, 60], 'eng-codex': [263, 160, 213, 60], 'eng-play': [491, 160, 213, 60],
      review: [20, 254, 290, 100], playtest: [330, 254, 390, 100], probe: [346, 286, 179, 56], aiplayer: [533, 286, 171, 56],
      git: [740, 254, 200, 100],
      sandbox: [20, 374, 460, 86], egress: [500, 374, 220, 86], internet: [740, 374, 200, 86],
    },
    edges: [['planner', 'engine'], ['planner', 'events'], ['engine', 'review'], ['engine', 'playtest'], ['review', 'sandbox'],
      ['playtest', 'sandbox'], ['sandbox', 'egress'], ['egress', 'internet'], ['events', 'git']],
  },
  tall: {
    w: 400, h: 768,
    box: {
      planner: [12, 12, 376, 84],
      engine: [12, 112, 376, 128], 'eng-claude': [24, 146, 112, 80], 'eng-codex': [144, 146, 112, 80], 'eng-play': [264, 146, 112, 80],
      review: [12, 256, 376, 76],
      playtest: [12, 348, 376, 124], probe: [24, 382, 170, 78], aiplayer: [206, 382, 170, 78],
      sandbox: [12, 488, 376, 76], egress: [12, 580, 182, 76], internet: [206, 580, 182, 76],
      events: [12, 672, 182, 84], git: [206, 672, 182, 84],
    },
    edges: [['planner', 'engine'], ['engine', 'review'], ['review', 'playtest'], ['playtest', 'sandbox'], ['sandbox', 'egress'], ['egress', 'internet']],
  },
};

function svg(tag, attrs = {}, text) {
  const n = document.createElementNS(SVG_NS, tag);
  for (const [k, v] of Object.entries(attrs)) n.setAttribute(k, v);
  if (text != null) n.textContent = text;
  return n;
}

/** A straight connector between two boxes that face each other (vertically or side by side). */
function connector([ax, ay, aw, ah], [bx, by, bw, bh]) {
  const lo = Math.max(ax, bx);
  const hi = Math.min(ax + aw, bx + bw);
  if (hi > lo) {
    const x = (lo + hi) / 2;
    const [y1, y2] = ay < by ? [ay + ah, by] : [by + bh, ay];
    return svg('line', { x1: x, y1, x2: x, y2, class: 'edge' });
  }
  const top = Math.max(ay, by);
  const bottom = Math.min(ay + ah, by + bh);
  const y = (top + bottom) / 2;
  const [x1, x2] = ax < bx ? [ax + aw, bx] : [bx + bw, ax];
  return svg('line', { x1, y1: y, x2, y2: y, class: 'edge' });
}

function diagram(kind) {
  const L = LAYOUTS[kind];
  const root = svg('svg', { viewBox: `0 0 ${L.w} ${L.h}`, class: `arch-svg ${kind}`, role: 'img',
    'aria-label': 'PlayForge 架构图：编排状态机调度引擎抽象层（Claude 写、Codex 审、Claude 试玩与评分），经审查循环和试玩（探针硬性检查、AI 试玩员），全部跑在 Docker 沙箱池里，只能经出口网关访问白名单域名；每一步写进事件流，供实时推送和回放。' });
  const edges = svg('g', { class: 'edges' });
  for (const [a, b] of L.edges) edges.append(connector(L.box[a], L.box[b]));
  root.append(edges);
  // Frames first, so their children are drawn on top.
  const ids = Object.keys(L.box).sort((a, b) => Number(!!PARTS[b].frame) - Number(!!PARTS[a].frame));
  for (const id of ids) {
    const p = PARTS[id];
    const [x, y, w, h] = L.box[id];
    const g = svg('g', { class: `part c-${p.c}${p.frame ? ' frame' : ''}${p.outside ? ' outside' : ''}`, 'data-part': id });
    g.append(svg('rect', { x, y, width: w, height: h, rx: p.frame ? 18 : 14 }));
    if (p.frame) {
      g.append(svg('text', { x: x + 16, y: y + 23, class: 'frame-title' }, p.title));
    } else {
      const titles = kind === 'tall' && p.tall ? p.tall : [p.title];
      const subs = (kind === 'tall' && p.tallSub) || (kind === 'tall' && p.tall ? [] : p.sub || []);
      const lines = [...titles.map((t) => ['t', t]), ...subs.map((t) => ['s', t])];
      const lh = (k) => (k === 't' ? 21 : 18);
      const total = lines.reduce((n, [k]) => n + lh(k), 0);
      let cy = y + (h - total) / 2;
      for (const [k, t] of lines) {
        cy += lh(k);
        g.append(svg('text', { x: x + w / 2, y: cy - (k === 't' ? 5 : 4), class: k === 't' ? 'part-title' : 'part-sub', 'text-anchor': 'middle' }, t));
      }
    }
    root.append(g);
  }
  return root;
}

const LAYER_NAMES = { write: '写代码', review: '交叉审查', fix: '修复循环', playtest: '试玩', commit: '提交', egress: '出口网关', events: '事件流', planner: '状态机' };
const partName = (id) => PARTS[id].title;

let pinned = null;
function focusParts(parts) {
  for (const s of document.querySelectorAll('.arch-svg')) {
    s.classList.toggle('focus', !!parts);
    for (const g of s.querySelectorAll('[data-part]')) g.classList.toggle('on', !!parts && parts.includes(g.dataset.part));
  }
}

function timelineRow(row) {
  const li = el('li', { class: `tl-row l-${row.layer}${row.bad ? ' bad' : ''}`, tabindex: '0' },
    el('span', { class: 'tl-tag' }, LAYER_NAMES[row.layer] || row.layer),
    el('div', { class: 'tl-body' },
      el('p', { class: 'tl-text' }, row.text),
      el('p', { class: 'tl-parts' }, `涉及：${row.parts.filter((p) => !PARTS[p].frame).map(partName).join(' · ')}`)));
  const show = () => focusParts(row.parts);
  const hide = () => focusParts(pinned ? pinned.parts : null);
  li.addEventListener('mouseenter', show);
  li.addEventListener('mouseleave', hide);
  li.addEventListener('focus', show);
  li.addEventListener('blur', hide);
  li.addEventListener('click', () => {
    const same = pinned && pinned.li === li;
    document.querySelectorAll('.tl-row.on').forEach((r) => r.classList.remove('on'));
    pinned = same ? null : { li, parts: row.parts };
    if (pinned) li.classList.add('on');
    focusParts(pinned ? pinned.parts : null);
  });
  return li;
}

function timeline(game, isBaseline) {
  const out = [];
  game.runs.forEach((run, i) => {
    const label = isBaseline ? '单 Agent 对照组' : i ? `第 ${i + 1} 版 · 修改需求` : '第 1 版 · 一句话需求';
    const cost = StoryLines.costLine(StoryLines.runCost(run.events));
    out.push(el('div', { class: 'run-head' },
      el('h3', {}, label),
      el('p', { class: 'run-req' }, run.instruction || game.prompt),
      cost ? el('p', { class: 'cost' }, cost) : null));
    out.push(el('ol', { class: 'tl' }, ...Compare.timeline(run, i).map(timelineRow)));
  });
  return out;
}

function mountDiagram() {
  const fig = document.getElementById('figure');
  const phone = matchMedia('(max-width: 760px)');
  const draw = () => {
    fig.replaceChildren(diagram(phone.matches ? 'tall' : 'wide'));
    focusParts(pinned ? pinned.parts : null);
  };
  draw();
  phone.addEventListener('change', draw);
}

async function main() {
  const data = await loadData();
  const id = new URLSearchParams(location.search).get('id');
  const baselines = data.baselines || {};
  let game = data.games.find((g) => g.id === id);
  const isBaseline = !game && !!baselines[id];
  if (!game) game = baselines[id] || data.games[data.games.length - 1];
  if (!game) throw new Error('没有找到这个游戏');

  document.title = `它是怎么做到的 · ${shortTitle(game.title)} · PlayForge`;
  if (!isBaseline) document.getElementById('back').href = gameUrl(game);
  document.getElementById('arch-sub').textContent = isBaseline
    ? `${shortTitle(game.title)}（单 Agent 对照组）：只有写代码和只记录的试玩，没有修复循环${Compare.metrics(game.runs[0]).audit ? '；交付的代码用 Codex 审计一遍，只报告不修复' : '，也没有审查'}。`
    : `${shortTitle(game.title)}：从一句话到能玩，每一层做了什么。`;
  document.getElementById('arch-prompt').textContent = game.prompt;

  const baseline = !isBaseline && game.baseline ? baselines[game.baseline] : null;
  if (baseline) {
    const box = document.getElementById('arch-baseline');
    box.replaceChildren(
      el('div', { class: 'arch-baseline-title' }, Compare.metrics(baseline.runs[0]).audit ? '对照实验 · 两边用同一个 Codex 审查标准' : '对照实验'),
      el('p', {}, Compare.summary(baseline.runs[0], game.runs[0])),
      el('a', { href: `${gameUrl(game)}#guard` }, '看两边并排对照'));
    box.hidden = false;
  }

  mountDiagram();
  document.getElementById('timeline').replaceChildren(...timeline(game, isBaseline));
}

main().catch((e) => {
  document.querySelector('.arch-layout').replaceChildren(el('p', { class: 'muted' }, `加载失败：${e.message}`), el('a', { href: './' }, '返回游戏广场'));
});
