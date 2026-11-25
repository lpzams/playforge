import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import type { ProjectView, RunEvent, RunStatus, RunView } from '../api/types';
import ProjectPage from './ProjectPage.vue';
import { globalPlugins, json, runView, stubApi } from '../test-utils';

// The game frame never loads in jsdom: stand in for the capture handshake and the canvas drawing.
const capture = vi.hoisted(() => vi.fn());
vi.mock('../markup/markup', async (orig) => ({
  ...(await orig<typeof import('../markup/markup')>()),
  requestCapture: capture,
  annotate: vi.fn(async () => 'data:image/png;base64,annotated'),
}));

/** Stand-in for the browser EventSource; every instance is recorded. */
class FakeEventSource {
  static instances: FakeEventSource[] = [];
  url: string;
  closed = false;
  listeners = new Map<string, ((e: MessageEvent) => void)[]>();
  constructor(url: string) {
    this.url = url;
    FakeEventSource.instances.push(this);
  }
  addEventListener(type: string, fn: (e: MessageEvent) => void) {
    this.listeners.set(type, [...(this.listeners.get(type) ?? []), fn]);
  }
  close() { this.closed = true; }
  push(e: Partial<RunEvent> & { seq: number; type: string }) {
    const full: RunEvent = { runId: 0, ts: '2026-11-15T00:00:00Z', source: 'system', payload: {}, ...e };
    for (const fn of this.listeners.get(e.type) ?? []) fn(new MessageEvent(e.type, { data: JSON.stringify(full) }));
  }
}

const ID = 'abcdefghijkl';

function run(id: number, status: RunStatus, instruction = '躲陨石', extra: Partial<RunView> = {}): RunView {
  return runView({ id, projectId: ID, instruction, status, ...extra });
}

function project(runs: RunView[], previewAvailable = false, pipeline: ProjectView['pipeline'] = 'FULL'): ProjectView {
  return { id: ID, title: '躲陨石', prompt: '躲陨石', createdAt: '2026-11-15T00:00:00Z', previewAvailable, pipeline, runs };
}

async function mountPage() {
  const w = mount(ProjectPage, { props: { id: ID }, global: globalPlugins() });
  await flushPromises();
  return w;
}

const lastSource = () => FakeEventSource.instances[FakeEventSource.instances.length - 1];

beforeEach(() => {
  FakeEventSource.instances = [];
  vi.stubGlobal('EventSource', FakeEventSource);
});
afterEach(() => vi.unstubAllGlobals());

describe('ProjectPage', () => {
  it('subscribes to the active run and tells it as a story, raw log on demand', async () => {
    stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'RUNNING')]))]]);
    const w = await mountPage();

    expect(lastSource().url).toBe('/api/runs/5/events');
    lastSource().push({ seq: 1, type: 'STEP_STARTED', payload: { type: 'CODE', trigger: 'NONE', round: 0 } });
    lastSource().push({ seq: 2, type: 'AGENT_TEXT', source: 'claude', payload: { text: '我先写游戏循环' } });
    await flushPromises();
    expect(w.find('[data-test="story-entry"]').text()).toContain('正在写代码');
    expect(w.text()).not.toContain('我先写游戏循环');

    await w.find('[data-test="toggle-log"]').trigger('click');
    expect(w.text()).toContain('我先写游戏循环');
  });

  it('while an older version is shown, a newer running one is polled and the game reloads when it finishes', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true });
    try {
      let status: RunStatus = 'RUNNING';
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), run(6, status)], true))]]);
      const w = await mountPage();
      await w.findAll('[data-test="run"]')[0].trigger('click');
      await flushPromises();
      const before = w.find('iframe').attributes('src');

      status = 'SUCCEEDED';
      await vi.advanceTimersByTimeAsync(4500);
      await flushPromises();
      expect(w.find('iframe').attributes('src')).not.toBe(before);
      expect(w.find('[data-test="cancel"]').exists()).toBe(false);
    } finally {
      vi.useRealTimers();
    }
  });

  it('switches between versions', async () => {
    stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), run(6, 'FAILED', '加个最高分')], true))]]);
    const w = await mountPage();

    const versions = w.findAll('[data-test="run"]');
    expect(versions.map((v) => v.text())).toEqual(['第 1 版', '第 2 版（失败）']);
    expect(lastSource().url).toBe('/api/runs/6/events');
    await versions[0].trigger('click');
    await flushPromises();
    expect(lastSource().url).toBe('/api/runs/5/events');
  });

  it('follow-up is disabled while a run is active, and cancel works', async () => {
    const fetchMock = stubApi([
      ['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'RUNNING')]))],
      ['POST', /\/api\/runs\/5\/cancel$/, () => new Response(null, { status: 202 })],
    ]);
    const w = await mountPage();

    expect(w.find('[data-test="follow-up-submit"]').attributes('disabled')).toBeDefined();
    await w.find('[data-test="cancel"]').trigger('click');
    await flushPromises();
    expect(fetchMock.mock.calls.some(([url, init]) => url === '/api/runs/5/cancel' && init?.method === 'POST')).toBe(true);
  });

  it('follow-up creates a run and subscribes to it', async () => {
    let views = [project([run(5, 'SUCCEEDED')]), project([run(5, 'SUCCEEDED'), run(6, 'QUEUED', '敌人再快一点')])];
    const fetchMock = stubApi([
      ['GET', /\/api\/projects\/abcdefghijkl$/, () => json(views.length > 1 ? views.shift() : views[0])],
      ['POST', /\/api\/projects\/abcdefghijkl\/runs$/, () => json({ projectId: ID, runId: 6 }, 201)],
    ]);
    const w = await mountPage();
    expect(w.find('[data-test="cancel"]').exists()).toBe(false);

    await w.find('[data-test="follow-up"] textarea').setValue('敌人再快一点');
    await w.find('[data-test="follow-up-submit"]').trigger('click');
    await flushPromises();

    const post = fetchMock.mock.calls.find(([url, init]) => String(url).endsWith('/runs') && init?.method === 'POST')!;
    expect(JSON.parse(post[1]!.body as string)).toEqual({ instruction: '敌人再快一点' });
    expect(lastSource().url).toBe('/api/runs/6/events');
  });

  it('circle to edit: boxes on a snapshot go with the follow-up, and the story shows the marked screenshot', async () => {
    capture.mockResolvedValue({ image: 'data:image/png;base64,c25hcA==', width: 480, height: 320 });
    let views = [project([run(5, 'SUCCEEDED')], true),
      project([run(5, 'SUCCEEDED'), { ...run(6, 'QUEUED', '框 1 的分数放大'), markup: { canvas: { width: 480, height: 320 }, boxes: [] } }], true)];
    const fetchMock = stubApi([
      ['GET', /\/api\/projects\/abcdefghijkl$/, () => json(views.length > 1 ? views.shift() : views[0])],
      ['POST', /\/api\/projects\/abcdefghijkl\/runs$/, () => json({ projectId: ID, runId: 6 }, 201)],
    ]);
    const w = await mountPage();

    await w.find('[data-test="markup-start"]').trigger('click');
    await flushPromises();
    expect(w.find('[data-test="markup-hint"]').exists()).toBe(true);
    const surface = w.find('[data-test="markup-surface"]');
    (surface.element as HTMLElement).getBoundingClientRect = () => ({ left: 0, top: 0, width: 480, height: 320 }) as DOMRect;
    await surface.trigger('pointerdown', { button: 0, pointerId: 1, clientX: 48, clientY: 32 });
    await surface.trigger('pointerup', { pointerId: 1, clientX: 240, clientY: 160 });
    expect(w.find('[data-test="markup-count"]').text()).toBe('已圈 1 处');

    await w.find('[data-test="follow-up"] textarea').setValue('框 1 的分数放大');
    await w.find('[data-test="follow-up-submit"]').trigger('click');
    await flushPromises();

    const post = fetchMock.mock.calls.find(([url, init]) => String(url).endsWith('/runs') && init?.method === 'POST')!;
    const body = JSON.parse(post[1]!.body as string);
    expect(body.instruction).toBe('框 1 的分数放大');
    expect(body.markup.image).toBe('data:image/png;base64,annotated');
    expect(body.markup.canvas).toEqual({ width: 480, height: 320 });
    expect(body.markup.boxes[0].x).toBeCloseTo(0.1);
    expect(body.markup.boxes[0].w).toBeCloseTo(0.4);
    expect(w.find('[data-test="markup-layer"]').exists()).toBe(false);
    expect(w.find('[data-test="marked-shot"] img').attributes('src')).toBe('/api/runs/6/markup.png');
  });

  it('circle to edit tells the player when the game cannot be captured', async () => {
    capture.mockRejectedValue(new Error('unreadable'));
    stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED')], true))]]);
    const w = await mountPage();
    await w.find('[data-test="markup-start"]').trigger('click');
    await flushPromises();
    expect(w.text()).toContain('截取不到');
    expect(w.find('[data-test="markup-layer"]').exists()).toBe(false);
  });

  it('tags a single-agent control-group project and says its playtest only records', async () => {
    stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'RUNNING', '躲陨石', { pipeline: 'SINGLE' })], false, 'SINGLE'))]]);
    const w = await mountPage();
    expect(w.find('[data-test="single-tag"]').text()).toBe('单 Agent 对照');

    lastSource().push({ seq: 1, type: 'STEP_STARTED', payload: { type: 'PLAYTEST', trigger: 'NONE', round: 0 } });
    lastSource().push({ seq: 2, type: 'PLAYTEST_RESULT', payload: { passed: false, checks: [{ name: 'restart', passed: false }] } });
    lastSource().push({ seq: 3, type: 'STEP_FINISHED', payload: { status: 'DONE' } });
    await flushPromises();
    expect(w.find('[data-test="story-entry"]').text()).toContain('仅记录，不触发修复');
  });

  it('no control-group tag on a normal project', async () => {
    stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED')], true))]]);
    const w = await mountPage();
    expect(w.find('[data-test="single-tag"]').exists()).toBe(false);
  });

  it('shows the sandboxed preview when available', async () => {
    stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED')], true))]]);
    const w = await mountPage();

    const iframe = w.find('iframe');
    expect(iframe.attributes('src')).toMatch(/^\/preview\/abcdefghijkl\/(\?v=\d+)?$/);
    expect(iframe.attributes('sandbox')).toBe('allow-scripts allow-pointer-lock');
  });

  it('no preview yet shows a hint', async () => {
    stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'RUNNING')]))]]);
    const w = await mountPage();
    expect(w.find('iframe').exists()).toBe(false);
    expect(w.text()).toContain('试玩通过后这里会出现游戏');
  });

  it('reloads the project when the run finishes', async () => {
    let calls = 0;
    stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => {
      calls++;
      return json(calls === 1 ? project([run(5, 'RUNNING')]) : project([run(5, 'SUCCEEDED')], true));
    }]]);
    const w = await mountPage();

    lastSource().push({ seq: 1, type: 'RUN_FINISHED', payload: { status: 'SUCCEEDED' } });
    await flushPromises();

    expect(calls).toBeGreaterThanOrEqual(2);
    expect(w.find('iframe').exists()).toBe(true);
  });

  describe('going back to a version', () => {
    const restoreBtn = (w: Awaited<ReturnType<typeof mountPage>>) => w.find('[data-test="restore"]');
    const pick = async (w: Awaited<ReturnType<typeof mountPage>>, i: number) => {
      await w.findAll('[data-test="run"]')[i].trigger('click');
      await flushPromises();
    };

    it('offers the button only on a restorable version, disabled while a run is active', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () =>
        json(project([run(5, 'SUCCEEDED', '躲陨石', { restorable: true }), run(6, 'SUCCEEDED')], true))]]);
      const w = await mountPage();
      expect(restoreBtn(w).exists()).toBe(false);
      await pick(w, 0);
      expect(restoreBtn(w).text()).toBe('回到这一版');
      expect(restoreBtn(w).attributes('disabled')).toBeUndefined();

      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () =>
        json(project([run(5, 'SUCCEEDED', '躲陨石', { restorable: true }), run(6, 'RUNNING')], true))]]);
      const busy = await mountPage();
      await pick(busy, 0);
      expect(restoreBtn(busy).attributes('disabled')).toBeDefined();
    });

    it('posts the restore, selects the new version and reloads the game', async () => {
      const before = [run(5, 'SUCCEEDED', '躲陨石', { restorable: true }), run(6, 'SUCCEEDED', '加个最高分')];
      const after = [{ ...before[0] }, { ...before[1], restorable: true },
        run(7, 'SUCCEEDED', '回到第 1 版', { kind: 'RESTORE', restoredFrom: 5 })];
      let restored = false;
      const fetchMock = stubApi([
        ['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project(restored ? after : before, true))],
        ['POST', /\/api\/projects\/abcdefghijkl\/runs\/5\/restore$/, () => { restored = true; return json({ projectId: ID, runId: 7 }, 201); }],
      ]);
      const w = await mountPage();
      await pick(w, 0);
      const src = w.find('iframe').attributes('src');

      await restoreBtn(w).trigger('click');
      await flushPromises();

      expect(fetchMock.mock.calls.some(([url, init]) =>
        url === '/api/projects/abcdefghijkl/runs/5/restore' && init?.method === 'POST')).toBe(true);
      expect(lastSource().url).toBe('/api/runs/7/events');
      expect(w.find('[data-test="run"][aria-pressed="true"]').text()).toBe('第 3 版（回到第 1 版）');
      expect(w.find('iframe').attributes('src')).not.toBe(src);
    });

    it('shows why a restore was refused', async () => {
      stubApi([
        ['GET', /\/api\/projects\/abcdefghijkl$/, () =>
          json(project([run(5, 'SUCCEEDED', '躲陨石', { restorable: true }), run(6, 'SUCCEEDED')], true))],
        ['POST', /\/restore$/, () => json({ error: '正在生成新版本，完成后再回退' }, 409)],
      ]);
      const w = await mountPage();
      await pick(w, 0);
      await restoreBtn(w).trigger('click');
      await flushPromises();
      expect(w.find('[data-test="restore-error"]').text()).toBe('正在生成新版本，完成后再回退');
    });

    it('labels a restored version with the one it went back to', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), run(6, 'SUCCEEDED'),
        run(7, 'SUCCEEDED', '回到第 1 版', { kind: 'RESTORE', restoredFrom: 5 })], true))]]);
      const w = await mountPage();
      expect(w.findAll('[data-test="run"]').map((v) => v.text())).toEqual(['第 1 版', '第 2 版', '第 3 版（回到第 1 版）']);
    });

    it('explains, on an old version without an archive, why it cannot be restored; nothing on the live one', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () =>
        json(project([run(5, 'SUCCEEDED'), run(6, 'FAILED'), run(7, 'SUCCEEDED')], true))]]);
      const w = await mountPage();
      const note = () => w.find('[data-test="no-archive"]');
      expect(note().exists()).toBe(false);
      await pick(w, 1);
      expect(note().exists()).toBe(false);
      await pick(w, 0);
      expect(note().text()).toBe('这一版是回退功能上线前生成的，没有留存构建产物，不能一键回到；可以用文字描述让 AI 改回去。');
      expect(restoreBtn(w).exists()).toBe(false);
    });

    it('tells a restored version in one line', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), run(6, 'SUCCEEDED'),
        run(7, 'SUCCEEDED', '回到第 1 版', { kind: 'RESTORE', restoredFrom: 5 })], true))]]);
      const w = await mountPage();
      lastSource().push({ seq: 1, type: 'RUN_STARTED', payload: { resumed: false } });
      lastSource().push({ seq: 2, type: 'RUN_FINISHED', payload: { status: 'SUCCEEDED', commit: 'abc1234', restoredFrom: 5 } });
      await flushPromises();
      const story = w.find('[data-test="story"]');
      expect(story.find('.entry .name').text()).toBe('回到第 1 版');
      const entries = w.findAll('[data-test="story-entry"]');
      expect(entries).toHaveLength(1);
      expect(entries[0].text()).toContain('直接恢复了第 1 版的代码和游戏，没有重新生成，也没有消耗额度。');
    });
  });

  describe('download', () => {
    const openMenu = async (w: Awaited<ReturnType<typeof mountPage>>) => {
      await w.find('[data-test="download"]').trigger('click');
    };

    it('links to the zips of the selected version', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED', '躲陨石', { restorable: true }), run(6, 'SUCCEEDED')], true))]]);
      const w = await mountPage();
      expect(w.find('[data-test="download-menu"]').exists()).toBe(false);
      await openMenu(w);
      expect(w.find('[data-test="download-source"]').attributes('href')).toBe('/api/projects/abcdefghijkl/runs/6/source.zip');
      expect(w.find('[data-test="download-game"]').attributes('href')).toBe('/api/projects/abcdefghijkl/runs/6/game.zip');

      await w.findAll('[data-test="run"]')[0].trigger('click');
      await flushPromises();
      await openMenu(w);
      expect(w.find('[data-test="download-source"]').attributes('href')).toBe('/api/projects/abcdefghijkl/runs/5/source.zip');
      expect(w.find('[data-test="download-game"]').attributes('href')).toBe('/api/projects/abcdefghijkl/runs/5/game.zip');
    });

    it('greys out only the playable download for an old version without an archived build', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), run(6, 'SUCCEEDED')], true))]]);
      const w = await mountPage();
      await w.findAll('[data-test="run"]')[0].trigger('click');
      await flushPromises();
      await openMenu(w);
      expect(w.find('[data-test="download-source"]').attributes('href')).toBe('/api/projects/abcdefghijkl/runs/5/source.zip');
      const game = w.find('[data-test="download-game"]');
      expect(game.element.tagName).not.toBe('A');
      expect(game.attributes('href')).toBeUndefined();
      expect(game.attributes('aria-disabled')).toBe('true');
      expect(game.classes()).toContain('off');
      expect(w.find('[data-test="download-menu"]').text()).toContain('第 1 版没有留存构建产物');

      // the live version is always downloadable
      await w.findAll('[data-test="run"]')[1].trigger('click');
      await flushPromises();
      await openMenu(w);
      expect(w.find('[data-test="download-game"]').attributes('href')).toBe('/api/projects/abcdefghijkl/runs/6/game.zip');
    });

    it('is greyed out for a version that did not succeed', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), run(6, 'FAILED')], true))]]);
      const w = await mountPage();
      await openMenu(w);
      for (const item of [w.find('[data-test="download-source"]'), w.find('[data-test="download-game"]')]) {
        expect(item.element.tagName).not.toBe('A');
        expect(item.attributes('href')).toBeUndefined();
        expect(item.attributes('aria-disabled')).toBe('true');
      }
    });

    it('closes on Escape and on a click outside', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED')], true))]]);
      const w = await mountPage();
      await openMenu(w);
      document.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape' }));
      await flushPromises();
      expect(w.find('[data-test="download-menu"]').exists()).toBe(false);

      await openMenu(w);
      document.body.dispatchEvent(new MouseEvent('pointerdown', { bubbles: true }));
      await flushPromises();
      expect(w.find('[data-test="download-menu"]').exists()).toBe(false);
    });
  });

  describe('adding to the showcase', () => {
    const publishBtn = (w: Awaited<ReturnType<typeof mountPage>>) => w.find('[data-test="publish"]');
    const result = { added: true, slug: ID, pushHint: 'git add showcase/site\ngit commit -m "showcase: add 躲陨石"\ngit push', siteUrl: 'https://example.github.io/playforge/' };

    it('posts, then shows the push command, which can be copied, and the site link', async () => {
      const writeText = vi.fn(async () => {});
      vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText } });
      let answer: (r: Response) => void = () => {};
      const fetchMock = stubApi([
        ['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED')], true))],
        ['POST', /\/api\/projects\/abcdefghijkl\/publish$/, () => new Promise<Response>((resolve) => { answer = resolve; })],
      ]);
      const w = await mountPage();
      expect(publishBtn(w).attributes('disabled')).toBeUndefined();

      await publishBtn(w).trigger('click');
      await flushPromises();
      expect(fetchMock.mock.calls.some(([url, init]) => url === '/api/projects/abcdefghijkl/publish' && init?.method === 'POST')).toBe(true);
      expect(publishBtn(w).text()).toBe('正在导出…');
      expect(publishBtn(w).attributes('disabled')).toBeDefined();

      answer(json(result));
      await flushPromises();
      const card = w.find('[data-test="publish-result"]');
      expect(card.text()).toContain('已加入作品展目录（showcase/site）');
      // one command per line (PowerShell 5.1 has no '&&'), shown as three lines
      expect(card.findAll('[data-test="push-hint-line"]').map((l) => l.text()))
        .toEqual(['git add showcase/site', 'git commit -m "showcase: add 躲陨石"', 'git push']);
      expect(card.find('[data-test="push-hint"]').element.textContent).toBe(result.pushHint);
      expect(card.find('[data-test="site-link"]').attributes('href')).toBe(result.siteUrl);

      await card.find('[data-test="copy-hint"]').trigger('click');
      await flushPromises();
      expect(writeText).toHaveBeenCalledWith(result.pushHint);
      expect(card.find('[data-test="copy-hint"]').text()).toBe('已复制');

      await card.find('[data-test="publish-close"]').trigger('click');
      expect(w.find('[data-test="publish-result"]').exists()).toBe(false);
    });

    it('shows why the export failed', async () => {
      stubApi([
        ['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED')], true))],
        ['POST', /\/publish$/, () => json({ error: '导出脚本失败：no playable project' }, 500)],
      ]);
      const w = await mountPage();
      await publishBtn(w).trigger('click');
      await flushPromises();
      expect(w.find('[data-test="publish-error"]').text()).toBe('导出脚本失败：no playable project');
      expect(w.find('[data-test="publish-result"]').exists()).toBe(false);
      expect(publishBtn(w).text()).toBe('加入作品展');
    });

    it('is disabled while a version is generating, and when there is nothing playable', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), run(6, 'RUNNING')], true))]]);
      expect(publishBtn(await mountPage()).attributes('disabled')).toBeDefined();

      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'FAILED')]))]]);
      expect(publishBtn(await mountPage()).attributes('disabled')).toBeDefined();
    });
  });

  describe('after a failed version', () => {
    const failed = (extra: Partial<RunView> = {}) =>
      run(6, 'FAILED', '加个最高分', { error: 'playtest still failing after 2 fix attempts', ...extra });

    it('advises by the failure reason and offers retry and rephrase', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), failed()], true))]]);
      const w = await mountPage();
      expect(w.find('[data-test="retry-advice"]').text()).toBe('AI 试了几次都没修好这个问题，可以换个说法，或者在需求里说清楚操作方式。');
      expect(w.find('[data-test="retry"]').text()).toBe('重试这一版');
      expect(w.find('[data-test="rephrase"]').text()).toBe('换个说法');
    });

    it('a cancelled version gets the buttons without advice', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'CANCELLED')]))]]);
      const w = await mountPage();
      expect(w.find('[data-test="retry"]').exists()).toBe(true);
      expect(w.find('[data-test="retry-advice"]').exists()).toBe(false);
    });

    it('retry posts, then follows the new version', async () => {
      let retried = false;
      const fetchMock = stubApi([
        ['GET', /\/api\/projects\/abcdefghijkl$/, () =>
          json(project(retried ? [run(5, 'SUCCEEDED'), failed(), run(7, 'QUEUED', '加个最高分')] : [run(5, 'SUCCEEDED'), failed()], true))],
        ['POST', /\/api\/projects\/abcdefghijkl\/runs\/6\/retry$/, () => { retried = true; return json({ projectId: ID, runId: 7 }, 201); }],
      ]);
      const w = await mountPage();
      await w.find('[data-test="retry"]').trigger('click');
      await flushPromises();

      expect(fetchMock.mock.calls.some(([url, init]) =>
        url === '/api/projects/abcdefghijkl/runs/6/retry' && init?.method === 'POST')).toBe(true);
      expect(lastSource().url).toBe('/api/runs/7/events');
      expect(w.find('[data-test="run"][aria-pressed="true"]').text()).toBe('第 3 版（生成中）');
      expect(w.find('[data-test="retry"]').exists()).toBe(false);
    });

    it('shows why a retry was refused', async () => {
      stubApi([
        ['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([failed()]))],
        ['POST', /\/retry$/, () => json({ error: '正在生成新版本，完成后再重试' }, 409)],
      ]);
      const w = await mountPage();
      await w.find('[data-test="retry"]').trigger('click');
      await flushPromises();
      expect(w.find('[data-test="retry-error"]').text()).toBe('正在生成新版本，完成后再重试');
    });

    it('rephrase puts the failed request into the follow-up box and focuses it', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), failed()], true))]]);
      const w = mount(ProjectPage, { props: { id: ID }, global: globalPlugins(), attachTo: document.body });
      await flushPromises();
      await w.find('[data-test="rephrase"]').trigger('click');
      await flushPromises();
      const box = w.find('[data-test="follow-up"] textarea').element as HTMLTextAreaElement;
      expect(box.value).toBe('加个最高分');
      expect(document.activeElement).toBe(box);
      w.unmount();
    });

    it('no buttons on a succeeded version, an older failed one, or while a run is active', async () => {
      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([failed({ id: 5 }), run(6, 'SUCCEEDED')], true))]]);
      const w = await mountPage();
      expect(w.find('[data-test="retry"]').exists()).toBe(false);
      await w.findAll('[data-test="run"]')[0].trigger('click');
      await flushPromises();
      expect(w.find('[data-test="retry"]').exists()).toBe(false);

      stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([failed({ id: 5 }), run(6, 'RUNNING')]))]]);
      const busy = await mountPage();
      await busy.findAll('[data-test="run"]')[0].trigger('click');
      await flushPromises();
      expect(busy.find('[data-test="retry"]').exists()).toBe(false);
    });

    describe('continue (keep the code)', () => {
      const codeDone = [{ id: 1, type: 'CODE' as const, round: 0, trigger: 'NONE' as const, status: 'DONE' as const, ok: null },
        { id: 2, type: 'REVIEW' as const, round: 0, trigger: 'NONE' as const, status: 'FAILED' as const, ok: null }];
      const coded = (extra: Partial<RunView> = {}) => failed({ error: 'REVIEW step failed: usage limit', steps: codeDone, ...extra });

      it('is offered on the latest failed version whose code was written, with a short note', async () => {
        stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), coded()], true))]]);
        const w = await mountPage();
        expect(w.find('[data-test="continue"]').text()).toBe('接着修（保留代码）');
        expect(w.find('[data-test="continue-note"]').text()).toBe('不重写代码，从审查接着走');
        expect(w.find('[data-test="retry"]').exists()).toBe(true);
      });

      it('is offered on a cancelled one and on a failed continued one (its code was carried over)', async () => {
        stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), coded({ status: 'CANCELLED' })], true))]]);
        expect((await mountPage()).find('[data-test="continue"]').exists()).toBe(true);

        const again = failed({ id: 7, continueOf: 6, steps: [codeDone[1]] });
        stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'SUCCEEDED'), coded(), again], true))]]);
        expect((await mountPage()).find('[data-test="continue"]').exists()).toBe(true);
      });

      it('offers to write on when the code was never finished (the server checks something was left)', async () => {
        const codeFailed = [{ ...codeDone[0], status: 'FAILED' as const }];
        stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () =>
          json(project([run(5, 'SUCCEEDED'), failed({ error: 'CODE step failed: claude timed out', steps: codeFailed })], true))]]);
        const w = await mountPage();
        expect(w.find('[data-test="retry"]').exists()).toBe(true);
        expect(w.find('[data-test="continue"]').text()).toBe('接着写（保留已写的代码）');
        expect(w.find('[data-test="continue-note"]').text()).toBe('不从头重写，接着上次没写完的代码继续');

        // A "接着写" version whose code failed again: still unfinished code, so write on again.
        const again = failed({ id: 7, continueOf: 6, continueCode: true, steps: codeFailed });
        stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () =>
          json(project([run(5, 'SUCCEEDED'), failed({ steps: codeFailed }), again], true))]]);
        expect((await mountPage()).find('[data-test="continue"]').text()).toBe('接着写（保留已写的代码）');
      });

      it('writing on posts to continue and shows the refusal when nothing was left', async () => {
        const codeFailed = [{ ...codeDone[0], status: 'FAILED' as const }];
        stubApi([
          ['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([failed({ steps: codeFailed })]))],
          ['POST', /\/runs\/6\/continue$/, () => json({ error: '这一版的代码没写完，也没留下任何代码，没法接着写，可以重试' }, 409)],
        ]);
        const w = await mountPage();
        await w.find('[data-test="continue"]').trigger('click');
        await flushPromises();
        expect(w.find('[data-test="retry-error"]').text()).toBe('这一版的代码没写完，也没留下任何代码，没法接着写，可以重试');
      });

      it('is not offered on an older version or for a single-agent project', async () => {

        stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([coded({ id: 5 }), run(6, 'FAILED')], true))]]);
        const older = await mountPage();
        await older.findAll('[data-test="run"]')[0].trigger('click');
        await flushPromises();
        expect(older.find('[data-test="continue"]').exists()).toBe(false);

        stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () =>
          json(project([run(5, 'SUCCEEDED', '躲陨石', { pipeline: 'SINGLE' }), coded({ pipeline: 'SINGLE' })], true, 'SINGLE'))]]);
        const single = await mountPage();
        expect(single.find('[data-test="retry"]').exists()).toBe(true);
        expect(single.find('[data-test="continue"]').exists()).toBe(false);
      });

      it('posts to continue, then follows the new version, whose story says it kept the code', async () => {
        let continued = false;
        const fetchMock = stubApi([
          ['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project(continued
            ? [run(5, 'SUCCEEDED'), coded(), run(7, 'QUEUED', '加个最高分', { continueOf: 6 })]
            : [run(5, 'SUCCEEDED'), coded()], true))],
          ['POST', /\/api\/projects\/abcdefghijkl\/runs\/6\/continue$/, () => { continued = true; return json({ projectId: ID, runId: 7 }, 201); }],
        ]);
        const w = await mountPage();
        await w.find('[data-test="continue"]').trigger('click');
        await flushPromises();

        expect(fetchMock.mock.calls.some(([url, init]) =>
          url === '/api/projects/abcdefghijkl/runs/6/continue' && init?.method === 'POST')).toBe(true);
        expect(fetchMock.mock.calls.some(([url]) => String(url).endsWith('/retry'))).toBe(false);
        expect(lastSource().url).toBe('/api/runs/7/events');
        expect(w.find('[data-test="run"][aria-pressed="true"]').text()).toBe('第 3 版（生成中）');
        expect(w.find('[data-test="continue"]').exists()).toBe(false);
        expect(w.find('[data-test="story-entry"]').text()).toContain('接着第 2 版的代码继续修，没有重写代码。');
      });

      it('shows why a continue was refused', async () => {
        stubApi([
          ['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([coded()]))],
          ['POST', /\/continue$/, () => json({ error: '工作区里没有这一版留下的改动，没东西可接着修，可以重试' }, 409)],
        ]);
        const w = await mountPage();
        await w.find('[data-test="continue"]').trigger('click');
        await flushPromises();
        expect(w.find('[data-test="retry-error"]').text()).toBe('工作区里没有这一版留下的改动，没东西可接着修，可以重试');
      });
    });
  });

  it('shows time and tokens under the request, and only time without USAGE', async () => {
    stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'RUNNING')]))]]);
    const w = await mountPage();
    lastSource().push({ seq: 1, type: 'RUN_STARTED', ts: '2026-11-15T00:00:00Z' });
    lastSource().push({ seq: 2, type: 'STEP_STARTED', ts: '2026-11-15T00:00:01Z', payload: { type: 'CODE', trigger: 'NONE', round: 0 } });
    lastSource().push({ seq: 3, type: 'STEP_FINISHED', ts: '2026-11-15T00:00:30Z', payload: { status: 'DONE' } });
    lastSource().push({ seq: 4, type: 'RUN_FINISHED', ts: '2026-11-15T00:00:40Z', payload: { status: 'SUCCEEDED' } });
    await flushPromises();
    expect(w.find('[data-test="cost"]').text()).toBe('用时 29 秒'); // the CODE step's working time, 1 s → 30 s

    stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'RUNNING')]))]]);
    const live = await mountPage();
    lastSource().push({ seq: 1, type: 'RUN_STARTED', ts: '2026-11-15T00:00:00Z' });
    lastSource().push({ seq: 2, type: 'USAGE', source: 'claude', ts: '2026-11-15T00:00:20Z', payload: { inputTokens: 12000, outputTokens: 900 } });
    await flushPromises();
    expect(live.find('[data-test="cost"]').text()).toContain('Claude 输入 1.2 万 / 输出 900 token');
    lastSource().push({ seq: 3, type: 'USAGE', source: 'claude', ts: '2026-11-15T00:00:25Z', payload: { inputTokens: 3000, outputTokens: 100 } });
    lastSource().push({ seq: 4, type: 'RUN_FINISHED', ts: '2026-11-15T00:00:30Z', payload: { status: 'FAILED' } });
    await flushPromises();
    expect(live.find('[data-test="cost"]').text()).toBe('用时 30 秒 · Claude 输入 1.5 万 / 输出 1 千 token');
  });

  it('closes the stream on unmount', async () => {
    stubApi([['GET', /\/api\/projects\/abcdefghijkl$/, () => json(project([run(5, 'RUNNING')]))]]);
    const w = await mountPage();
    const source = lastSource();
    w.unmount();
    expect(source.closed).toBe(true);
  });
});
