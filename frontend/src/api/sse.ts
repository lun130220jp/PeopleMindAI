import { fetchEventSource, type EventSourceMessage } from '@microsoft/fetch-event-source';
import { ApiError, authHeaders, handleUnauthorized, parseProblem } from './client';

/** One SSE event as defined by contracts/sse-event.schema.json. */
export interface SseEvent {
  id: number;
  event: string;
  data: Record<string, unknown>;
}

export interface StreamOptions {
  method?: 'GET' | 'POST';
  body?: unknown;
  signal: AbortSignal;
  onEvent: (e: SseEvent) => void;
  /** Called after a dropped connection is re-established (GET streams only). */
  onReconnect?: (attempt: number, lastEventId: number) => void;
  /** Called when a dropped connection is about to be retried. */
  onRetry?: (attempt: number) => void;
  /** Resume after this id (Last-Event-ID); the server replays newer events. */
  lastEventId?: number;
  /** Type of the last event seen before a resume: a resume of a paused stream that the server closes at once,
   * without anything new, is still 'paused' (not a dropped connection). */
  lastEventType?: string;
  /** GET job streams are resumable; the chat POST is not (a retry would ask the question twice). */
  reconnect?: boolean;
  maxRetries?: number;
  retryDelayMs?: (attempt: number) => number;
  /** No event or heartbeat for this long = dead connection, reconnect. */
  idleTimeoutMs?: number;
  fetchImpl?: typeof fetch;
}

class FatalStreamError extends Error {}

function parseData(raw: string): Record<string, unknown> {
  if (!raw) return {};
  try {
    const v: unknown = JSON.parse(raw);
    return v && typeof v === 'object' ? (v as Record<string, unknown>) : {};
  } catch {
    return {};
  }
}

const TERMINAL = new Set(['completed', 'error']);
/** The server ends a job stream right after this event while the job waits for a human (ADR-017). */
const PAUSE = 'approval_required';

/** How a stream ended: a terminal event, or a HITL pause (resume later with Last-Event-ID). */
export type StreamEnd = 'terminal' | 'paused';

/**
 * Fetch-based SSE: Authorization header instead of a token in the URL, Last-Event-ID reconnect, and
 * heartbeats that keep the idle watchdog alive. Resolves 'terminal' when a terminal event (completed / error)
 * arrives, or 'paused' when the server closes the stream right after `approval_required`: the job then waits for a
 * person, possibly for days, so reconnecting in a loop would only exhaust the retry budget and report a lost
 * connection. The caller resumes once the job has left the waiting state.
 */
export function streamSse(url: string, opts: StreamOptions): Promise<StreamEnd> {
  let lastId = opts.lastEventId ?? 0;
  let lastEvent: string | null = opts.lastEventType ?? null;
  let attempt = 0;
  let finished = false;
  let end: StreamEnd = 'terminal';
  const maxRetries = opts.maxRetries ?? 8;
  const delay = opts.retryDelayMs ?? ((n: number) => Math.min(1000 * 2 ** (n - 1), 15000));
  const idleMs = opts.idleTimeoutMs ?? 45000;
  const inner = new AbortController();
  let watchdog: ReturnType<typeof setTimeout> | undefined;
  const outerAbort = () => inner.abort();
  opts.signal.addEventListener('abort', outerAbort);

  return new Promise<StreamEnd>((resolve, reject) => {
    const done = (err?: unknown) => {
      if (finished) return;
      finished = true;
      clearTimeout(watchdog);
      opts.signal.removeEventListener('abort', outerAbort);
      inner.abort();
      if (err) reject(err);
      else resolve(end);
    };
    opts.signal.addEventListener('abort', () => done());

    const connect = (): void => {
      if (finished) return;
      const ctrl = new AbortController();
      inner.signal.addEventListener('abort', () => ctrl.abort());
      const arm = () => {
        clearTimeout(watchdog);
        watchdog = setTimeout(() => ctrl.abort(new Error('SSE_IDLE_TIMEOUT')), idleMs);
      };
      const headers = authHeaders({ accept: 'text/event-stream' }) // lowercase: the library adds 'accept' unless present;
      if (opts.body !== undefined) headers['Content-Type'] = 'application/json';
      if (lastId > 0) headers['Last-Event-ID'] = String(lastId);
      fetchEventSource(url, {
        method: opts.method ?? 'GET',
        headers,
        body: opts.body === undefined ? undefined : JSON.stringify(opts.body),
        signal: ctrl.signal,
        openWhenHidden: true,
        fetch: opts.fetchImpl,
        async onopen(res) {
          if (res.ok && (res.headers.get('content-type') ?? '').includes('text/event-stream')) {
            if (attempt > 0) opts.onReconnect?.(attempt, lastId);
            arm();
            return;
          }
          if (res.status === 401) handleUnauthorized();
          const problem = res.ok ? { status: 502, detail: 'Unexpected stream content type' } : await parseProblem(res);
          throw new FatalStreamError(JSON.stringify(problem));
        },
        onmessage(msg: EventSourceMessage) {
          arm();
          // only a stream that actually delivers something resets the retry budget: a server that accepts and
          // immediately closes must not cause an endless reconnect loop
          attempt = 0;
          const id = Number(msg.id);
          if (Number.isFinite(id) && id > 0) {
            if (id <= lastId) return; // replayed duplicate
            lastId = id;
          }
          if (!msg.event || msg.event === 'heartbeat') return;
          const data = parseData(msg.data);
          lastEvent = msg.event;
          opts.onEvent({ id: lastId, event: msg.event, data });
          if (TERMINAL.has(msg.event)) done();
        },
        onclose() {
          if (lastEvent === PAUSE) {
            end = 'paused';
            done();
            return;
          }
          // server closed the stream without a terminal event
          throw new Error('SSE_CLOSED');
        },
        onerror(err) {
          throw err; // retries are handled below (we need Last-Event-ID and a bounded count)
        },
      }).then(
        // resolves on abort: our own terminal/abort, or the idle watchdog (= dead connection, retry)
        () => (finished || opts.signal.aborted ? done() : retry()),
        (err: unknown) => {
          if (finished) return;
          if (err instanceof FatalStreamError) {
            done(new ApiError(JSON.parse(err.message)));
            return;
          }
          if (opts.signal.aborted) {
            done();
            return;
          }
          retry();
        },
      );
    };
    const retry = (): void => {
      clearTimeout(watchdog);
      if (!opts.reconnect || attempt >= maxRetries) {
        done(new ApiError({ status: 0, errorCode: 'STREAM_INTERRUPTED', detail: 'The live connection was lost.' }));
        return;
      }
      attempt += 1;
      opts.onRetry?.(attempt);
      setTimeout(connect, delay(attempt));
    };
    connect();
  });
}
