import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';
import type { Approval } from '../api/types';
import { DecisionButtons } from '../pages/ApprovalsPage';
import { fakeIdentity, header, json, problem, renderApp, stubFetch } from '../test/utils';

const approval: Approval = {
  id: 'ap-1',
  resourceType: 'LEAVE_REQUEST',
  resourceId: 'lr-1',
  resourceVersion: 1,
  requestedBy: 'David Chan',
  summary: 'Annual leave 2026-12-01 to 2026-12-03',
  status: 'PENDING',
  decisionAt: null,
  version: 0,
};

function deferred<T>() {
  let resolve!: (v: T) => void;
  const promise = new Promise<T>((r) => (resolve = r));
  return { promise, resolve };
}

describe('Approval buttons', () => {
  it('sends one request with an Idempotency-Key on a double click and locks while busy', async () => {
    const gate = deferred<Response>();
    const { calls } = stubFetch((url) => (url === '/api/v1/approvals/ap-1/decide' ? gate.promise : undefined));
    const onDecided = vi.fn();
    renderApp(<DecisionButtons approval={approval} onDecided={onDecided} />, { identity: fakeIdentity(['MANAGER']) });
    const approve = screen.getByRole('button', { name: /approve/i });
    await userEvent.click(approve);
    await userEvent.click(approve);
    expect(calls).toHaveLength(1);
    expect(screen.getByRole('button', { name: /reject/i })).toBeDisabled();
    gate.resolve(json({ ...approval, status: 'APPROVED', version: 1 }));
    await waitFor(() => expect(onDecided).toHaveBeenCalledWith(expect.objectContaining({ status: 'APPROVED' })));
    expect(JSON.parse(calls[0]!.init.body as string)).toEqual({ decision: 'APPROVE', version: 0 });
    expect(header(calls[0]!.init, 'Idempotency-Key')).toMatch(/^[0-9a-f-]{36}$/);
  });

  it('reuses the same Idempotency-Key when the same decision is retried after a failure', async () => {
    let n = 0;
    const { calls } = stubFetch((url) => {
      if (url !== '/api/v1/approvals/ap-1/decide') return undefined;
      n += 1;
      return n === 1 ? problem(503, 'SERVICE_UNAVAILABLE') : json({ ...approval, status: 'APPROVED', version: 1 });
    });
    const onDecided = vi.fn();
    renderApp(<DecisionButtons approval={approval} onDecided={onDecided} />, { identity: fakeIdentity(['MANAGER']) });
    await userEvent.click(screen.getByRole('button', { name: /approve/i }));
    expect(await screen.findByRole('alert')).toBeInTheDocument();
    await userEvent.click(screen.getByRole('button', { name: /approve/i }));
    await waitFor(() => expect(onDecided).toHaveBeenCalled());
    expect(header(calls[0]!.init, 'Idempotency-Key')).toBe(header(calls[1]!.init, 'Idempotency-Key'));
  });

  it('requires a reason to reject and sends it', async () => {
    const { calls } = stubFetch((url) =>
      url === '/api/v1/approvals/ap-1/decide' ? json({ ...approval, status: 'REJECTED', version: 1 }) : undefined,
    );
    renderApp(<DecisionButtons approval={approval} onDecided={() => {}} />, { identity: fakeIdentity(['MANAGER']) });
    await userEvent.click(screen.getByRole('button', { name: /reject/i }));
    expect(await screen.findByText('A reason is required to reject.')).toBeInTheDocument();
    expect(calls).toHaveLength(0);
    await userEvent.type(screen.getByLabelText('Decision reason'), 'Team coverage');
    await userEvent.click(screen.getByRole('button', { name: /reject/i }));
    await waitFor(() => expect(calls).toHaveLength(1));
    expect(JSON.parse(calls[0]!.init.body as string)).toEqual({ decision: 'REJECT', version: 0, reason: 'Team coverage' });
  });

  it('explains a 409 conflict (already decided / stale version)', async () => {
    stubFetch((url) => (url === '/api/v1/approvals/ap-1/decide' ? problem(409, 'APPROVAL_VERSION_CONFLICT') : undefined));
    renderApp(<DecisionButtons approval={approval} onDecided={() => {}} />, { identity: fakeIdentity(['MANAGER']) });
    await userEvent.click(screen.getByRole('button', { name: /approve/i }));
    expect(await screen.findByText(/This approval changed meanwhile/)).toBeInTheDocument();
  });

  it('uses a new Idempotency-Key when the reason was edited after a failure', async () => {
    let n = 0;
    const { calls } = stubFetch((url) => {
      if (url !== '/api/v1/approvals/ap-1/decide') return undefined;
      n += 1;
      return n === 1 ? problem(503, 'SERVICE_UNAVAILABLE') : json({ ...approval, status: 'REJECTED', version: 1 });
    });
    renderApp(<DecisionButtons approval={approval} onDecided={() => {}} />, { identity: fakeIdentity(['MANAGER']) });
    await userEvent.type(screen.getByLabelText('Decision reason'), 'Coverage');
    await userEvent.click(screen.getByRole('button', { name: /reject/i }));
    expect(await screen.findByRole('alert')).toBeInTheDocument();
    await userEvent.type(screen.getByLabelText('Decision reason'), ' in December');
    await userEvent.click(screen.getByRole('button', { name: /reject/i }));
    await waitFor(() => expect(calls).toHaveLength(2));
    expect(header(calls[0]!.init, 'Idempotency-Key')).not.toBe(header(calls[1]!.init, 'Idempotency-Key'));
    expect(JSON.parse(calls[1]!.init.body as string)).toEqual({ decision: 'REJECT', version: 0, reason: 'Coverage in December' });
  });

  it('explains a reused Idempotency-Key separately from a version conflict', async () => {
    stubFetch((url) => (url === '/api/v1/approvals/ap-1/decide' ? problem(409, 'IDEMPOTENCY_KEY_REUSED') : undefined));
    renderApp(<DecisionButtons approval={approval} onDecided={() => {}} />, { identity: fakeIdentity(['MANAGER']) });
    await userEvent.click(screen.getByRole('button', { name: /approve/i }));
    expect(await screen.findByText(/already sent with different details/)).toBeInTheDocument();
  });

  it('shows the status instead of buttons once decided', () => {
    stubFetch();
    renderApp(<DecisionButtons approval={{ ...approval, status: 'APPROVED' }} onDecided={() => {}} />);
    expect(screen.queryByRole('button', { name: /approve/i })).not.toBeInTheDocument();
    expect(screen.getByText('APPROVED')).toBeInTheDocument();
  });
});
