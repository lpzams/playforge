// Runs the evaluation set against a running PlayForge backend and writes a report.
//
//   node eval/run.mjs --label baseline                 # all prompts, 2 at a time
//   node eval/run.mjs --label quick --only snake-1,jump-1
//   node eval/run.mjs --label baseline --report-only   # recompute the report from saved results
//
// Resumable: each prompt's result is saved under eval/results/<label>/<id>.json as soon as it is known; a rerun
// skips finished prompts and keeps waiting on runs that were still going.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { summarizeRun, aggregate, renderMarkdown } from './metrics.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const args = Object.fromEntries(process.argv.slice(2).map((a, i, all) =>
  a.startsWith('--') ? [a.slice(2), all[i + 1] && !all[i + 1].startsWith('--') ? all[i + 1] : true] : null).filter(Boolean));
const base = String(args.base ?? 'http://localhost:8090').replace(/\/$/, '');
const label = String(args.label ?? 'run');
const concurrency = Number(args.concurrency ?? 2);
const outDir = path.join(here, 'results', label);
const TERMINAL = new Set(['SUCCEEDED', 'FAILED', 'CANCELLED']);
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const prompts = JSON.parse(fs.readFileSync(path.join(here, 'prompts.json'), 'utf8'))
  .filter((p) => !args.only || String(args.only).split(',').includes(p.id));
fs.mkdirSync(outDir, { recursive: true });
const file = (id) => path.join(outDir, `${id}.json`);
const load = (id) => (fs.existsSync(file(id)) ? JSON.parse(fs.readFileSync(file(id), 'utf8')) : null);
const save = (id, data) => fs.writeFileSync(file(id), JSON.stringify(data, null, 2));

async function api(method, url, body) {
  const res = await fetch(base + url, {
    method, headers: body ? { 'Content-Type': 'application/json; charset=utf-8' } : {}, body: body ? JSON.stringify(body) : undefined,
  });
  if (!res.ok) throw new Error(`${method} ${url} → ${res.status} ${await res.text()}`);
  return res.json();
}

/** The run's whole event log, replayed by the SSE endpoint; stops at RUN_FINISHED. */
async function events(runId) {
  const ctrl = new AbortController();
  const timer = setTimeout(() => ctrl.abort(), 60_000);
  const out = [];
  try {
    const res = await fetch(`${base}/api/runs/${runId}/events`, { signal: ctrl.signal });
    const decoder = new TextDecoder();
    let buf = '';
    for await (const chunk of res.body) {
      buf += decoder.decode(chunk, { stream: true });
      let i;
      while ((i = buf.indexOf('\n\n')) >= 0) {
        const block = buf.slice(0, i);
        buf = buf.slice(i + 2);
        const data = block.split('\n').filter((l) => l.startsWith('data:')).map((l) => l.slice(5)).join('\n');
        if (!data) continue;
        const e = JSON.parse(data);
        out.push(e);
        if (e.type === 'RUN_FINISHED') { ctrl.abort(); return out; }
      }
    }
  } catch (e) {
    if (e.name !== 'AbortError') throw e;
  } finally {
    clearTimeout(timer);
  }
  return out;
}

async function evaluate(p) {
  let saved = load(p.id);
  if (saved?.run && TERMINAL.has(saved.run.status)) return log(p.id, `已完成（${saved.run.status}），跳过`);
  if (!saved?.runId) {
    const created = await api('POST', '/api/projects', { prompt: p.prompt });
    saved = { meta: p, projectId: created.projectId, runId: created.runId, startedAt: new Date().toISOString() };
    save(p.id, saved);
    log(p.id, `开始：项目 ${created.projectId}，第 ${created.runId} 次运行`);
  }
  let last = '';
  while (true) {
    const project = await api('GET', `/api/projects/${saved.projectId}`).catch(() => null);
    const run = project?.runs?.find((r) => r.id === saved.runId);
    if (run) {
      const now = `${run.status} ${run.steps.map((s) => s.type[0] + (s.status === 'DONE' ? '' : '…')).join('')}`;
      if (now !== last) { log(p.id, now); last = now; }
      if (TERMINAL.has(run.status)) {
        saved.run = run;
        saved.events = await events(saved.runId);
        save(p.id, saved);
        return;
      }
    }
    await sleep(10_000);
  }
}

function log(id, msg) {
  console.log(`${new Date().toLocaleTimeString()} [${id}] ${msg}`);
}

function report() {
  const summaries = prompts.map((p) => load(p.id)).filter((d) => d?.run && TERMINAL.has(d.run.status))
    .map((d) => summarizeRun(d.meta, d.run, d.events ?? []));
  const agg = aggregate(summaries);
  const date = new Date().toISOString().slice(0, 10);
  fs.writeFileSync(path.join(outDir, 'summary.json'), JSON.stringify({ date, label, aggregate: agg, runs: summaries }, null, 2));
  fs.writeFileSync(path.join(outDir, 'report.md'), renderMarkdown(agg, { date, label }, summaries));
  console.log(`\n${summaries.length}/${prompts.length} 条有结果，成功率 ${Math.round(agg.successRate * 100)}%。报告：${path.join(outDir, 'report.md')}`);
}

if (!args['report-only']) {
  const queue = [...prompts];
  await Promise.all(Array.from({ length: Math.max(1, concurrency) }, async () => {
    while (queue.length) {
      const p = queue.shift();
      try {
        await evaluate(p);
      } catch (e) {
        log(p.id, `出错：${e.message}（重新运行本脚本会从这里继续）`);
      }
    }
  }));
}
report();
