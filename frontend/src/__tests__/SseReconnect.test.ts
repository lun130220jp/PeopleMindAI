// @vitest-environment jsdom
import { describe, expect, it, vi } from 'vitest';
import { ApiError, setAccessToken } from '../api/client';
import { streamSse, type SseEvent } from '../api/sse';
import { header, problem, sse, sseStream } from '../test/utils';

function run(fetchImpl: typeof fetch, extra: Partial<Parameters<typeof streamSse>[1]> = {}) {
  const events: SseEvent[] = [];
  const ctrl = new AbortController();
  const p = streamSse('/api/v1/agent-jobs/j1/events', {
    signal: ctrl.signal,
    reconnect: true,
    retryDelayMs: () => 1,
    onEvent: (e) => events.push(e),
    fetchImpl,
    ...extra,
  });
  return { p, events, ctrl };
}

describe('SSE reconnect', () => {
  it('reconnects with Last-Event-ID, drops replayed duplicates and ignores heartbeats', async () => {
    setAccessToken('sse-token');
    const inits: RequestInit[] = [];
    const responses = [
      // first connection drops after two events (no terminal event)
      () => sseStream([sse(1, 'job_started', { status: 'RUNNING' }), sse(2, 'heartbeat'), sse(3, 'step_completed', { step: 'a' })]),
      // server replays from Last-Event-ID; id 3 arrives again and must be dropped
      () => sseStream([sse(3, 'step_completed', { step: 'a' }), sse(4, 'step_completed', { step: 'b' }), sse(5, 'completed', { status: 'SUCCEEDED' })]),
    ];
    const fetchImpl = vi.fn(async (_u: RequestInfo | URL, init?: RequestInit) => {
      inits.push({ ...init, headers: { ...(init?.headers as Record<string, string>) } }); // snapshot: the library mutates headers
      return responses[inits.length - 1]!();
    }) as unknown as typeof fetch;
    const onReconnect = vi.fn();
    const { p, events } = run(fetchImpl, { onReconnect });
    await p;

    expect(events.map((e) => `${e.id}:${e.event}`)).toEqual(['1:job_started', '3:step_completed', '4:step_completed', '5:completed']);
    expect(inits).toHaveLength(2);
    expect(header(inits[0]!, 'Last-Event-ID')).toBeUndefined();
    expect(header(inits[1]!, 'Last-Event-ID')).toBe('3');
    expect(header(inits[0]!, 'Authorization')).toBe('Bearer sse-token'); // header, never a token in the URL
    expect(header(inits[1]!, 'Authorization')).toBe('Bearer sse-token');
    expect(onReconnect).toHaveBeenCalledWith(1, 3);
  });

  it('treats a silent connection (no event or heartbeat) as dead and reconnects', async () => {
    setAccessToken('sse-token');
    const inits: RequestInit[] = [];
    const fetchImpl = vi.fn(async (_u: RequestInfo | URL, init?: RequestInit) => {
      inits.push({ ...init, headers: { ...(init?.headers as Record<string, string>) } }); // snapshot: the library mutates headers
      return inits.length === 1
        ? sseStream([sse(1, 'job_started')], { hold: true }) // stays open but silent
        : sseStream([sse(2, 'completed')]);
    }) as unknown as typeof fetch;
    const { p, events } = run(fetchImpl, { idleTimeoutMs: 50 });
    await p;
    expect(events.map((e) => e.event)).toEqual(['job_started', 'completed']);
    expect(header(inits[1]!, 'Last-Event-ID')).toBe('1');
  });

  it('a stream the server closes right after approval_required is a HITL pause, not a lost connection', async () => {
    const fetchImpl = vi.fn(async () =>
      sseStream([sse(1, 'request_started'), sse(2, 'approval_required', { kind: 'REPORT_APPROVAL' })]),
    ) as unknown as typeof fetch;
    const { p, events } = run(fetchImpl);
    await expect(p).resolves.toBe('paused');
    expect(events.map((e) => e.event)).toEqual(['request_started', 'approval_required']);
    expect(fetchImpl).toHaveBeenCalledTimes(1); // no reconnect loop that would exhaust the retry budget
  });

  it('resolves terminal on a completed event', async () => {
    const fetchImpl = vi.fn(async () => sseStream([sse(1, 'completed', { outcome: 'SUCCEEDED' })])) as unknown as typeof fetch;
    await expect(run(fetchImpl).p).resolves.toBe('terminal');
  });

  it('gives up after maxRetries with STREAM_INTERRUPTED', async () => {
    const fetchImpl = vi.fn(async () => sseStream([])) as unknown as typeof fetch;
    const { p } = run(fetchImpl, { maxRetries: 2 });
    await expect(p).rejects.toMatchObject({ errorCode: 'STREAM_INTERRUPTED' });
    expect(fetchImpl).toHaveBeenCalledTimes(3);
  });

  it('does not retry a problem response (fail closed on 403)', async () => {
    const fetchImpl = vi.fn(async () => problem(403, 'ACCESS_DENIED')) as unknown as typeof fetch;
    const { p } = run(fetchImpl);
    const err = await p.catch((e: unknown) => e);
    expect(err).toBeInstanceOf(ApiError);
    expect((err as ApiError).status).toBe(403);
    expect(fetchImpl).toHaveBeenCalledTimes(1);
  });

  it('never reconnects a non-resumable stream (chat POST)', async () => {
    const fetchImpl = vi.fn(async () => sseStream([sse(1, 'request_started')])) as unknown as typeof fetch;
    const { p } = run(fetchImpl, { reconnect: false, method: 'POST', body: { message: 'x' } });
    await expect(p).rejects.toMatchObject({ errorCode: 'STREAM_INTERRUPTED' });
    expect(fetchImpl).toHaveBeenCalledTimes(1);
  });
});
