import { afterEach, describe, expect, it, vi } from 'vitest';
import { flushPromises, mount } from '@vue/test-utils';
import type { SetupView } from '../api/types';
import SetupPage from './SetupPage.vue';
import { globalPlugins, json, stubApi } from '../test-utils';

const NOT_READY: SetupView = {
  ready: false,
  checks: [
    { id: 'workspace', label: '工作区', ok: true, detail: '/tmp/ws 可写', fix: null },
    { id: 'image', label: '沙箱镜像', ok: false, detail: '找不到镜像 playforge-sandbox:p4', fix: 'docker build -t playforge-sandbox:p4 sandbox' },
    { id: 'docker', label: 'Docker', ok: true, detail: 'Docker 29.1.3 正在运行', fix: null },
  ],
};

async function mountPage() {
  const w = mount(SetupPage, { global: globalPlugins() });
  await flushPromises();
  return w;
}

afterEach(() => vi.unstubAllGlobals());

describe('SetupPage', () => {
  it('lists checks in spec order, marking passed ones and showing fixes for failed ones', async () => {
    stubApi([['GET', /^\/api\/setup\?fresh=1$/, () => json(NOT_READY)]]);
    const w = await mountPage();

    const rows = w.findAll('[data-test="check"]');
    expect(rows.map((r) => r.attributes('data-id'))).toEqual(['docker', 'image', 'workspace']);
    expect(rows[0].classes()).toContain('ok');
    expect(rows[0].find('[data-test="fix"]').exists()).toBe(false);
    expect(rows[1].classes()).not.toContain('ok');
    expect(rows[1].text()).toContain('找不到镜像 playforge-sandbox:p4');
    expect(rows[1].find('[data-test="fix"] code').text()).toBe('docker build -t playforge-sandbox:p4 sandbox');
    expect(w.text()).toContain('1 项');
  });

  it('says everything is ready when ready=true', async () => {
    stubApi([['GET', /^\/api\/setup\?fresh=1$/, () => json({ ready: true, checks: [NOT_READY.checks[0]] })]]);
    const w = await mountPage();
    expect(w.text()).toContain('都准备好了');
  });

  it('shows loading, then an error line when the request fails', async () => {
    let fail!: (r: Response) => void;
    stubApi([['GET', /^\/api\/setup\?fresh=1$/, () => new Promise<Response>((r) => { fail = r; })]]);
    const w = mount(SetupPage, { global: globalPlugins() });
    await flushPromises();
    expect(w.text()).toContain('检查中…');

    fail(json({ error: 'boom' }, 500));
    await flushPromises();
    expect(w.find('.error-text').exists()).toBe(true);
    expect(w.findAll('[data-test="check"]')).toHaveLength(0);
  });

  it('"重新检查" fetches again', async () => {
    const fetchMock = stubApi([['GET', /^\/api\/setup\?fresh=1$/, () => json(NOT_READY)]]);
    const w = await mountPage();
    expect(fetchMock).toHaveBeenCalledTimes(1);

    await w.find('[data-test="recheck"]').trigger('click');
    await flushPromises();
    expect(fetchMock).toHaveBeenCalledTimes(2);
  });

  it('copy button writes the fix to the clipboard', async () => {
    stubApi([['GET', /^\/api\/setup\?fresh=1$/, () => json(NOT_READY)]]);
    const writeText = vi.fn().mockResolvedValue(undefined);
    vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText } });
    const w = await mountPage();

    await w.find('[data-test="copy"]').trigger('click');
    await flushPromises();
    expect(writeText).toHaveBeenCalledWith('docker build -t playforge-sandbox:p4 sandbox');
    expect(w.find('[data-test="copy"]').text()).toBe('已复制');
  });

  it('hides the copy button when the clipboard is unavailable', async () => {
    stubApi([['GET', /^\/api\/setup\?fresh=1$/, () => json(NOT_READY)]]);
    vi.stubGlobal('navigator', { ...navigator, clipboard: undefined });
    const w = await mountPage();
    expect(w.find('[data-test="fix"] code').exists()).toBe(true);
    expect(w.find('[data-test="copy"]').exists()).toBe(false);
  });
});
