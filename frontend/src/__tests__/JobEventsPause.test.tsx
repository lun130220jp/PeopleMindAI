// @vitest-environment jsdom
import { screen, waitFor } from '@testing-library/react';
import { describe, expect, it, vi } from 'vitest';
import { JobEvents, nextPauseDelay } from '../pages/AgentJobsPage';
import { fakeIdentity, header, json, problem, renderApp, sse, sseStream, stubFetch } from '../test/utils';

const JOB = 'b3f8c218-b570-44ba-99ca-4f61f2a3c3bb';
const job = (status: string, updatedAt = '2026-11-25T10:00:00Z') => ({
  id: JOB, jobType: 'REPORT_AGENT', status, intent: 'REPORT_GENERATION', updatedAt,
});

describe('Agent job live view across a HITL pause', () => {
  it('shows paused after approval_required, polls the job, then resumes after the last event id', async () => {
    let streams = 0;
    let polls = 0;
    const resumeFrom: (string | undefined)[] = [];
    stubFetch((url, init) => {
      if (url === `/api/v1/agent-jobs/${JOB}/events`) {
        streams += 1;
        resumeFrom.push(header(init, 'Last-Event-ID')); // read at call time: the SSE library mutates its headers later
        return streams === 1
          ? sseStream([sse(1, 'tool_started', { safeToolName: 'get_hr_statistics' }), sse(2, 'approval_required', { kind: 'REPORT_APPROVAL', summary: 'x' })])
          : sseStream([sse(3, 'completed', { outcome: 'REJECTED' })]);
      }
      if (url === `/api/v1/agent-jobs/${JOB}`) {
        polls += 1;
        return json(job(polls < 2 ? 'WAITING_APPROVAL' : 'SUCCEEDED')); // another user decides meanwhile
      }
      return undefined;
    });
    const onTerminal = vi.fn();
    const onPaused = vi.fn();
    renderApp(<JobEvents jobId={JOB} onTerminal={onTerminal} onPaused={onPaused} pausePollMs={10} />, {
      identity: fakeIdentity(['MANAGER']),
    });
    expect(await screen.findByText('Live events: paused')).toBeInTheDocument();
    expect(onPaused).toHaveBeenCalledTimes(1);
    expect(screen.getByText(/Waiting: REPORT_APPROVAL/)).toBeInTheDocument();
    await waitFor(() => expect(screen.getByText('Live events: closed')).toBeInTheDocument());
    expect(onTerminal).toHaveBeenCalledTimes(1);
    expect(resumeFrom).toEqual([undefined, '2']); // resume after the last event, no replay from the start
    expect(polls).toBe(2);
    expect(screen.getByText('Completed: REJECTED')).toBeInTheDocument();
    expect(screen.getAllByText(/^Tool get_hr_statistics started$/)).toHaveLength(1); // no duplicated events
  });

  it('fails closed when the job is no longer visible while paused', async () => {
    stubFetch((url) => {
      if (url === `/api/v1/agent-jobs/${JOB}/events`) return sseStream([sse(1, 'approval_required', { kind: 'USER_CONFIRMATION' })]);
      if (url === `/api/v1/agent-jobs/${JOB}`) return problem(404, 'NOT_FOUND', 'Not found');
      return undefined;
    });
    renderApp(<JobEvents jobId={JOB} onTerminal={vi.fn()} pausePollMs={10} />, { identity: fakeIdentity(['EMPLOYEE']) });
    expect(await screen.findByText('Live events: failed')).toBeInTheDocument();
  });

  it('resumes when the job changed while still waiting (a new wait after a decision)', async () => {
    let streams = 0;
    let polls = 0;
    stubFetch((url) => {
      if (url === `/api/v1/agent-jobs/${JOB}/events`) {
        streams += 1;
        if (streams === 1) return sseStream([sse(1, 'approval_required', { kind: 'USER_CONFIRMATION', summary: 'a' })]);
        if (streams === 2) return sseStream([sse(2, 'tool_started', { safeToolName: 'x' }), sse(3, 'approval_required', { kind: 'REPORT_APPROVAL', summary: 'b' })]);
        return sseStream([sse(4, 'completed', {})]);
      }
      if (url === `/api/v1/agent-jobs/${JOB}`) {
        polls += 1;
        if (polls === 1) return json(job('WAITING_USER_CONFIRMATION', '2026-11-25T10:00:00Z'));
        if (polls === 2) return json(job('WAITING_APPROVAL', '2026-11-25T10:05:00Z')); // same family, new state
        return json(job('SUCCEEDED', '2026-11-25T10:09:00Z'));
      }
      return undefined;
    });
    renderApp(<JobEvents jobId={JOB} onTerminal={vi.fn()} pausePollMs={10} />, { identity: fakeIdentity(['MANAGER']) });
    await waitFor(() => expect(screen.getByText('Live events: closed')).toBeInTheDocument(), { timeout: 5000 });
    expect(streams).toBe(3);
    expect(screen.getByText(/Waiting: REPORT_APPROVAL/)).toBeInTheDocument();
  });
});

describe('resume of a paused stream', () => {
  it('a resume that the server closes at once without new events is paused again, not a lost connection', async () => {
    let streams = 0;
    let polls = 0;
    stubFetch((url) => {
      if (url === `/api/v1/agent-jobs/${JOB}/events`) {
        streams += 1;
        if (streams === 1) return sseStream([sse(1, 'approval_required', { kind: 'REPORT_APPROVAL', summary: 'a' })]);
        if (streams === 2) return sseStream([]); // job still waiting: the server ends the stream immediately
        return sseStream([sse(2, 'completed', {})]);
      }
      if (url === `/api/v1/agent-jobs/${JOB}`) {
        polls += 1;
        if (polls === 1) return json(job('WAITING_APPROVAL', '2026-11-25T10:00:00Z')); // baseline, read at once
        if (polls === 2) return json(job('WAITING_APPROVAL', '2026-11-25T10:01:00Z')); // changed, still waiting
        if (polls === 3) return json(job('WAITING_APPROVAL', '2026-11-25T10:01:00Z')); // new baseline
        return json(job('SUCCEEDED', '2026-11-25T10:02:00Z'));
      }
      return undefined;
    });
    renderApp(<JobEvents jobId={JOB} onTerminal={vi.fn()} pausePollMs={10} />, { identity: fakeIdentity(['MANAGER']) });
    await waitFor(() => expect(screen.getByText('Live events: closed')).toBeInTheDocument(), { timeout: 5000 });
    expect(streams).toBe(3); // no reconnect loop on the empty resume
    expect(polls).toBe(4);
  });
});

describe('job read failures while paused', () => {
  it('backs off when the job cannot be read (backend down), no tight retry loop', async () => {
    let polls = 0;
    stubFetch((url) => {
      if (url === `/api/v1/agent-jobs/${JOB}/events`) return sseStream([sse(1, 'approval_required', { kind: 'REPORT_APPROVAL' })]);
      if (url === `/api/v1/agent-jobs/${JOB}`) {
        polls += 1;
        return problem(503, 'SERVICE_UNAVAILABLE');
      }
      return undefined;
    });
    renderApp(<JobEvents jobId={JOB} onTerminal={vi.fn()} pausePollMs={100} />, { identity: fakeIdentity(['MANAGER']) });
    expect(await screen.findByText('Live events: paused')).toBeInTheDocument();
    await new Promise((r) => setTimeout(r, 450));
    // immediate baseline read, then 100 ms and 200 ms back-off: about 3 reads, never dozens
    expect(polls).toBeGreaterThanOrEqual(2);
    expect(polls).toBeLessThanOrEqual(4);
    expect(screen.getByText('Live events: paused')).toBeInTheDocument(); // a 5xx is not final
  });
});

describe('paused poll interval', () => {
  const now = Date.parse('2026-11-25T10:00:00Z');
  it('backs off from the base interval up to a cap', () => {
    const seq: (number | null)[] = [];
    let d: number | null = null;
    for (let i = 0; i < 6; i++) seq.push((d = nextPauseDelay(d, 5000, null, now)));
    expect(seq).toEqual([5000, 10000, 20000, 40000, 40000, 40000]);
  });
  it('wakes up just after the wait expires and stops long after it', () => {
    expect(nextPauseDelay(40000, 5000, '2026-11-25T10:00:03Z', now)).toBe(8000);
    expect(nextPauseDelay(null, 5000, '2026-11-25T09:59:00Z', now)).toBe(5000);
    expect(nextPauseDelay(40000, 5000, '2026-11-25T09:50:00Z', now)).toBeNull();
  });
});
