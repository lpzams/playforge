// PlayForge playtest harness (v1): hard checks driven by the probe protocol.
// Usage: node /opt/playtest/run.mjs --dist <built game dir>
// Prints exactly one report as the LAST stdout line:
//   {"playtest":1,"passed":bool,"failures":[...],"checks":[{"name","passed","detail"}],"durationMs":n}
// Checks: load, probe, no_errors, not_blank, action:<name> (per action), restart, scene:<name> (per declared scene).
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { chromium } from 'playwright';
import { PNG } from 'pngjs';
import { hiResShot } from './hires.mjs';

const TOTAL_MS = 90_000;
const PROBE_MS = 10_000;
const STEP_MS = 5_000;
const HOLD_MS = 400;
const BLANK_STDDEV = 2;
const SAMPLE_MS = 100;
/** Screenshot budget: a WebGL game renders in software in the playtest browser and may take seconds per frame. */
const SHOT_MS = 20_000;
/** Declared scenes checked (each enters, runs this long, and must still be playing). */
const MAX_SCENES = 6;
const SCENE_MS = 1_500;
/** Longest wait for the player to stop gliding before an action's baseline (see settlePlayers). */
const SETTLE_MS = 1_500;
const LIFECYCLE_ACTIONS = /^(start|restart|reset|retry|pause|resume|unpause|menu|begin|play[\s_-]?again)$/i;
const MOUNT = '/game/';
// Same isolation the backend's /preview endpoint applies (PreviewController.PREVIEW_CSP), so that
// "passes the playtest" implies "works in the preview" (e.g. localStorage throws in both).
const PREVIEW_HEADERS = {
  'Content-Security-Policy': 'sandbox allow-scripts allow-pointer-lock',
  'Access-Control-Allow-Origin': '*',
  'X-Content-Type-Options': 'nosniff',
};

const started = Date.now();
const checks = [];
const errors = [];
const badResponses = [];
let reported = false;

function check(name, passed, detail = '') {
  checks.push({ name, passed: !!passed, detail: String(detail).slice(0, 1000) });
}

function report(extraFailure) {
  if (reported) return;
  reported = true;
  const failures = checks.filter((c) => !c.passed).map((c) => `${c.name}: ${c.detail}`);
  if (extraFailure) failures.push(extraFailure);
  process.stdout.write('\n' + JSON.stringify({
    playtest: 1,
    passed: failures.length === 0 && checks.length > 0,
    failures,
    checks,
    durationMs: Date.now() - started,
  }) + '\n');
}

function withTimeout(promise, ms, label) {
  let timer;
  return Promise.race([
    promise,
    new Promise((_, reject) => { timer = setTimeout(() => reject(new Error(`${label} timed out (page unresponsive?)`)), ms); }),
  ]).finally(() => clearTimeout(timer));
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function argValue(name) {
  const i = process.argv.indexOf(name);
  return i >= 0 ? process.argv[i + 1] : undefined;
}

const TYPES = {
  '.html': 'text/html; charset=utf-8', '.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css',
  '.json': 'application/json', '.png': 'image/png', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg', '.gif': 'image/gif',
  '.svg': 'image/svg+xml', '.webp': 'image/webp', '.mp3': 'audio/mpeg', '.ogg': 'audio/ogg', '.wav': 'audio/wav',
  '.wasm': 'application/wasm', '.woff2': 'font/woff2', '.ttf': 'font/ttf',
};

/** Serves only files inside dist, mounted under /game/. Everything else is 404. */
function serve(dist) {
  const root = path.resolve(dist);
  const server = http.createServer((req, res) => {
    const url = new URL(req.url, 'http://x');
    let rel = decodeURIComponent(url.pathname);
    if (!rel.startsWith(MOUNT)) { res.writeHead(404).end(); return; }
    rel = rel.slice(MOUNT.length) || 'index.html';
    if (rel.endsWith('/')) rel += 'index.html';
    const file = path.resolve(root, rel);
    if (!file.startsWith(root + path.sep) || !fs.existsSync(file) || !fs.statSync(file).isFile()) {
      res.writeHead(404).end();
      return;
    }
    res.writeHead(200, { 'Content-Type': TYPES[path.extname(file).toLowerCase()] || 'application/octet-stream', ...PREVIEW_HEADERS });
    fs.createReadStream(file).pipe(res);
  });
  return new Promise((resolve) => server.listen(0, '127.0.0.1', () => resolve(server)));
}

function grayStddev(pngBuffer) {
  const png = PNG.sync.read(pngBuffer);
  const n = png.width * png.height;
  let sum = 0;
  let sumSq = 0;
  for (let i = 0; i < png.data.length; i += 4) {
    const g = 0.299 * png.data[i] + 0.587 * png.data[i + 1] + 0.114 * png.data[i + 2];
    sum += g;
    sumSq += g * g;
  }
  const mean = sum / n;
  return Math.sqrt(Math.max(0, sumSq / n - mean * mean));
}

function entitiesOf(state, playersOnly) {
  const all = state && Array.isArray(state.entities) ? state.entities.filter(Boolean) : [];
  return playersOnly ? all.filter((e) => e.type === 'player') : all;
}

/**
 * Ids of entities that appeared, disappeared or moved between two states. Score is ignored: time-based scores
 * change with or without input.
 */
function changedIds(a, b, playersOnly) {
  const before = new Map(entitiesOf(a, playersOnly).map((e) => [String(e.id), e]));
  const after = new Map(entitiesOf(b, playersOnly).map((e) => [String(e.id), e]));
  const ids = new Set();
  for (const [id, e] of after) {
    const p = before.get(id);
    if (!p || Math.abs((p.x ?? 0) - (e.x ?? 0)) > 0.5 || Math.abs((p.y ?? 0) - (e.y ?? 0)) > 0.5) ids.add(id);
  }
  for (const id of before.keys()) if (!after.has(id)) ids.add(id);
  return ids;
}

/**
 * What changed during a window, relative to its first state: union of changed entity ids over all samples,
 * plus whether the status changed at any point. Sampling (not just before/after) catches short actions
 * such as a jump that has landed by the time the key is released.
 */
function changesOver(first, samples, playersOnly) {
  const ids = new Set();
  let status = false;
  for (const s of samples) {
    for (const id of changedIds(first, s, playersOnly)) ids.add(id);
    if (s && first && s.status !== first.status) status = true;
  }
  return { ids, status };
}

/** Types of the entities (any type, players or not) that appear during a window: ids absent from its first state. */
function spawnedTypes(first, samples) {
  const known = new Set(entitiesOf(first, false).map((e) => String(e.id)));
  const types = new Set();
  for (const s of samples) for (const e of entitiesOf(s, false)) if (!known.has(String(e.id))) types.add(String(e.type));
  return types;
}

/** Sample-to-sample moves of one entity across a series of states. */
function stepsOf(states, id) {
  const pos = states.map((s) => entitiesOf(s, false).find((e) => String(e.id) === id)).filter(Boolean);
  const out = [];
  for (let i = 1; i < pos.length; i++) out.push({ x: (pos[i].x ?? 0) - (pos[i - 1].x ?? 0), y: (pos[i].y ?? 0) - (pos[i - 1].y ?? 0) });
  return out;
}

/**
 * Typical direction of movement: the mean of the non-zero steps, ignoring jumps (wrapping around the screen,
 * respawning) that are much longer than the typical step. Grid games (snake) move every tick, so many samples see
 * no move at all: only the steps that moved count. With `recent`, only the last two moves (the direction after a
 * turn). Null when the entity barely moved.
 */
function direction(states, id, recent = false) {
  const MOVING = 0.5;
  let moves = stepsOf(states, id).filter((s) => Math.hypot(s.x, s.y) >= MOVING);
  if (moves.length < 2) return null;
  const sizes = moves.map((s) => Math.hypot(s.x, s.y)).sort((p, q) => p - q);
  const typical = sizes[sizes.length >> 1];
  moves = moves.filter((s) => Math.hypot(s.x, s.y) <= typical * 3);
  if (recent) moves = moves.slice(-2);
  if (!moves.length) return null;
  const x = moves.reduce((n, s) => n + s.x, 0) / moves.length;
  const y = moves.reduce((n, s) => n + s.y, 0) / moves.length;
  return Math.hypot(x, y) < MOVING ? null : { x, y };
}

/** Ids whose direction of movement turned by more than 45 degrees from one window to the next. */
function turnedIds(before, after, playersOnly) {
  const out = [];
  for (const e of entitiesOf(after[0], playersOnly)) {
    const id = String(e.id);
    const b = direction(before, id);
    const k = direction(after, id, true);
    if (!b || !k) continue;
    const cos = (b.x * k.x + b.y * k.y) / (Math.hypot(b.x, b.y) * Math.hypot(k.x, k.y));
    if (cos < Math.cos(Math.PI / 4)) out.push(id);
  }
  return out;
}

async function main() {
  const dist = argValue('--dist');
  if (!dist || !fs.existsSync(path.join(dist, 'index.html'))) {
    check('load', false, `no index.html in ${dist}`);
    return;
  }
  const server = await serve(dist);
  const origin = `http://127.0.0.1:${server.address().port}`;
  const browser = await chromium.launch({ args: ['--no-sandbox'] });
  try {
    const page = await browser.newPage({ viewport: { width: 800, height: 600 } });
    page.on('pageerror', (e) => errors.push(e.message));
    page.on('console', (m) => { if (m.type() === 'error') errors.push(m.text()); });
    page.on('response', (r) => { if (r.status() >= 400) badResponses.push(`${r.status()} ${r.url()}`); });
    page.on('requestfailed', (r) => badResponses.push(`failed ${r.url()}`));
    page.on('dialog', (d) => d.dismiss().catch(() => {}));
    await page.route('**/*', (route) => {
      const req = route.request();
      if (req.isNavigationRequest() && !req.url().startsWith(origin)) return route.abort();
      return route.continue();
    });

    // load
    try {
      const resp = await page.goto(origin + MOUNT, { waitUntil: 'load', timeout: 20_000 });
      await sleep(500);
      const ok = resp && resp.ok() && badResponses.length === 0;
      check('load', ok, ok ? '' : badResponses.length ? badResponses.slice(0, 5).join('; ') : `HTTP ${resp && resp.status()}`);
    } catch (e) {
      check('load', false, e.message);
    }

    // probe
    let probe = null;
    try {
      const probeStart = Date.now();
      await page.waitForFunction(() => window.__GAME_PROBE__ && window.__GAME_PROBE__.version === 1, null, { timeout: PROBE_MS });
      // 'loading' is a valid initial status (e.g. Phaser preload): wait for it to end within the same window.
      try {
        await page.waitForFunction(() => {
          try { return window.__GAME_PROBE__.getState().status !== 'loading'; } catch { return false; }
        }, null, { timeout: Math.max(1000, PROBE_MS - (Date.now() - probeStart)) });
      } catch (e) {
        if (e.name === 'TimeoutError') throw new Error(`status still 'loading' after ${PROBE_MS / 1000}s`);
        throw e;
      }
      probe = await withTimeout(page.evaluate(() => ({
        state: window.__GAME_PROBE__.getState(),
        actions: (window.__GAME_PROBE__.actions || []).map((a) => ({ name: String(a.name), keys: (a.keys || []).map(String) })),
        scenes: (window.__GAME_PROBE__.scenes || []).map((s) => String(s.name)),
      })), STEP_MS, 'reading probe');
      const okStatus = ['ready', 'playing'].includes(probe.state && probe.state.status);
      check('probe', okStatus, okStatus ? '' : `unexpected initial status: ${JSON.stringify(probe.state && probe.state.status)}`);
    } catch (e) {
      check('probe', false, e.name === 'TimeoutError' ? 'window.__GAME_PROBE__ not found within 10s' : e.message);
      probe = null;
    }

    // not_blank: measured on the largest canvas (page styling around it must not count), else the whole page
    try {
      let target = page;
      const canvases = await withTimeout(page.locator('canvas').all(), STEP_MS, 'finding canvas');
      let bestArea = 0;
      for (const c of canvases) {
        const box = await c.boundingBox({ timeout: STEP_MS }).catch(() => null);
        if (box && box.width * box.height > bestArea) { bestArea = box.width * box.height; target = c; }
      }
      // A 3D (WebGL) game renders in software here: a frame can take seconds, and so can its screenshot.
      // Shot at full quality: it doubles as the cover image.
      const shot = await hiResShot(page, () => target.screenshot({ timeout: SHOT_MS }));
      const sd = grayStddev(shot);
      check('not_blank', sd >= BLANK_STDDEV, `gray stddev ${sd.toFixed(2)}`);
      // The canvas shot doubles as the game's cover image (shipped with the build to preview and showcase).
      if (sd >= BLANK_STDDEV) {
        try {
          fs.writeFileSync(path.join(dist, 'cover.png'), shot);
          // Canvas size lets players scale the game to fill their stage instead of letterboxing it.
          const box = target === page ? null : await target.boundingBox({ timeout: STEP_MS });
          if (box) fs.writeFileSync(path.join(dist, 'cover.json'), JSON.stringify({ width: Math.round(box.width), height: Math.round(box.height) }));
        } catch { /* read-only dist: no cover */ }
      }
    } catch (e) {
      check('not_blank', false, e.message);
    }

    const getState = () => withTimeout(page.evaluate(() => window.__GAME_PROBE__.getState()), STEP_MS, 'getState');

    const sampleFor = async (ms) => {
      const out = [];
      const end = Date.now() + ms;
      while (Date.now() < end) {
        await sleep(SAMPLE_MS);
        out.push(await getState());
      }
      return out;
    };
    /**
     * Waits (up to SETTLE_MS) until no player entity has moved for two samples in a row. Only players: other things
     * may move forever on their own (that is what the baseline is for). No player entities: returns at once.
     */
    const settlePlayers = async () => {
      let prev = await getState();
      let still = 0;
      const end = Date.now() + SETTLE_MS;
      while (still < 2 && Date.now() < end) {
        await sleep(SAMPLE_MS);
        const cur = await getState();
        still = changedIds(prev, cur, true).size === 0 ? still + 1 : 0;
        prev = cur;
      }
    };

    const hold = async (keys) => {
      for (const k of keys) await withTimeout(page.keyboard.down(k), STEP_MS, `key ${k}`);
      await sleep(HOLD_MS);
      for (const k of keys) await withTimeout(page.keyboard.up(k), STEP_MS, `key ${k}`);
    };

    /**
     * Whether holding an action's keys does something beyond what happens anyway: entities appear, disappear or
     * move (that don't without input), the status changes, or an entity changes direction or starts/stops moving
     * (steering: a snake moves either way, the key only turns it).
     */
    const measure = async (action) => {
      let s = await getState();
      if (s.status === 'gameover') {
        await withTimeout(page.evaluate(() => window.__GAME_PROBE__.restart()), STEP_MS, 'restart');
        s = await getState();
      }
      if (s.status === 'ready' || s.status === 'paused') {
        await withTimeout(page.evaluate(() => window.__GAME_PROBE__.start()), STEP_MS, 'start');
        await sleep(SAMPLE_MS);
      }
      // Let the player come to rest first: with acceleration and friction it glides on after the previous key is
      // released, and a baseline that sees the end of that glide counts the player as "moving anyway" — then the
      // next key's real move (or a shot's recoil) is not news. A generated twin-stick roguelike failed this way.
      await settlePlayers();
      // Baseline: what changes over the same time WITHOUT input (falling rocks, drifting clouds...), observed in two
      // windows so that things turning on their own (a bouncing ball, a jump arcing down) are known too.
      const base0 = await getState();
      const playersOnly = entitiesOf(base0, false).some((e) => e.type === 'player');
      const baseA = await sampleFor(HOLD_MS);
      const baseB = await sampleFor(HOLD_MS);
      const baseline = changesOver(base0, [...baseA, ...baseB], playersOnly);
      const turnsAnyway = new Set(turnedIds([base0, ...baseA], baseA.concat(baseB).slice(baseA.length - 1), playersOnly));

      // With the keys held, sampled throughout so short actions (jump, shoot) are seen.
      const key0 = await getState();
      for (const k of action.keys) await withTimeout(page.keyboard.down(k), STEP_MS, `key ${k}`);
      const held = await sampleFor(HOLD_MS);
      for (const k of action.keys) await withTimeout(page.keyboard.up(k), STEP_MS, `key ${k}`);
      held.push(await getState());
      const keyed = changesOver(key0, held, playersOnly);

      const novel = [...keyed.ids].filter((id) => !baseline.ids.has(id));
      const turned = turnedIds([baseA[baseA.length - 1], ...baseB], [key0, ...held], playersOnly).filter((id) => !turnsAnyway.has(id));
      // With a player present only the player's own changes count (so drifting enemies don't pass a dead key) — but a
      // key may act by spawning something instead: a shot that fires bullets without moving the player. A kind of
      // entity that appears while the keys are held and never appeared during the baseline counts. A game that
      // spawns that kind on its own anyway (enemy shots of the same type) is not credited.
      const spawned = playersOnly
        ? [...spawnedTypes(key0, held)].filter((t) => !spawnedTypes(base0, [...baseA, ...baseB]).has(t))
        : [];
      // Ending the game is not evidence that a control works (the player may just have crashed meanwhile).
      const statusChange = keyed.status && !baseline.status && held[held.length - 1]?.status !== 'gameover';
      const ok = novel.length > 0 || turned.length > 0 || spawned.length > 0 || statusChange;
      return { ok, novel, turned, spawned, playersOnly };
    };

    // action:<name>
    const controls = probe ? probe.actions.filter((a) => !LIFECYCLE_ACTIONS.test(a.name)) : [];
    if (probe) {
      if (probe.actions.length === 0) check('action:none', false, 'probe declares no actions');
      for (const action of probe.actions) {
        const name = `action:${action.name}`;
        // Start/restart/pause are lifecycle controls, covered by start()/restart(); playing them as in-game
        // controls produced false failures that pushed the coder to change the game's design.
        if (LIFECYCLE_ACTIONS.test(action.name)) {
          check(name, true, 'lifecycle action (covered by start()/restart()), not played as a control');
          continue;
        }
        try {
          let m = await measure(action);
          let via = '';
          // A key can legitimately do nothing in the current state (snake: the direction it is already heading,
          // or the reverse). Set up a different state with another control first, then try again.
          for (const other of controls.filter((a) => a !== action).slice(0, 3)) {
            if (m.ok) break;
            await hold(other.keys);
            await sleep(SAMPLE_MS * 2); // let the effect of the other control settle before the baseline
            m = await measure(action);
            via = ` (after ${other.name})`;
          }
          const scope = m.playersOnly ? "entities of type 'player'" : 'entities';
          check(name, m.ok, m.ok
            ? `${m.novel.length ? `changed: ${m.novel.join(', ')}` : m.turned.length ? `turned: ${m.turned.join(', ')}`
              : m.spawned.length ? `spawned: ${m.spawned.join(', ')}` : 'changed: status'}${via}`
            : `pressing ${action.keys.join('+')} for ${HOLD_MS}ms changed no ${scope}, their direction or status, and spawned nothing new, beyond what changes without input`);
        } catch (e) {
          check(name, false, e.message);
        }
      }

      // restart
      try {
        await withTimeout(page.evaluate(() => window.__GAME_PROBE__.restart()), STEP_MS, 'restart');
        let ok = false;
        let last;
        for (let i = 0; i < 10 && !ok; i++) {
          await sleep(100);
          last = await getState();
          ok = ['ready', 'playing'].includes(last.status);
        }
        check('restart', ok, ok ? '' : `status after restart(): ${JSON.stringify(last && last.status)}`);
      } catch (e) {
        check('restart', false, e.message);
      }

      // scene:<name> — each declared shortcut must land in a running game (errors count toward no_errors)
      for (const scene of probe.scenes.slice(0, MAX_SCENES)) {
        const name = `scene:${scene}`;
        try {
          await withTimeout(page.evaluate((n) => window.__GAME_PROBE__.scenes.find((s) => String(s.name) === n).enter(), scene), STEP_MS, name);
          await sleep(SCENE_MS);
          const st = await getState();
          check(name, st.status === 'playing', st.status === 'playing' ? '' : `status after enter(): ${JSON.stringify(st.status)}`);
          await withTimeout(page.evaluate(() => window.__GAME_PROBE__.restart()), STEP_MS, 'restart');
        } catch (e) {
          check(name, false, e.message);
        }
      }
    }

    // no_errors (collected over the whole session)
    check('no_errors', errors.length === 0, errors.slice(0, 3).join(' | '));
  } finally {
    server.close();
    browser.close().catch(() => {});
  }
}

const deadline = setTimeout(() => {
  report(`playtest timed out after ${TOTAL_MS / 1000}s (page unresponsive?)`);
  process.exit(0);
}, TOTAL_MS);

main()
  .catch((e) => check('harness', false, e.stack || e.message))
  .finally(() => {
    clearTimeout(deadline);
    report();
    process.exit(0);
  });
