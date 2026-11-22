import { afterEach, describe, expect, it, vi } from 'vitest';
import { api, ApiError, isActive } from './client';

function respond(status: number, body: unknown) {
  return vi.fn().mockResolvedValue(new Response(body === undefined ? null : JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  }));
}

afterEach(() => vi.unstubAllGlobals());

describe('api client', () => {
  it('createProject posts JSON', async () => {
    const fetchMock = respond(201, { projectId: 'abcdefghijkl', runId: 3 });
    vi.stubGlobal('fetch', fetchMock);

    const created = await api.createProject('躲陨石');

    expect(created).toEqual({ projectId: 'abcdefghijkl', runId: 3 });
    const [url, init] = fetchMock.mock.calls[0];
    expect(url).toBe('/api/projects');
    expect(init.method).toBe('POST');
    expect(new Headers(init.headers).get('Content-Type')).toBe('application/json');
    expect(JSON.parse(init.body)).toEqual({ prompt: '躲陨石' });
  });

  it('getSetup reads the setup report', async () => {
    const body = { ready: true, checks: [{ id: 'workspace', label: '工作区', ok: true, detail: 'ok', fix: null }] };
    const fetchMock = respond(200, body);
    vi.stubGlobal('fetch', fetchMock);

    expect(await api.getSetup()).toEqual(body);
    expect(fetchMock.mock.calls[0][0]).toBe('/api/setup');
  });

  it('getSetup(true) asks for a fresh check instead of the cached report', async () => {
    const fetchMock = respond(200, { ready: true, checks: [] });
    vi.stubGlobal('fetch', fetchMock);

    await api.getSetup(true);
    expect(fetchMock.mock.calls[0][0]).toBe('/api/setup?fresh=1');
  });

  it('error body becomes ApiError', async () => {
    vi.stubGlobal('fetch', respond(409, { error: 'project x already has an active run' }));

    const err = await api.createRun('x', 'faster').catch((e) => e);

    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(409);
    expect(err.message).toContain('already has an active run');
  });

  it('error without JSON body still becomes ApiError', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('oops', { status: 502 })));
    const err = await api.listProjects().catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(502);
  });

  it('restoreRun posts and returns the new run; a refusal carries the server reason', async () => {
    const fetchMock = respond(201, { projectId: 'abcdefghijkl', runId: 9 });
    vi.stubGlobal('fetch', fetchMock);
    expect(await api.restoreRun('abcdefghijkl', 4)).toEqual({ projectId: 'abcdefghijkl', runId: 9 });
    expect(fetchMock.mock.calls[0][0]).toBe('/api/projects/abcdefghijkl/runs/4/restore');
    expect(fetchMock.mock.calls[0][1].method).toBe('POST');

    vi.stubGlobal('fetch', respond(409, { error: '这一版已经是当前版本' }));
    const err = await api.restoreRun('abcdefghijkl', 4).catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.status).toBe(409);
    expect(err.message).toBe('这一版已经是当前版本');
  });

  it('cancelRun posts', async () => {
    const fetchMock = vi.fn().mockResolvedValue(new Response(null, { status: 202 }));
    vi.stubGlobal('fetch', fetchMock);

    await api.cancelRun(7);

    expect(fetchMock.mock.calls[0][0]).toBe('/api/runs/7/cancel');
    expect(fetchMock.mock.calls[0][1].method).toBe('POST');
  });

  it('download links point at the version zips', () => {
    expect(api.sourceZipUrl('abcdefghijkl', 4)).toBe('/api/projects/abcdefghijkl/runs/4/source.zip');
    expect(api.gameZipUrl('abcdefghijkl', 4)).toBe('/api/projects/abcdefghijkl/runs/4/game.zip');
  });

  it('publish posts and returns the result; a failure carries the server reason', async () => {
    const body = { added: true, slug: 'abcdefghijkl', pushHint: 'git add showcase/site', siteUrl: 'https://example.com/' };
    const fetchMock = respond(200, body);
    vi.stubGlobal('fetch', fetchMock);
    expect(await api.publish('abcdefghijkl')).toEqual(body);
    expect(fetchMock.mock.calls[0][0]).toBe('/api/projects/abcdefghijkl/publish');
    expect(fetchMock.mock.calls[0][1].method).toBe('POST');

    vi.stubGlobal('fetch', respond(409, { error: '这个项目还没有可玩的版本' }));
    const err = await api.publish('abcdefghijkl').catch((e) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect(err.message).toBe('这个项目还没有可玩的版本');
  });

  it('isActive', () => {
    expect(isActive('QUEUED')).toBe(true);
    expect(isActive('RUNNING')).toBe(true);
    expect(isActive('SUCCEEDED')).toBe(false);
  });
});
