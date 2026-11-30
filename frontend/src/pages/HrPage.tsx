import { Alert, Button, Card, Col, DatePicker, Descriptions, Form, Popconfirm, Row, Space, Statistic, Table, Tag } from 'antd';
import dayjs, { type Dayjs } from 'dayjs';
import { useState } from 'react';
import { api, newIdempotencyKey, type Page } from '../api/client';
import type { LeaveBalance, LeaveRequest, LeaveValidation } from '../api/types';
import { AsyncView, errorText } from '../components/StateViews';
import { statusColor } from '../components/format';
import { useApi } from '../hooks/useApi';

/**
 * HR Assistant: balance, a two-step leave application (draft, then explicit confirmation by the
 * employee; the LLM is never involved in the decision) and the request history.
 */
export default function HrPage() {
  const balance = useApi<LeaveBalance>(`/api/v1/hr/leave-balances/me?year=${dayjs().year()}`);
  const history = useApi<Page<LeaveRequest>>('/api/v1/hr/leave-requests?scope=mine&size=50');
  const [range, setRange] = useState<[Dayjs, Dayjs] | null>(null);
  const [validation, setValidation] = useState<LeaveValidation | null>(null);
  const [draft, setDraft] = useState<LeaveRequest | null>(null);
  const [confirmKey, setConfirmKey] = useState<string | null>(null);
  const [busy, setBusy] = useState<'validate' | 'draft' | 'confirm' | null>(null);
  const [error, setError] = useState<string | null>(null);
  const [success, setSuccess] = useState<string | null>(null);

  const input = () =>
    range && { leaveType: 'ANNUAL', startDate: range[0].format('YYYY-MM-DD'), endDate: range[1].format('YYYY-MM-DD') };

  const run = async (kind: 'validate' | 'draft' | 'confirm', fn: () => Promise<void>) => {
    setBusy(kind);
    setError(null);
    setSuccess(null);
    try {
      await fn();
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(null);
    }
  };

  const validate = () =>
    run('validate', async () => {
      setValidation(await api<LeaveValidation>('/api/v1/hr/leave-requests/validate', { method: 'POST', body: input() }));
    });

  const createDraft = () =>
    run('draft', async () => {
      const d = await api<LeaveRequest>('/api/v1/hr/leave-drafts', { method: 'POST', body: input() });
      setDraft(d);
      setConfirmKey(newIdempotencyKey()); // one key per draft: a double click cannot submit twice
    });

  const confirm = () =>
    run('confirm', async () => {
      if (!draft || !confirmKey) return;
      const res = await api<{ requestId?: string; status?: string; jobId?: string }>(
        `/api/v1/hr/leave-drafts/${draft.id}/confirm`,
        { method: 'POST', body: { version: draft.version, idempotencyKey: confirmKey } },
      );
      setSuccess(
        res.status === 'PENDING_APPROVAL'
          ? 'Leave request submitted. Your manager has been notified.'
          : `Leave request ${res.status ?? 'submitted'}.`,
      );
      setDraft(null);
      setValidation(null);
      setRange(null);
      balance.reload();
      history.reload();
    });

  const cancel = (r: LeaveRequest) =>
    run('confirm', async () => {
      await api(`/api/v1/hr/leave-requests/${r.id}/cancel`, { method: 'POST', body: { version: r.version } });
      setSuccess('Leave request cancelled.');
      balance.reload();
      history.reload();
    });

  return (
    <Space orientation="vertical" size="large" style={{ width: '100%' }}>
      <Card title="Leave balance">
        <AsyncView state={balance}>
          {(b) => (
            <Row gutter={16}>
              <Col xs={12} md={6}>
                <Statistic title={`Entitlement ${b.year}`} value={b.entitlementDays} suffix="days" />
              </Col>
              <Col xs={12} md={6}>
                <Statistic title="Approved" value={b.approvedDays} suffix="days" />
              </Col>
              <Col xs={12} md={6}>
                <Statistic title="Pending (reserved)" value={b.reservedDays} suffix="days" />
              </Col>
              <Col xs={12} md={6}>
                <Statistic title="Available" value={b.availableDays} suffix="days" data-testid="available-days" />
              </Col>
            </Row>
          )}
        </AsyncView>
      </Card>

      <Card title="Apply for annual leave">
        {error && <Alert type="error" role="alert" title={error} style={{ marginBottom: 12 }} />}
        {success && <Alert type="success" title={success} style={{ marginBottom: 12 }} />}
        <Form layout="inline" style={{ rowGap: 8 }}>
          <Form.Item label="Dates">
            <DatePicker.RangePicker
              value={range}
              onChange={(v) => {
                setRange(v && v[0] && v[1] ? [v[0], v[1]] : null);
                setValidation(null);
                setDraft(null);
              }}
              disabled={draft !== null}
            />
          </Form.Item>
          <Button onClick={() => void validate()} disabled={!range || draft !== null} loading={busy === 'validate'}>
            Check
          </Button>
          <Button
            type="primary"
            onClick={() => void createDraft()}
            disabled={!range || draft !== null || validation?.valid === false}
            loading={busy === 'draft'}
          >
            Create draft
          </Button>
        </Form>
        {validation && (
          <Descriptions size="small" column={3} style={{ marginTop: 16 }} bordered>
            <Descriptions.Item label="Working days">{validation.workingDays}</Descriptions.Item>
            <Descriptions.Item label="Available">{validation.availableDays ?? '—'}</Descriptions.Item>
            <Descriptions.Item label="Remaining after">{validation.remainingDaysAfter ?? '—'}</Descriptions.Item>
            {validation.violations.length > 0 && (
              <Descriptions.Item label="Problems" span={3}>
                {validation.violations.map((v) => (
                  <Tag key={v} color="red">
                    {v}
                  </Tag>
                ))}
              </Descriptions.Item>
            )}
          </Descriptions>
        )}
        {draft && (
          <Card type="inner" title="Draft — please confirm" style={{ marginTop: 16 }} data-testid="leave-draft">
            <Descriptions size="small" column={2}>
              <Descriptions.Item label="Type">{draft.leaveType}</Descriptions.Item>
              <Descriptions.Item label="Working days">{draft.workingDays}</Descriptions.Item>
              <Descriptions.Item label="From">{draft.startDate}</Descriptions.Item>
              <Descriptions.Item label="To">{draft.endDate}</Descriptions.Item>
            </Descriptions>
            <Space>
              <Button type="primary" onClick={() => void confirm()} loading={busy === 'confirm'}>
                Confirm and submit
              </Button>
              <Button onClick={() => setDraft(null)} disabled={busy === 'confirm'}>
                Discard
              </Button>
            </Space>
          </Card>
        )}
      </Card>

      <Card title="My leave requests">
        <AsyncView state={history} isEmpty={(p) => p.items.length === 0} emptyText="No leave requests yet">
          {(p) => (
            <Table<LeaveRequest>
              size="small"
              rowKey="id"
              dataSource={p.items}
              pagination={false}
              columns={[
                { title: 'From', dataIndex: 'startDate' },
                { title: 'To', dataIndex: 'endDate' },
                { title: 'Days', dataIndex: 'workingDays' },
                { title: 'Status', dataIndex: 'status', render: (s: string) => <Tag color={statusColor(s)}>{s}</Tag> },
                { title: 'Reason', dataIndex: 'decisionReason', render: (r: string | null) => r ?? '—' },
                {
                  title: '',
                  render: (_, r) =>
                    r.status === 'PENDING_APPROVAL' && (
                      <Popconfirm title="Cancel this leave request?" onConfirm={() => void cancel(r)}>
                        <Button size="small">Cancel</Button>
                      </Popconfirm>
                    ),
                },
              ]}
            />
          )}
        </AsyncView>
      </Card>
    </Space>
  );
}
