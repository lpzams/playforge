// Exports playable games and their generation history from a running PlayForge backend into the static
// showcase site (showcase/site), ready for GitHub Pages.
//
// Usage (backend running on 8090, any profile):  node showcase/export.mjs [--api http://localhost:8090] [projectId ...]
//        or, to add/refresh a single game and keep all the others:  node showcase/export.mjs [--api ...] --add <projectId>
//        with its single-agent control run (same request, pipeline SINGLE):  ... --add <projectId> --baseline <controlId>
//
// For every project with a playtested build (or only the listed projects: the curated showcase):
//   site/games/<id>/play/   ← previews/<id>/  (the built game)
//   site/data/games.json    ← project, runs, steps and the full event log of every run
// A baseline is exported the same way into site/games/<controlId>/play/, but its data goes into games.json's
// `baselines` object (not the games list) and the game's entry records `baseline: <controlId>`. A full export
// leaves single-agent control projects out of the list.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { mergeExport } from './games.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const repo = path.resolve(here, '..');
const site = path.join(here, 'site');
const option = (name) => (process.argv.includes(name) ? process.argv[process.argv.indexOf(name) + 1] : undefined);
const api = option('--api') ?? 'http://localhost:8090';
const added = option('--add');
if (process.argv.includes('--add') && !added) throw new Error('--add needs a project id');
const baselineId = option('--baseline');
if (process.argv.includes('--baseline') && (!baselineId || !added)) throw new Error('--baseline needs a project id and --add <projectId>');
if (baselineId && baselineId === added) throw new Error('a game cannot be its own baseline');
const picked = added ? [added]
  : process.argv.slice(2).filter((a, i, all) => !a.startsWith('--') && all[i - 1] !== '--api');
const gamesJson = path.join(site, 'data', 'games.json');

async function getJson(url) {
  const res = await fetch(api + url);
  if (!res.ok) throw new Error(`${url} -> HTTP ${res.status}`);
  return res.json();
}

/**
 * Reads a finished run's SSE stream: the server replays the whole history (which can go on after RUN_FINISHED, e.g.
 * an audit added later), then sends a closing "end" message.
 */
async function runEvents(runId) {
  const res = await fetch(`${api}/api/runs/${runId}/events`, { headers: { Accept: 'text/event-stream' } });
  if (!res.ok) throw new Error(`events of run ${runId} -> HTTP ${res.status}`);
  const events = [];
  const decoder = new TextDecoder();
  let buffer = '';
  let name = '';
  for await (const chunk of res.body) {
    buffer += decoder.decode(chunk, { stream: true });
    let idx;
    while ((idx = buffer.indexOf('\n')) >= 0) {
      const line = buffer.slice(0, idx).replace(/\r$/, '');
      buffer = buffer.slice(idx + 1);
      if (line === '') { name = ''; continue; }
      if (line.startsWith('event:')) {
        name = line.slice(6).trim();
        if (name === 'end') return events; // leaving the loop cancels the stream
        continue;
      }
      if (!line.startsWith('data:')) continue;
      const e = JSON.parse(line.slice(5));
      events.push({ seq: e.seq, ts: e.ts, type: e.type, source: e.source, payload: e.payload });
    }
  }
  return events;
}

/** Copies a project's build into site/games/<id>/play/ and returns its games.json entry (with every run's events). */
async function exportProject(p) {
  const runs = [];
  for (const r of p.runs) {
    if (r.status === 'QUEUED' || r.status === 'RUNNING') continue;
    runs.push({ ...r, events: await runEvents(r.id) });
  }
  const play = path.join(site, 'games', p.id, 'play');
  fs.cpSync(path.join(repo, 'previews', p.id), play, { recursive: true });
  // Cover: a mid-game screenshot from the AI player's round beats the harness's first frame (usually a start screen).
  const shotDir = path.join(play, 'playtest');
  if (fs.existsSync(shotDir)) {
    const shots = fs.readdirSync(shotDir).filter((f) => f.endsWith('.png')).sort();
    // Same rule as play.mjs: not the automatic start/end shots, nothing about game over or restarting.
    const midGame = shots.find((f) => !/-(start|end)\.png$/.test(f) && !/over|restart/i.test(f));
    if (midGame) fs.copyFileSync(path.join(shotDir, midGame), path.join(play, 'cover.png'));
  }
  // Load the hi-DPI shim (site/hidpi.js) before the game so its small canvas renders sharply when scaled up.
  const html = path.join(play, 'index.html');
  fs.writeFileSync(html, fs.readFileSync(html, 'utf8').replace(/(\s*)(<script type="module")/,
    '$1<script defer src="../../../hidpi.js?v=__BUILD__"></script>$1$2'));
  const entry = { id: p.id, title: p.title, prompt: p.prompt, createdAt: p.createdAt, runs };
  if (p.pipeline) entry.pipeline = p.pipeline;
  console.log(`exported ${p.id}  ${p.title}  (${runs.length} run(s), ${runs.reduce((n, r) => n + r.events.length, 0)} events)`);
  return entry;
}

const playable = (await getJson('/api/projects')).filter((p) => p.previewAvailable);
let projects = playable;
if (picked.length) {
  const missing = picked.filter((id) => !projects.some((p) => p.id === id));
  if (missing.length) throw new Error(`no playable project with id ${missing.join(', ')}`);
  projects = picked.map((id) => projects.find((p) => p.id === id));
} else {
  // Single-agent control runs are only shown next to the game they are the baseline of.
  projects = projects.filter((p) => p.pipeline !== 'SINGLE');
}
const baselineProject = baselineId ? playable.find((p) => p.id === baselineId) : null;
if (baselineId && !baselineProject) throw new Error(`no playable project with id ${baselineId}`);

// --add only replaces that game's (and its baseline's) directory; a full export rebuilds them all.
if (added) {
  for (const id of [added, baselineId].filter(Boolean)) fs.rmSync(path.join(site, 'games', id), { recursive: true, force: true });
} else {
  fs.rmSync(path.join(site, 'games'), { recursive: true, force: true });
}
fs.mkdirSync(path.join(site, 'data'), { recursive: true });

const games = [];
for (const p of projects.sort((a, b) => a.createdAt.localeCompare(b.createdAt))) games.push(await exportProject(p));

let data = { games };
if (added) {
  const existing = fs.existsSync(gamesJson) ? JSON.parse(fs.readFileSync(gamesJson, 'utf8')) : {};
  data = mergeExport(existing, games[0], baselineProject ? await exportProject(baselineProject) : undefined);
}
fs.writeFileSync(gamesJson, JSON.stringify({ exportedAt: new Date().toISOString(), ...data }, null, 1));
console.log(`wrote ${data.games.length} game(s)${data.baselines ? ` and ${Object.keys(data.baselines).length} baseline(s)` : ''} to ${path.relative(repo, site)}`);
