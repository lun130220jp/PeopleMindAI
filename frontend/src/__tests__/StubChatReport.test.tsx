import { screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import type { AgentJob } from '../api/types';
import ChatPage from '../pages/chat/ChatPage';
import { fakeIdentity, json, renderApp, sse, sseStream, stubFetch } from '../test/utils';
import { backgroundGets } from './common';

const JOB = 'c23264b8-d48f-44b7-bba5-dbc11b8c1d7b';
const REPORT = '88b846ea-282a-44f1-a71f-65fb129278cd';
const running: AgentJob = {
  id: JOB, jobType: 'REPORT_AGENT', intent: 'REPORT_GENERATION', status: 'RUNNING', result: null,
  resultRef: null, errorCode: null, traceId: null, waitExpiresAt: null,
  createdAt: '2026-11-29T00:00:00Z', updatedAt: '2026-11-29T00:00:00Z',
};

function stubReportChat(job: AgentJob, message: string) {
  return stubFetch((url) => {
    if (url.startsWith('/api/v1/conversations?')) return json({ items: [], totalElements: 0 });
    if (url === '/api/v1/chat') return sseStream([
      sse(1, 'request_started', { conversationId: 'c1' }),
      sse(2, 'completed', { conversationId: 'c1', jobId: JOB, outcome: 'AGENT_JOB_CREATED' }),
    ]);
    if (url === '/api/v1/conversations/c1/messages') return json([
      { id: 'u1', role: 'USER', content: message, hidden: false, citations: [] },
    ]);
    if (url === '/api/v1/agent-jobs?conversationId=c1&size=50') return json({ items: [job], totalElements: 1 });
    if (url === `/api/v1/agent-jobs/${JOB}`) return json(job);
    return undefined;
  }, backgroundGets);
}

describe('Chat report integration with stub HTTP responses', () => {
  it('shows a running report draft after the approval pause, without leave or self-approval controls', async () => {
    const message = 'generate 2026-10 hr report';
    const answer = 'HR 月報 2026-10（第 1 版）已通過數字核對，正等待獨立 HR Manager 審批；批准後才會發布。';
    let paused = false;
    const waiting: AgentJob = { ...running, status: 'WAITING_APPROVAL', result: {
      intent: 'REPORT_GENERATION', status: 'WAITING_APPROVAL', message: answer,
      data: { kind: 'REPORT_STATUS', reportId: REPORT, status: 'WAITING_APPROVAL', period: '2026-10', scopeType: 'TENANT', versionNumber: 1 },
    } };
    const { calls } = stubFetch((url) => {
      if (url.startsWith('/api/v1/conversations?')) return json({ items: [], totalElements: 0 });
      if (url === '/api/v1/chat') return sseStream([
        sse(1, 'request_started', { conversationId: 'c1' }),
        sse(2, 'completed', { conversationId: 'c1', jobId: JOB, outcome: 'AGENT_JOB_CREATED' }),
      ]);
      if (url === '/api/v1/conversations/c1/messages') return json([]);
      if (url === '/api/v1/agent-jobs?conversationId=c1&size=50') return json({ items: [running], totalElements: 1 });
      if (url === `/api/v1/agent-jobs/${JOB}`) return json(paused ? waiting : running);
      if (url === `/api/v1/agent-jobs/${JOB}/events`) {
        paused = true;
        return sseStream([sse(1, 'approval_required', { kind: 'REPORT_APPROVAL', resourceId: REPORT })]);
      }
      return undefined;
    }, backgroundGets);
    renderApp(<ChatPage />, { identity: fakeIdentity(['HR_MANAGER']) });
    await userEvent.type(screen.getByLabelText('Message'), message);
    await userEvent.click(screen.getByRole('button', { name: /send/i }));
    expect(await screen.findByText(answer)).toBeInTheDocument();
    expect(screen.getByRole('link', { name: '查看報告草稿及結果' })).toHaveAttribute('href', `/reports?report=${REPORT}`);
    expect(screen.getByText('報告須由獲指派的獨立 HR Manager 審批，建立者不能自行批准。')).toBeInTheDocument();
    expect(screen.queryByRole('button', { name: /確認提交|批准|發布/ })).not.toBeInTheDocument();
    expect(calls.filter((c) => c.init.method === 'POST').map((c) => c.url)).toEqual(['/api/v1/chat']);
  });

  it('displays a completed report status and a link to the authorized report view', async () => {
    const message = `查詢報告 ${REPORT} 狀態`;
    const answer = 'HR 月報 2026-10 目前狀態：已發布。';
    const { calls } = stubReportChat({ ...running, intent: 'REPORT_STATUS', status: 'SUCCEEDED', result: {
      intent: 'REPORT_STATUS', status: 'COMPLETED', message: answer,
      data: { kind: 'REPORT_STATUS', reportId: REPORT, status: 'PUBLISHED' },
    } }, message);
    renderApp(<ChatPage />, { identity: fakeIdentity(['HR_MANAGER']) });
    await userEvent.type(screen.getByLabelText('Message'), message);
    await userEvent.click(screen.getByRole('button', { name: /send/i }));
    expect(await screen.findByText(answer)).toBeInTheDocument();
    expect(screen.getByRole('link', { name: '查看報告草稿及結果' })).toHaveAttribute('href', `/reports?report=${REPORT}`);
    expect(calls.some((c) => c.url.endsWith('/events'))).toBe(false);
  });

  it.each([
    ['generate 2026-12 hr report', '只可以為已完結的月份生成 HR 月報，請選擇上一個月或更早的月份。', 'PERIOD'],
    ['生成 2026-10 IT 部門 HR 月報', '聊天目前只支援整間公司的 HR 月報。部門月報請到「報告」頁面選擇你有權限的部門後生成。', 'REPORT_SCOPE'],
  ])('shows clarification for %s without a report or leave confirmation', async (message, answer, missing) => {
    stubReportChat({ ...running, status: 'SUCCEEDED', result: {
      intent: 'REPORT_GENERATION', status: 'CLARIFICATION_REQUIRED', message: answer,
      data: { kind: 'CLARIFICATION', missing: [missing] },
    } }, message);
    renderApp(<ChatPage />, { identity: fakeIdentity(['HR_MANAGER']) });
    await userEvent.type(screen.getByLabelText('Message'), message);
    await userEvent.click(screen.getByRole('button', { name: /send/i }));
    expect(await screen.findByText(answer)).toBeInTheDocument();
    expect(screen.queryByRole('link', { name: '查看報告草稿及結果' })).not.toBeInTheDocument();
    expect(screen.queryByRole('button', { name: '確認提交' })).not.toBeInTheDocument();
  });

  it('shows report permission denials and does not create another job from the browser', async () => {
    const { calls } = stubFetch((url) => {
      if (url.startsWith('/api/v1/conversations?')) return json({ items: [], totalElements: 0 });
      if (url === '/api/v1/chat') return sseStream([
        sse(1, 'request_started', { conversationId: 'c1' }),
        sse(2, 'error', { errorCode: 'REPORT_NOT_PERMITTED', safeMessage: '你沒有權限生成 HR 報告。' }),
      ]);
      if (url.startsWith('/api/v1/agent-jobs?')) return json({ items: [], totalElements: 0 });
      return undefined;
    }, backgroundGets);
    renderApp(<ChatPage />, { identity: fakeIdentity(['EMPLOYEE']) });
    await userEvent.type(screen.getByLabelText('Message'), 'generate 2026-10 hr report');
    await userEvent.click(screen.getByRole('button', { name: /send/i }));
    expect(await screen.findByText('你沒有權限生成 HR 報告。')).toBeInTheDocument();
    expect(calls.filter((c) => c.init.method === 'POST').map((c) => c.url)).toEqual(['/api/v1/chat']);
  });
});
