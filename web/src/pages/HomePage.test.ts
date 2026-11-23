import { afterEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import type { ProjectView } from '../api/types';
import HomePage from './HomePage.vue';
import { globalPlugins, json, runView, stubApi, testRouter } from '../test-utils';

function project(id: string, title: string, createdAt: string, status: string, previewAvailable = false): ProjectView {
  return {
    id, title, prompt: title, createdAt, previewAvailable, pipeline: 'FULL',
    runs: [runView({ id: 1, projectId: id, instruction: title, status: status as never, createdAt })],
  };
}

async function mountPage() {
  const router = testRouter();
  const push = vi.spyOn(router, 'push');
  const w = mount(HomePage, { global: globalPlugins(router) });
  await flushPromises();
  return { w, push };
}

afterEach(() => vi.unstubAllGlobals());

describe('HomePage', () => {
  it('lists projects newest first with status', async () => {
    stubApi([['GET', /^\/api\/projects$/, () => json([
      project('aaaaaaaaaaaa', '旧游戏', '2026-11-10T00:00:00Z', 'SUCCEEDED', true),
      project('bbbbbbbbbbbb', '新游戏', '2026-11-14T00:00:00Z', 'RUNNING'),
    ])]]);
    const { w } = await mountPage();

    const cards = w.findAll('[data-test="project-card"]');
    expect(cards).toHaveLength(2);
    expect(cards[0].text()).toContain('新游戏');
    expect(cards[0].text()).toContain('生成中');
    expect(cards[1].text()).toContain('旧游戏');
    expect(cards[1].text()).toContain('可以玩');
  });

  it('tags single-agent control-group projects', async () => {
    stubApi([['GET', /^\/api\/projects$/, () => json([
      { ...project('aaaaaaaaaaaa', '对照', '2026-11-10T00:00:00Z', 'SUCCEEDED', true), pipeline: 'SINGLE' },
      project('bbbbbbbbbbbb', '平台', '2026-11-14T00:00:00Z', 'SUCCEEDED', true),
    ])]]);
    const { w } = await mountPage();

    const cards = w.findAll('[data-test="project-card"]');
    expect(cards[0].find('[data-test="single-tag"]').exists()).toBe(false);
    expect(cards[1].find('[data-test="single-tag"]').text()).toBe('单 Agent 对照');
  });

  it('search filters the game list by title or prompt', async () => {
    stubApi([['GET', /^\/api\/projects$/, () => json([
      project('aaaaaaaaaaaa', '打砖块', '2026-11-10T00:00:00Z', 'SUCCEEDED', true),
      project('bbbbbbbbbbbb', '贪吃蛇', '2026-11-14T00:00:00Z', 'SUCCEEDED'),
    ])]]);
    const { w } = await mountPage();

    await w.find('input[data-test="search"]').setValue('砖');
    expect(w.findAll('[data-test="project-card"]')).toHaveLength(1);
    expect(w.text()).toContain('打砖块');
  });

  it('card shows the cover when a preview exists', async () => {
    stubApi([['GET', /^\/api\/projects$/, () => json([project('aaaaaaaaaaaa', '打砖块', '2026-11-10T00:00:00Z', 'SUCCEEDED', true)])]]);
    const { w } = await mountPage();
    expect(w.find('[data-test="project-card"] img').attributes('src')).toBe('/preview/aaaaaaaaaaaa/cover.png');
  });

  it('submit creates the project and navigates to it', async () => {
    const fetchMock = stubApi([
      ['GET', /^\/api\/projects$/, () => json([])],
      ['POST', /^\/api\/projects$/, () => json({ projectId: 'cccccccccccc', runId: 9 }, 201)],
    ]);
    const { w, push } = await mountPage();

    await w.find('textarea').setValue('躲陨石的太空飞船游戏');
    await w.find('[data-test="submit"]').trigger('click');
    await flushPromises();

    const post = fetchMock.mock.calls.find(([, init]) => init?.method === 'POST')!;
    expect(JSON.parse(post[1]!.body as string)).toEqual({ prompt: '躲陨石的太空飞船游戏' });
    expect(push).toHaveBeenCalledWith('/projects/cccccccccccc');
  });

  it('double click creates only once', async () => {
    const fetchMock = stubApi([
      ['GET', /^\/api\/projects$/, () => json([])],
      ['POST', /^\/api\/projects$/, () => new Promise<Response>(() => {})],
    ]);
    const { w } = await mountPage();

    await w.find('textarea').setValue('贪吃蛇');
    await w.find('[data-test="submit"]').trigger('click');
    await w.find('[data-test="submit"]').trigger('click');
    await flushPromises();

    expect(fetchMock.mock.calls.filter(([, init]) => init?.method === 'POST')).toHaveLength(1);
  });

  it('empty prompt disables submit', async () => {
    stubApi([['GET', /^\/api\/projects$/, () => json([])]]);
    const { w } = await mountPage();
    await w.find('textarea').setValue('   ');
    expect(w.find('[data-test="submit"]').attributes('disabled')).toBeDefined();
  });

  it('example fills the prompt', async () => {
    stubApi([['GET', /^\/api\/projects$/, () => json([])]]);
    const { w } = await mountPage();
    await w.find('[data-test="example"]').trigger('click');
    expect((w.find('textarea').element as HTMLTextAreaElement).value.length).toBeGreaterThan(5);
  });

  it('offers the eight easy examples under the composer; one click fills it without sending', async () => {
    const fetchMock = stubApi([['GET', /^\/api\/projects$/, () => json([])]]);
    const { w } = await mountPage();
    const examples = w.findAll('[data-test="example"]');
    expect(examples).toHaveLength(8);
    expect(w.find('[data-test="examples"]').text()).toContain('试试这些');
    await examples[2].trigger('click');
    expect((w.find('textarea').element as HTMLTextAreaElement).value)
      .toBe('一个经典贪吃蛇：方向键控制，吃到食物变长加分，撞墙或撞到自己结束，空格重新开始');
    expect(fetchMock.mock.calls.some(([, init]) => init?.method === 'POST')).toBe(false);
  });

  it('start by genre fills a template with blanks and puts the cursor on the first one', async () => {
    stubApi([['GET', /^\/api\/projects$/, () => json([])]]);
    const w = mount(HomePage, { global: globalPlugins(testRouter()), attachTo: document.body });
    await flushPromises();
    const select = w.find('select[data-test="genre"]');
    expect(select.findAll('option').map((o) => o.text()).slice(1))
      .toEqual(['躲避', '接物', '贪吃蛇', '打砖块', '跳跃', '射击', '益智', '点击反应']);
    await select.setValue('射击');
    await flushPromises();
    const box = w.find('textarea').element as HTMLTextAreaElement;
    expect(box.value).toContain('＿＿＿');
    expect(box.value).toContain('射击');
    expect(document.activeElement).toBe(box);
    expect(box.selectionStart).toBe(box.value.indexOf('＿＿＿'));
    expect((select.element as HTMLSelectElement).value).toBe('');
    w.unmount();
  });

  it('setup banner shows how many checks are not ready and links to /setup', async () => {
    stubApi([
      ['GET', /^\/api\/projects$/, () => json([])],
      ['GET', /^\/api\/setup$/, () => json({ ready: false, checks: [
        { id: 'docker', label: 'Docker', ok: false, detail: 'x', fix: 'y' },
        { id: 'image', label: '沙箱镜像', ok: false, detail: 'x', fix: 'y' },
        { id: 'workspace', label: '工作区', ok: true, detail: 'x', fix: null },
      ] })],
    ]);
    const { w } = await mountPage();

    const banner = w.find('[data-test="setup-banner"]');
    expect(banner.text()).toContain('还有 2 项没准备好');
    expect(banner.find('a').attributes('href')).toBe('/setup');
  });

  it('setup banner is hidden when ready', async () => {
    stubApi([
      ['GET', /^\/api\/projects$/, () => json([])],
      ['GET', /^\/api\/setup$/, () => json({ ready: true, checks: [] })],
    ]);
    const { w } = await mountPage();
    expect(w.find('[data-test="setup-banner"]').exists()).toBe(false);
  });

  it('setup banner is hidden when the setup request fails', async () => {
    stubApi([
      ['GET', /^\/api\/projects$/, () => json([])],
      ['GET', /^\/api\/setup$/, () => json({ error: 'down' }, 500)],
    ]);
    const { w } = await mountPage();
    expect(w.find('[data-test="setup-banner"]').exists()).toBe(false);
    expect(w.find('.error-text').exists()).toBe(false);
  });

  it('shows the error from the API', async () => {
    stubApi([
      ['GET', /^\/api\/projects$/, () => json([])],
      ['POST', /^\/api\/projects$/, () => json({ error: 'prompt must not be blank' }, 400)],
    ]);
    const { w, push } = await mountPage();

    await w.find('textarea').setValue('x');
    await w.find('[data-test="submit"]').trigger('click');
    await flushPromises();

    expect(w.text()).toContain('prompt must not be blank');
    expect(push).not.toHaveBeenCalled();
  });
});
