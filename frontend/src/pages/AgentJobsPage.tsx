import { Alert, Badge, Button, Card, Col, Descriptions, Popconfirm, Row, Select, Space, Table, Tag, Timeline, Typography } from 'antd';
import { useCallback, useEffect, useState } from 'react';
import { useSearchParams } from 'react-router-dom';
import { api, ApiError, type Page } from '../api/client';
import { streamSse, type SseEvent } from '../api/sse';
import { ACTIVE_JOB_STATUSES, type AgentJob, type JobStatus } from '../api/types';
import { AsyncView, EmptyState, errorText } from '../components/StateViews';
import { formatDateTime, statusColor } from '../components/format';
import { useApi } from '../hooks/useApi';

type LiveState = 'connecting' | 'live' | 'reconnecting' | 'paused' | 'stopped' | 'closed' | 'failed';

const WAITING: JobStatus[] = ['WAITING_USER_CONFIRMATION', 'WAITING_APPROVAL'];
/** While a job waits for a person the stream is closed; its state is polled, starting this often ... */
export const PAUSE_POLL_MS = 5000;
/** ... backing off to at most this factor of the start interval (a wait can last days, review). */
const PAUSE_BACKOFF_MAX = 8;
/** Polling stops this long after the wait expired without any change (the server expires the job before that). */
const PAUSE_EXPIRY_GRACE_MS = 5 * 60_000;

/**
 * Next poll delay while paused: doubles up to the cap, but never sleeps past the wait's expiry, so the expiry is
 * noticed promptly; null once the wait expired long ago (stop polling, the user reloads the job).
 */
export function nextPauseDelay(previous: number | null, base: number, waitExpiresAt: string | null | undefined, now: number): number | null {
  const delay = previous === null ? base : Math.min(previous * 2, base * PAUSE_BACKOFF_MAX);
  const expires = waitExpiresAt ? Date.parse(waitExpiresAt) : NaN;
  if (Number.isNaN(expires)) return delay;
  if (now > expires + PAUSE_EXPIRY_GRACE_MS) return null;
  return now < expires ? Math.max(base, Math.min(delay, expires - now + base)) : delay;
}

function describe(e: SseEvent): string {
  const d = e.data;
  switch (e.event) {
    case 'request_started':
      return 'Started';
    case 'tool_started':
      return `Tool ${String(d.safeToolName)} started`;
    case 'tool_completed':
      return `Tool finished (${d.success ? 'ok' : 'failed'}, ${String(d.durationMs)} ms)`;
    case 'approval_required':
      return `Waiting: ${String(d.kind)} — ${String(d.summary ?? '')}`;
    case 'answer_delta':
      return String(d.text ?? '');
    case 'usage':
      return `Model ${String(d.modelId)} · ${String(d.tokenCount)} tokens`;
    case 'completed':
      return `Completed${d.outcome ? `: ${String(d.outcome)}` : ''}`;
    case 'error':
      return `${String(d.errorCode)}: ${String(d.safeMessage ?? '')}`;
    default:
      return e.event;
  }
}

/**
 * Live progress of one job over SSE (Last-Event-ID resume after a dropped connection). The server closes the
 * stream after `approval_required` (HITL pause, ADR-017): the view then shows "paused", polls the job state, and
 * resumes the stream after the last event once the job is no longer waiting (e.g. another user approved it).
 */
export function JobEvents({
  jobId,
  onTerminal,
  onPaused,
  pausePollMs = PAUSE_POLL_MS,
}: {
  jobId: string;
  onTerminal: () => void;
  onPaused?: () => void;
  pausePollMs?: number;
}) {
  const [events, setEvents] = useState<SseEvent[]>([]);
  const [live, setLive] = useState<LiveState>('connecting');
  const [error, setError] = useState<string | null>(null);

  useEffect(() => {
    // the component is keyed by job id, so the initial state is already "connecting / no events"
    const ctrl = new AbortController();
    let lastId = 0;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const fail = (e: unknown) => {
      if (ctrl.signal.aborted) return;
      setLive('failed');
      setError(errorText(e));
    };
    // the job as read right at the pause (no delay, review R2-1): a later change (a decision, a new wait) resumes
    // the stream even if the job is waiting again; a status outside WAITING always resumes it
    let pausedAt: string | undefined;
    let baselined = false;
    let delay: number | null = null;
    let expiresAt: string | null | undefined;
    let lastType: string | undefined;
    const pollWhilePaused = (afterError = false) => {
      let wait = 0;
      // only the very first read after the pause is immediate; a failed read always backs off (review R3-1)
      if (baselined || afterError) {
        delay = nextPauseDelay(delay, pausePollMs, expiresAt, Date.now());
        if (delay === null) {
          setLive('stopped');
          return;
        }
        wait = delay;
      }
      timer = setTimeout(() => {
        api<AgentJob>(`/api/v1/agent-jobs/${jobId}`, { signal: ctrl.signal })
          .then((j) => {
            if (ctrl.signal.aborted) return;
            expiresAt = j.waitExpiresAt;
            if (!baselined) {
              baselined = true;
              pausedAt = j.updatedAt;
            }
            if (WAITING.includes(j.status) && j.updatedAt === pausedAt) pollWhilePaused();
            else {
              setLive('connecting');
              follow();
            }
          })
          .catch((e: unknown) => {
            if (ctrl.signal.aborted) return;
            // a permission / not-found answer is final (fail closed); a network blip is polled again
            if (e instanceof ApiError && e.status >= 400 && e.status < 500) fail(e);
            else pollWhilePaused(true);
          });
      }, wait);
    };
    const follow = () => {
      let opened = false;
      streamSse(`/api/v1/agent-jobs/${jobId}/events`, {
        signal: ctrl.signal,
        reconnect: true,
        lastEventId: lastId,
        lastEventType: lastType,
        onEvent: (e) => {
          if (!opened) {
            opened = true;
            setLive('live');
          }
          lastId = e.id;
          lastType = e.event;
          setEvents((all) => [...all, e]);
        },
        onRetry: () => setLive('reconnecting'),
        onReconnect: () => setLive('live'),
      })
        .then((end) => {
          if (ctrl.signal.aborted) return;
          if (end === 'paused') {
            setLive('paused');
            onPaused?.();
            baselined = false;
            delay = null;
            pollWhilePaused();
          } else {
            setLive('closed');
            onTerminal();
          }
        })
        .catch(fail);
    };
    follow();
    return () => {
      clearTimeout(timer);
      ctrl.abort();
    };
  }, [jobId, onTerminal, onPaused, pausePollMs]);

  const badge: Record<LiveState, 'processing' | 'success' | 'warning' | 'default' | 'error'> = {
    connecting: 'processing',
    live: 'success',
    reconnecting: 'warning',
    paused: 'warning',
    stopped: 'default',
    closed: 'default',
    failed: 'error',
  };
  return (
    <Card size="small" title={<Badge status={badge[live]} text={`Live events: ${live}`} />} data-testid="job-events">
      {error && <Alert type="warning" title={error} style={{ marginBottom: 8 }} />}
      {live === 'paused' && (
        <Typography.Paragraph type="secondary">Waiting for a person; live updates resume after the decision.</Typography.Paragraph>
      )}
      {live === 'stopped' && (
        <Typography.Paragraph type="secondary">The wait has expired; reload the job to see its current state.</Typography.Paragraph>
      )}
      {events.length === 0 ? (
        <Typography.Text type="secondary">No events yet</Typography.Text>
      ) : (
        <Timeline
          items={events.map((e) => ({
            key: e.id,
            color: e.event === 'error' ? 'red' : e.event === 'completed' ? 'green' : 'blue',
            content: (
              <span>
                <Typography.Text type="secondary">#{e.id} </Typography.Text>
                {describe(e)}
              </span>
            ),
          }))}
        />
      )}
    </Card>
  );
}

function JobDetail({ jobId, onChanged }: { jobId: string; onChanged: () => void }) {
  const job = useApi<AgentJob>(`/api/v1/agent-jobs/${jobId}`);
  const [cancelError, setCancelError] = useState<string | null>(null);
  const reloadJob = job.reload;
  const refresh = useCallback(() => {
    reloadJob();
    onChanged();
  }, [reloadJob, onChanged]);

  return (
    <AsyncView state={job}>
      {(j) => (
        <Space orientation="vertical" style={{ width: '100%' }}>
          <Card
            size="small"
            title="Task"
            extra={
              ACTIVE_JOB_STATUSES.includes(j.status) && (
                <Popconfirm
                  title="Cancel this task?"
                  onConfirm={() =>
                    void api(`/api/v1/agent-jobs/${j.id}/cancel`, { method: 'POST' })
                      .then(() => {
                        job.reload();
                        onChanged();
                      })
                      .catch((e: unknown) => setCancelError(errorText(e)))
                  }
                >
                  <Button size="small" danger>
                    Cancel
                  </Button>
                </Popconfirm>
              )
            }
          >
            {cancelError && <Alert type="error" title={cancelError} style={{ marginBottom: 8 }} />}
            <Descriptions column={1} size="small">
              <Descriptions.Item label="State">
                <Tag color={statusColor(j.status)}>{j.status}</Tag>
              </Descriptions.Item>
              <Descriptions.Item label="Type">{j.jobType}</Descriptions.Item>
              <Descriptions.Item label="Intent">{j.intent ?? '—'}</Descriptions.Item>
              <Descriptions.Item label="Error">{j.errorCode ? <Tag color="red">{j.errorCode}</Tag> : '—'}</Descriptions.Item>
              <Descriptions.Item label="Trace ID">
                {j.traceId ? <Typography.Text code copyable>{j.traceId}</Typography.Text> : '—'}
              </Descriptions.Item>
              <Descriptions.Item label="Waiting until">{formatDateTime(j.waitExpiresAt)}</Descriptions.Item>
              <Descriptions.Item label="Created">{formatDateTime(j.createdAt)}</Descriptions.Item>
              <Descriptions.Item label="Updated">{formatDateTime(j.updatedAt)}</Descriptions.Item>
            </Descriptions>
          </Card>
          <JobEvents jobId={j.id} onTerminal={refresh} onPaused={refresh} />
        </Space>
      )}
    </AsyncView>
  );
}

export default function AgentJobsPage() {
  const [params, setParams] = useSearchParams();
  const [filter, setFilter] = useState<'ACTIVE' | JobStatus | 'ALL'>('ALL');
  const query =
    filter === 'ALL' ? '' : filter === 'ACTIVE' ? ACTIVE_JOB_STATUSES.map((s) => `status=${s}&`).join('') : `status=${filter}&`;
  const jobs = useApi<Page<AgentJob>>(`/api/v1/agent-jobs?${query}size=50`, 15000);
  const selected = params.get('job');

  return (
    <Row gutter={16}>
      <Col xs={24} lg={13}>
        <Card
          title="Agent tasks"
          extra={
            <Select
              aria-label="Status filter"
              style={{ width: 200 }}
              value={filter}
              onChange={setFilter}
              options={[
                { value: 'ALL', label: 'All' },
                { value: 'ACTIVE', label: 'Active' },
                ...(['SUCCEEDED', 'FAILED', 'CANCELLED', 'EXPIRED'] as const).map((s) => ({ value: s, label: s })),
              ]}
            />
          }
        >
          <AsyncView state={jobs} isEmpty={(p) => p.items.length === 0} emptyText="No agent tasks">
            {(p) => (
              <Table<AgentJob>
                size="small"
                rowKey="id"
                dataSource={p.items}
                pagination={false}
                onRow={(j) => ({ onClick: () => setParams({ job: j.id }), style: { cursor: 'pointer' } })}
                rowClassName={(j) => (j.id === selected ? 'ant-table-row-selected' : '')}
                columns={[
                  { title: 'Intent', render: (_, j) => j.intent ?? j.jobType },
                  { title: 'State', dataIndex: 'status', render: (s: string) => <Tag color={statusColor(s)}>{s}</Tag> },
                  { title: 'Error', dataIndex: 'errorCode', render: (e: string | null) => e ?? '' },
                  { title: 'Created', dataIndex: 'createdAt', render: formatDateTime },
                ]}
              />
            )}
          </AsyncView>
        </Card>
      </Col>
      <Col xs={24} lg={11}>
        {selected ? (
          <JobDetail key={selected} jobId={selected} onChanged={jobs.reload} />
        ) : (
          <EmptyState description="Select a task to see its live progress" />
        )}
      </Col>
    </Row>
  );
}
