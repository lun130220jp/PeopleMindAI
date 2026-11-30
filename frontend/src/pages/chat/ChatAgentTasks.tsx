import { Alert, Button, Card, Descriptions, Space, Typography } from 'antd';
import { useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { api, newIdempotencyKey, type Page } from '../../api/client';
import { ACTIVE_JOB_STATUSES, type AgentJob } from '../../api/types';
import { errorText } from '../../components/StateViews';
import { useApi } from '../../hooks/useApi';
import { JobEvents } from '../AgentJobsPage';

function object(value: unknown): Record<string, unknown> | null {
  return value !== null && typeof value === 'object' && !Array.isArray(value)
    ? value as Record<string, unknown> : null;
}

interface ConfirmableDraft {
  id: string;
  version: number;
  startDate: string;
  endDate: string;
  workingDays: number;
}

function readDraft(value: Record<string, unknown> | null): ConfirmableDraft | null {
  if (value?.kind !== 'LEAVE_DRAFT' || value.leaveType !== 'ANNUAL'
    || typeof value.draftId !== 'string' || !/^[0-9a-f-]{36}$/i.test(value.draftId)
    || typeof value.draftVersion !== 'number' || !Number.isSafeInteger(value.draftVersion) || value.draftVersion < 0
    || typeof value.startDate !== 'string' || typeof value.endDate !== 'string'
    || !/^\d{4}-\d{2}-\d{2}$/.test(value.startDate) || !/^\d{4}-\d{2}-\d{2}$/.test(value.endDate)
    || typeof value.workingDays !== 'number' || !Number.isSafeInteger(value.workingDays) || value.workingDays < 1) return null;
  return { id: value.draftId, version: value.draftVersion, startDate: value.startDate,
    endDate: value.endDate, workingDays: value.workingDays };
}

function ChatAgentTask({ initial }: { initial: AgentJob }) {
  const job = useApi<AgentJob>(`/api/v1/agent-jobs/${initial.id}`);
  // A failed read must not keep displaying an older draft or its confirmation button.
  const current = job.error || job.loading ? null : job.data;
  const result = object(current?.result);
  const data = object(result?.data);
  const reportTask = initial.jobType === 'REPORT_AGENT';
  const reportId = data?.kind === 'REPORT_STATUS' && typeof data.reportId === 'string'
    && /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i.test(data.reportId)
    ? data.reportId : null;
  // Spring verifies pending results against its business records before storing/exposing them (AgentResultVerifier).
  // Require a successful fresh job read, then send only its draft id/version to the existing confirmation API.
  const validDraft = !reportTask && current?.status === 'WAITING_USER_CONFIRMATION' ? readDraft(data) : null;
  const [key] = useState(newIdempotencyKey);
  const [busy, setBusy] = useState(false);
  const [submitted, setSubmitted] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const sending = useRef(false);
  const refresh = job.reload;

  const confirm = async () => {
    if (!validDraft || submitted || sending.current) return;
    sending.current = true;
    setBusy(true);
    setError(null);
    try {
      await api(`/api/v1/hr/leave-drafts/${validDraft.id}/confirm`, {
        method: 'POST', body: { version: validDraft.version, idempotencyKey: key },
      });
      setSubmitted(true);
      refresh();
    } catch (e) {
      setError(errorText(e));
    } finally {
      sending.current = false;
      setBusy(false);
    }
  };

  return (
    <Card size="small" title={reportTask ? 'HR 報告任務' : 'HR 請假任務'} data-testid="chat-agent-task" style={{ marginBottom: 12 }}>
      <Space orientation="vertical" style={{ width: '100%' }}>
        <Link to={`/agent-jobs?job=${initial.id}`}>查看任務詳情</Link>
        {job.error !== null && <Alert type="error" title={errorText(job.error)} />}
        {typeof result?.message === 'string' && (
          <Typography.Paragraph style={{ whiteSpace: 'pre-wrap', marginBottom: 0 }}>{result.message}</Typography.Paragraph>
        )}
        {reportTask && reportId && <Link to={`/reports?report=${reportId}`}>查看報告草稿及結果</Link>}
        {reportTask && current?.status === 'WAITING_APPROVAL' && (
          <Typography.Paragraph>報告須由獲指派的獨立 HR Manager 審批，建立者不能自行批准。</Typography.Paragraph>
        )}
        {current?.errorCode && <Alert type="error" title={`助理任務未完成：${current.errorCode}`} />}
        {validDraft && !submitted && (
          <Card size="small" title="年假草稿：請確認" data-testid="chat-leave-draft">
            <Descriptions size="small" column={1}>
              <Descriptions.Item label="開始日期">{validDraft.startDate}</Descriptions.Item>
              <Descriptions.Item label="結束日期">{validDraft.endDate}</Descriptions.Item>
              <Descriptions.Item label="工作天數">{validDraft.workingDays}</Descriptions.Item>
            </Descriptions>
            <Typography.Paragraph>確認後才會提交申請並預留假期，之後仍需直屬經理審批。</Typography.Paragraph>
            <Button type="primary" loading={busy} onClick={() => void confirm()}>確認提交</Button>
          </Card>
        )}
        {submitted && <Alert type="info" title="已記錄你的確認，正在處理提交；最終狀態請見任務進度。" />}
        {error && <Alert type="error" title={error} />}
        {current && ACTIVE_JOB_STATUSES.includes(current.status) && (
          <JobEvents jobId={initial.id} onTerminal={refresh} onPaused={refresh} />
        )}
      </Space>
    </Card>
  );
}

/** Jobs are loaded by conversation so refreshes and reopening the chat retain the real workflow. */
export default function ChatAgentTasks({ conversationId }: { conversationId: string }) {
  const jobs = useApi<Page<AgentJob>>(`/api/v1/agent-jobs?conversationId=${conversationId}&size=50`);
  return (
    <div aria-label="助理任務進度">
      {jobs.error !== null && <Alert type="error" title={errorText(jobs.error)} />}
      {jobs.data?.items.map((j) => <ChatAgentTask key={j.id} initial={j} />)}
    </div>
  );
}
