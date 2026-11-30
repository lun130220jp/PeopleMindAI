import { Card, Col, Input, Row, Select, Space, Statistic, Table, Tag, Typography } from 'antd';
import { useState } from 'react';
import type { Page } from '../../api/client';
import type { AuditLog, AuditSummary } from '../../api/types';
import { AsyncView } from '../../components/StateViews';
import { formatDateTime } from '../../components/format';
import { useApi } from '../../hooks/useApi';

const RESULT_COLOR: Record<string, string> = { SUCCESS: 'green', DENIED: 'orange', FAILURE: 'red' };

export default function AuditTab() {
  const summary = useApi<AuditSummary>('/api/v1/audit-logs/summary?days=7');
  const [result, setResult] = useState<string>('');
  const [action, setAction] = useState('');
  const [applied, setApplied] = useState('');
  const q = new URLSearchParams({ size: '50' });
  if (result) q.set('result', result);
  if (applied) q.set('action', applied);
  const logs = useApi<Page<AuditLog>>(`/api/v1/audit-logs?${q.toString()}`);

  return (
    <Space orientation="vertical" size="large" style={{ width: '100%' }}>
      <AsyncView state={summary}>
        {(s) => (
          <Row gutter={16}>
            <Col xs={12} md={6}>
              <Card size="small">
                <Statistic title={`Events (last ${s.days} days)`} value={s.total} />
              </Card>
            </Col>
            {['SUCCESS', 'DENIED', 'FAILURE'].map((r) => (
              <Col key={r} xs={12} md={6}>
                <Card size="small">
                  <Statistic title={r} value={s.byResult[r] ?? 0} />
                </Card>
              </Col>
            ))}
            <Col span={24} style={{ marginTop: 12 }}>
              <Typography.Text type="secondary">Top actions: </Typography.Text>
              {s.topActions.map((a) => (
                <Tag key={`${a.action}:${a.result}`} color={RESULT_COLOR[a.result]}>
                  {a.action} · {a.count}
                </Tag>
              ))}
            </Col>
          </Row>
        )}
      </AsyncView>
      <Space wrap>
        <Select
          aria-label="Result filter"
          style={{ width: 160 }}
          value={result}
          onChange={setResult}
          options={[
            { value: '', label: 'All results' },
            { value: 'SUCCESS', label: 'SUCCESS' },
            { value: 'DENIED', label: 'DENIED' },
            { value: 'FAILURE', label: 'FAILURE' },
          ]}
        />
        <Input.Search
          aria-label="Action filter"
          placeholder="Action, e.g. AUTH_LOGIN"
          allowClear
          value={action}
          onChange={(e) => setAction(e.target.value.toUpperCase())}
          onSearch={(v) => setApplied(v.trim().toUpperCase())}
          style={{ width: 260 }}
        />
      </Space>
      <AsyncView state={logs} isEmpty={(p) => p.items.length === 0} emptyText="No audit events match">
        {(p) => (
          <Table<AuditLog>
            size="small"
            rowKey="id"
            dataSource={p.items}
            pagination={false}
            columns={[
              { title: 'Time', dataIndex: 'createdAt', render: formatDateTime },
              { title: 'Actor', dataIndex: 'actorType' },
              { title: 'Action', dataIndex: 'action' },
              { title: 'Resource', render: (_, l) => l.resourceType ?? '—' },
              { title: 'Result', dataIndex: 'result', render: (r: string) => <Tag color={RESULT_COLOR[r]}>{r}</Tag> },
              { title: 'Error', dataIndex: 'errorCode', render: (e: string | null) => e ?? '' },
              {
                title: 'Trace',
                dataIndex: 'traceId',
                render: (t: string | null) => (t ? <Typography.Text code copyable={{ text: t }}>{t.slice(0, 8)}</Typography.Text> : ''),
              },
            ]}
          />
        )}
      </AsyncView>
    </Space>
  );
}
