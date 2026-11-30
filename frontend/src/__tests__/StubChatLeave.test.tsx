import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import ChatPage from '../pages/chat/ChatPage';
import type { AgentJob } from '../api/types';
import { fakeIdentity, json, problem, renderApp, sse, sseStream, stubFetch } from '../test/utils';
import { backgroundGets } from './common';

const JOB = 'a1000000-0000-4000-8000-000000000002';
const DRAFT = 'a1000000-0000-4000-8000-000000000003';
const pending: AgentJob = {
  id: JOB, jobType: 'HR_AGENT', intent: 'LEAVE_APPLICATION', status: 'WAITING_USER_CONFIRMATION',
  resultRef: null, errorCode: null, traceId: null, waitExpiresAt: '2026-12-06T00:00:00Z',
  createdAt: '2026-11-29T00:00:00Z', updatedAt: '2026-11-29T00:01:00Z',
  result: { status: 'WAITING_USER_CONFIRMATION', message: '已準備草稿，等待你的確認。', data: {
    kind: 'LEAVE_DRAFT', draftId: DRAFT, draftVersion: 3, leaveType: 'ANNUAL',
    startDate: '2026-12-03', endDate: '2026-12-06', workingDays: 2,
  } },
};
const messages = [{ id: 'm1', role: 'USER', content: 'apply a annual leave from 2026-12-3 to 2026-12-6', citations: [], hidden: false }];

describe('Chat HR integration with stub HTTP responses', () => {
  it('shows the verified balance answer when a running job completes', async () => {
    let completed = false;
    const answer = '2026 年年假配額 15 日，已批准 3 日、已預留 2 日，目前可用 10 日。';
    const running: AgentJob = { ...pending, status: 'RUNNING', intent: 'LEAVE_BALANCE', result: null };
    const finished: AgentJob = { ...running, status: 'SUCCEEDED', result: {
      intent: 'LEAVE_BALANCE', status: 'COMPLETED', message: answer,
      data: { kind: 'LEAVE_BALANCE', year: 2026, entitlementDays: 15, approvedDays: 3, reservedDays: 2, availableDays: 10 },
    } };
    const { calls } = stubFetch((url) => {
      if (url.startsWith('/api/v1/conversations?')) return json({ items: [], totalElements: 0 });
      if (url === '/api/v1/chat') return sseStream([
        sse(1, 'request_started', { conversationId: 'c1' }),
        sse(2, 'answer_delta', { text: '正在查詢你的年假餘額，完成後會在聊天中顯示結果。' }),
        sse(3, 'completed', { conversationId: 'c1', jobId: JOB, outcome: 'AGENT_JOB_CREATED' }),
      ]);
      if (url === '/api/v1/conversations/c1/messages') return json([
        { ...messages[0], content: 'how many annual leave i have?' },
      ]);
      if (url === '/api/v1/agent-jobs?conversationId=c1&size=50') return json({ items: [running], totalElements: 1 });
      if (url === `/api/v1/agent-jobs/${JOB}`) return json(completed ? finished : running);
      if (url === `/api/v1/agent-jobs/${JOB}/events`) {
        completed = true;
        return sseStream([sse(1, 'completed', { jobId: JOB, outcome: 'SUCCEEDED' })]);
      }
      return undefined;
    }, backgroundGets);
    renderApp(<ChatPage />, { identity: fakeIdentity(['EMPLOYEE']) });
    await userEvent.type(screen.getByLabelText('Message'), 'how many annual leave i have?');
    await userEvent.click(screen.getByRole('button', { name: /send/i }));
    expect(await screen.findByText(answer)).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '確認提交' })).not.toBeInTheDocument();
    expect(calls.filter((c) => c.url.endsWith('/confirm'))).toHaveLength(0);
  });

  it('restores an already-completed balance answer when reopening the conversation', async () => {
    const answer = '目前可用年假 10 日。';
    const finished: AgentJob = { ...pending, status: 'SUCCEEDED', intent: 'LEAVE_BALANCE', result: {
      intent: 'LEAVE_BALANCE', status: 'COMPLETED', message: answer, data: { kind: 'LEAVE_BALANCE' },
    } };
    const { calls } = stubFetch((url) => {
      if (url.startsWith('/api/v1/conversations?')) return json({ items: [{ id: 'c1', title: '查詢年假餘額' }], totalElements: 1 });
      if (url === '/api/v1/conversations/c1/messages') return json(messages);
      if (url === '/api/v1/agent-jobs?conversationId=c1&size=50') return json({ items: [finished], totalElements: 1 });
      if (url === `/api/v1/agent-jobs/${JOB}`) return json(finished);
      return undefined;
    }, backgroundGets);
    renderApp(<ChatPage />, { identity: fakeIdentity(['EMPLOYEE']) });
    await userEvent.click(await screen.findByText('查詢年假餘額'));
    expect(await screen.findByText(answer)).toBeInTheDocument();
    expect(calls.some((c) => c.url.endsWith('/events'))).toBe(false);
  });

  it('opens a real-job view after routing, and submits only after explicit confirmation', async () => {
    let confirmed = false;
    const { calls } = stubFetch((url, init) => {
      if (url.startsWith('/api/v1/conversations?')) return json({ items: [], totalElements: 0 });
      if (url === '/api/v1/chat') return sseStream([
        sse(1, 'request_started', { conversationId: 'c1' }),
        sse(2, 'completed', { conversationId: 'c1', jobId: JOB, outcome: 'AGENT_JOB_CREATED' }),
      ]);
      if (url === '/api/v1/conversations/c1/messages') return json(messages);
      if (url === '/api/v1/agent-jobs?conversationId=c1&size=50') return json({ items: [pending], totalElements: 1 });
      if (url === `/api/v1/agent-jobs/${JOB}`) return json(confirmed ? { ...pending, status: 'RESUMING', result: null } : pending);
      if (url === `/api/v1/agent-jobs/${JOB}/events`) return sseStream([], { hold: true });
      if (url === `/api/v1/hr/leave-drafts/${DRAFT}/confirm` && init.method === 'POST') {
        confirmed = true;
        return json({ status: 'RESUMING', jobId: JOB });
      }
      return undefined;
    }, backgroundGets);
    renderApp(<ChatPage />, { identity: fakeIdentity(['EMPLOYEE']) });
    await userEvent.type(screen.getByLabelText('Message'), messages[0]!.content);
    await userEvent.click(screen.getByRole('button', { name: /send/i }));
    expect(await screen.findByTestId('chat-leave-draft')).toHaveTextContent('2026-12-03');
    expect(screen.getByTestId('chat-leave-draft')).toHaveTextContent('2026-12-06');
    expect(screen.getByTestId('chat-leave-draft')).toHaveTextContent('工作天數2');
    expect(calls.filter((c) => c.url.endsWith('/confirm'))).toHaveLength(0);
    await userEvent.click(screen.getByRole('button', { name: '確認提交' }));
    await screen.findByText('已記錄你的確認，正在處理提交；最終狀態請見任務進度。');
    const confirms = calls.filter((c) => c.url.endsWith('/confirm'));
    expect(confirms).toHaveLength(1);
    expect(JSON.parse(confirms[0]!.init.body as string)).toEqual({ version: 3, idempotencyKey: expect.any(String) });
    expect(calls.filter((c) => c.url === '/api/v1/chat')).toHaveLength(1);
    expect(calls.filter((c) => c.url === '/api/v1/agent-jobs' && c.init.method === 'POST')).toHaveLength(0);
  });

  it('restores the pending draft when reopening a conversation; failed confirmations retain the same key', async () => {
    const { calls } = stubFetch((url, init) => {
      if (url.startsWith('/api/v1/conversations?')) return json({ items: [{ id: 'c1', title: '請假對話' }], totalElements: 1 });
      if (url === '/api/v1/conversations/c1/messages') return json(messages);
      if (url === '/api/v1/agent-jobs?conversationId=c1&size=50') return json({ items: [pending], totalElements: 1 });
      if (url === `/api/v1/agent-jobs/${JOB}`) return json(pending);
      if (url === `/api/v1/agent-jobs/${JOB}/events`) return sseStream([], { hold: true });
      if (url.endsWith('/confirm') && init.method === 'POST') return problem(503, 'TEMPORARY_FAILURE', '暫時無法提交');
      return undefined;
    }, backgroundGets);
    renderApp(<ChatPage />, { identity: fakeIdentity(['EMPLOYEE']) });
    await userEvent.click(await screen.findByText('請假對話'));
    const button = await screen.findByRole('button', { name: '確認提交' });
    await userEvent.click(button);
    await screen.findByText(/暫時無法提交/);
    await userEvent.click(button);
    await waitFor(() => expect(calls.filter((c) => c.url.endsWith('/confirm'))).toHaveLength(2));
    const bodies = calls.filter((c) => c.url.endsWith('/confirm')).map((c) => JSON.parse(c.init.body as string) as { idempotencyKey: string });
    expect(bodies[0]!.idempotencyKey).toBe(bodies[1]!.idempotencyKey);
  });

  it('does not expose confirmation when the fresh job read is denied', async () => {
    stubFetch((url) => {
      if (url.startsWith('/api/v1/conversations?')) return json({ items: [{ id: 'c1', title: '請假對話' }], totalElements: 1 });
      if (url === '/api/v1/conversations/c1/messages') return json(messages);
      if (url === '/api/v1/agent-jobs?conversationId=c1&size=50') return json({ items: [pending], totalElements: 1 });
      if (url === `/api/v1/agent-jobs/${JOB}`) return problem(404, 'NOT_FOUND', '找不到任務');
      if (url === `/api/v1/agent-jobs/${JOB}/events`) return sseStream([], { hold: true });
      return undefined;
    }, backgroundGets);
    renderApp(<ChatPage />, { identity: fakeIdentity(['EMPLOYEE']) });
    await userEvent.click(await screen.findByText('請假對話'));
    await screen.findByText(/找不到任務/);
    expect(screen.queryByRole('button', { name: '確認提交' })).not.toBeInTheDocument();
  });
});
