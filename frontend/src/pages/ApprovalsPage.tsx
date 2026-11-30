import { Alert, Button, Card, Col, Descriptions, Input, Row, Segmented, Space, Table, Tag, Typography } from 'antd';
import { useRef, useState } from 'react';
import { Link } from 'react-router-dom';
import { api, ApiError, newIdempotencyKey } from '../api/client';
import type { Approval } from '../api/types';
import { AsyncView, EmptyState, errorText } from '../components/StateViews';
import { formatDateTime, statusColor } from '../components/format';
import { useApi } from '../hooks/useApi';

type Decision = 'APPROVE' | 'REJECT';

/**
 * Approve / reject one approval. One Idempotency-Key per (approval, version, decision, reason) so a double click or
 * a retried request is applied once, while an edited reason is a new request (the server refuses a reused key with
 * a different body); the buttons lock while a decision is in flight.
 */
export function DecisionButtons({ approval, onDecided }: { approval: Approval; onDecided: (a: Approval) => void }) {
  const [reason, setReason] = useState('');
  const [busy, setBusy] = useState<Decision | null>(null);
  const [error, setError] = useState<string | null>(null);
  const keys = useRef(new Map<string, string>());

  const decide = async (decision: Decision) => {
    if (busy) return;
    if (decision === 'REJECT' && !reason.trim()) {
      setError('A reason is required to reject.');
      return;
    }
    const k = JSON.stringify([approval.id, approval.version, decision, reason.trim()]);
    if (!keys.current.has(k)) keys.current.set(k, newIdempotencyKey());
    setBusy(decision);
    setError(null);
    try {
      const updated = await api<Approval>(`/api/v1/approvals/${approval.id}/decide`, {
        method: 'POST',
        idempotencyKey: keys.current.get(k),
        body: { decision, version: approval.version, ...(reason.trim() ? { reason: reason.trim() } : {}) },
      });
      onDecided(updated);
    } catch (e) {
      setError(
        e instanceof ApiError && e.errorCode === 'IDEMPOTENCY_KEY_REUSED'
          ? 'This decision was already sent with different details. Reload the approval and decide again.'
          : e instanceof ApiError && e.status === 409
            ? 'This approval changed meanwhile (already decided or a new version). Reload and review again.'
            : errorText(e),
      );
    } finally {
      setBusy(null);
    }
  };

  if (approval.status !== 'PENDING') return <Tag color={statusColor(approval.status)}>{approval.status}</Tag>;
  return (
    <Space orientation="vertical" style={{ width: '100%' }}>
      {error && <Alert type="error" role="alert" title={error} />}
      <Input.TextArea
        aria-label="Decision reason"
        placeholder="Reason (required to reject)"
        maxLength={500}
        rows={2}
        value={reason}
        onChange={(e) => setReason(e.target.value)}
        disabled={busy !== null}
      />
      <Space>
        <Button
          type="primary"
          onClick={() => void decide('APPROVE')}
          loading={busy === 'APPROVE'}
          disabled={busy !== null}
        >
          Approve
        </Button>
        <Button danger onClick={() => void decide('REJECT')} loading={busy === 'REJECT'} disabled={busy !== null}>
          Reject
        </Button>
      </Space>
    </Space>
  );
}

export default function ApprovalsPage() {
  type ListStatus = 'PENDING' | 'APPROVED' | 'REJECTED' | 'EXPIRED';
  const [status, setStatus] = useState<ListStatus>('PENDING');
  const list = useApi<Approval[]>(`/api/v1/approvals?status=${status}`);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [decided, setDecided] = useState<Approval | null>(null);
  const selected = list.data?.find((a) => a.id === selectedId) ?? null;
  const shown = decided && decided.id === selectedId ? decided : selected;

  return (
    <Row gutter={16}>
      <Col xs={24} lg={14}>
        <Card
          title="Approvals"
          extra={
            <Segmented<ListStatus>
              value={status}
              onChange={(v) => {
                setStatus(v);
                setSelectedId(null);
              }}
              options={['PENDING', 'APPROVED', 'REJECTED', 'EXPIRED']}
            />
          }
        >
          <AsyncView state={list} isEmpty={(l) => l.length === 0} emptyText={`No ${status.toLowerCase()} approvals`}>
            {(l) => (
              <Table<Approval>
                size="small"
                rowKey="id"
                dataSource={l}
                pagination={{ pageSize: 20 }}
                onRow={(a) => ({ onClick: () => setSelectedId(a.id), style: { cursor: 'pointer' } })}
                rowClassName={(a) => (a.id === selectedId ? 'ant-table-row-selected' : '')}
                columns={[
                  { title: 'Type', dataIndex: 'resourceType' },
                  { title: 'Summary', dataIndex: 'summary', ellipsis: true },
                  { title: 'Status', dataIndex: 'status', render: (s: string) => <Tag color={statusColor(s)}>{s}</Tag> },
                ]}
              />
            )}
          </AsyncView>
        </Card>
      </Col>
      <Col xs={24} lg={10}>
        <Card title="Detail">
          {!shown ? (
            <EmptyState description="Select an approval to review it" />
          ) : (
            <Space orientation="vertical" style={{ width: '100%' }}>
              <Descriptions column={1} size="small" bordered>
                <Descriptions.Item label="Type">{shown.resourceType}</Descriptions.Item>
                <Descriptions.Item label="Summary">
                  <Typography.Text style={{ whiteSpace: 'pre-wrap' }}>{shown.summary}</Typography.Text>
                </Descriptions.Item>
                <Descriptions.Item label="Resource version">{shown.resourceVersion}</Descriptions.Item>
                <Descriptions.Item label="Decided">{formatDateTime(shown.decisionAt)}</Descriptions.Item>
                {shown.resourceType === 'REPORT' && (
                  <Descriptions.Item label="Report">
                    <Link to={`/reports?report=${shown.resourceId}`}>Open report (KPIs and charts)</Link>
                  </Descriptions.Item>
                )}
              </Descriptions>
              <DecisionButtons
                key={`${shown.id}:${shown.version}`}
                approval={shown}
                onDecided={(a) => {
                  setDecided(a);
                  list.reload();
                }}
              />
            </Space>
          )}
        </Card>
      </Col>
    </Row>
  );
}
