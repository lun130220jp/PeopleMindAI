import { Alert, Badge, Button, Card, List, Segmented, Space, Tag, Typography } from 'antd';
import { useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { api, type Page } from '../api/client';
import type { NotificationItem } from '../api/types';
import { AsyncView, errorText } from '../components/StateViews';
import { formatDateTime } from '../components/format';
import { useApi } from '../hooks/useApi';

type Inbox = Page<NotificationItem> & { unreadCount: number };

function target(n: NotificationItem): string | null {
  if (n.resourceType === 'REPORT') return `/reports?report=${n.resourceId}`;
  if (n.resourceType === 'LEAVE_REQUEST') {
    return n.type === 'LEAVE_SUBMITTED' || n.type === 'LEAVE_CANCELLED' ? '/approvals' : '/hr';
  }
  return null;
}

/** In-app inbox: notifications are created by the backend for the recipients of each event only. */
export default function NotificationsPage() {
  const [unreadOnly, setUnreadOnly] = useState(false);
  const inbox = useApi<Inbox>(`/api/v1/notifications?size=50${unreadOnly ? '&unreadOnly=true' : ''}`, 30000);
  const [error, setError] = useState<string | null>(null);
  const navigate = useNavigate();

  const open = async (n: NotificationItem) => {
    setError(null);
    try {
      if (!n.readAt) await api(`/api/v1/notifications/${n.id}/read`, { method: 'PATCH' });
      inbox.reload();
      const to = target(n);
      if (to) navigate(to);
    } catch (e) {
      setError(errorText(e));
    }
  };

  return (
    <Card
      title={
        <Space>
          Notifications
          <Badge count={inbox.data?.unreadCount ?? 0} data-testid="unread-count" showZero />
        </Space>
      }
      extra={
        <Segmented
          value={unreadOnly ? 'Unread' : 'All'}
          onChange={(v) => setUnreadOnly(v === 'Unread')}
          options={['All', 'Unread']}
        />
      }
    >
      {error && <Alert type="error" title={error} style={{ marginBottom: 12 }} />}
      <AsyncView state={inbox} isEmpty={(p) => p.items.length === 0} emptyText="No notifications">
        {(p) => (
          <List
            dataSource={p.items}
            renderItem={(n) => (
              <List.Item
                actions={[
                  !n.readAt ? (
                    <Button key="read" size="small" onClick={() => void open(n)}>
                      Open
                    </Button>
                  ) : (
                    <Button key="open" size="small" type="link" onClick={() => void open(n)}>
                      View
                    </Button>
                  ),
                ]}
              >
                <List.Item.Meta
                  title={
                    <Space>
                      {!n.readAt && <Badge status="processing" />}
                      <Typography.Text strong={!n.readAt}>{n.title}</Typography.Text>
                    </Space>
                  }
                  description={
                    <Space wrap>
                      <Tag>{n.type}</Tag>
                      <span>{formatDateTime(n.createdAt)}</span>
                      {n.readAt && <Typography.Text type="secondary">read {formatDateTime(n.readAt)}</Typography.Text>}
                    </Space>
                  }
                />
              </List.Item>
            )}
          />
        )}
      </AsyncView>
    </Card>
  );
}
