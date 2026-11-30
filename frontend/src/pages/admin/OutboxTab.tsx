import { Alert, Button, Popconfirm, Segmented, Space, Table, Tag } from 'antd';
import { useState } from 'react';
import { api, type Page } from '../../api/client';
import type { OutboxEvent } from '../../api/types';
import { AsyncView, errorText } from '../../components/StateViews';
import { formatDateTime, statusColor } from '../../components/format';
import { useApi } from '../../hooks/useApi';

/** Workflow delivery (outbox to n8n): retries are automatic; a dead-lettered event is redelivered by an admin. */
export default function OutboxTab() {
  const [status, setStatus] = useState('DEAD_LETTER');
  const events = useApi<Page<OutboxEvent>>(`/api/v1/outbox-events?status=${status}&size=50`);
  const [error, setError] = useState<string | null>(null);

  const redeliver = async (id: string) => {
    setError(null);
    try {
      await api(`/api/v1/outbox-events/${id}/redeliver`, { method: 'POST' });
      events.reload();
    } catch (e) {
      setError(errorText(e));
    }
  };

  return (
    <Space orientation="vertical" style={{ width: '100%' }}>
      <Segmented value={status} onChange={setStatus} options={['DEAD_LETTER', 'FAILED', 'PENDING', 'DELIVERED']} />
      {error && <Alert type="error" title={error} />}
      <AsyncView state={events} isEmpty={(p) => p.items.length === 0} emptyText={`No ${status} events`}>
        {(p) => (
          <Table<OutboxEvent>
            size="small"
            rowKey="id"
            dataSource={p.items}
            pagination={false}
            columns={[
              { title: 'Event', dataIndex: 'eventType' },
              {
                title: 'Status',
                dataIndex: 'deliveryStatus',
                render: (s: string) => <Tag color={statusColor(s)}>{s}</Tag>,
              },
              { title: 'Attempts', dataIndex: 'attemptCount' },
              { title: 'Last error', dataIndex: 'lastErrorCode', render: (e: string | null) => e ?? '' },
              { title: 'Next attempt', dataIndex: 'nextAttemptAt', render: formatDateTime },
              { title: 'Created', dataIndex: 'createdAt', render: formatDateTime },
              {
                title: '',
                render: (_, e) =>
                  e.deliveryStatus === 'DEAD_LETTER' && (
                    <Popconfirm title="Deliver this event again?" onConfirm={() => void redeliver(e.id)}>
                      <Button size="small">Redeliver</Button>
                    </Popconfirm>
                  ),
              },
            ]}
          />
        )}
      </AsyncView>
    </Space>
  );
}
