import {
  AppstoreOutlined,
  AuditOutlined,
  BellOutlined,
  BookOutlined,
  CheckSquareOutlined,
  LineChartOutlined,
  LogoutOutlined,
  MessageOutlined,
  RobotOutlined,
  SettingOutlined,
  TeamOutlined,
} from '@ant-design/icons';
import { Badge, Button, Layout, Menu, Space, Typography } from 'antd';
import type { ReactNode } from 'react';
import { Outlet, useLocation, useNavigate } from 'react-router-dom';
import { canAccess, primaryRoleLabel, tenantLabel, type RouteKey } from '../auth/access';
import { useAuth } from '../auth/AuthContext';
import { useApi } from '../hooks/useApi';

export const NAV: { key: RouteKey; path: string; label: string; icon: ReactNode }[] = [
  { key: 'dashboard', path: '/', label: 'Dashboard', icon: <AppstoreOutlined /> },
  { key: 'chat', path: '/chat', label: 'AI Chat', icon: <MessageOutlined /> },
  { key: 'knowledge', path: '/knowledge', label: 'Knowledge', icon: <BookOutlined /> },
  { key: 'hr', path: '/hr', label: 'HR Assistant', icon: <TeamOutlined /> },
  { key: 'reports', path: '/reports', label: 'Reports', icon: <LineChartOutlined /> },
  { key: 'approvals', path: '/approvals', label: 'Approvals', icon: <CheckSquareOutlined /> },
  { key: 'agent-jobs', path: '/agent-jobs', label: 'Agent Tasks', icon: <RobotOutlined /> },
  { key: 'notifications', path: '/notifications', label: 'Notifications', icon: <BellOutlined /> },
  { key: 'admin', path: '/admin', label: 'Administration', icon: <SettingOutlined /> },
];

export default function AppLayout() {
  const { identity, logout } = useAuth();
  const navigate = useNavigate();
  const location = useLocation();
  const unread = useApi<{ unreadCount: number }>('/api/v1/notifications?size=1&unreadOnly=true', 30000);
  if (!identity) return null;

  const items = NAV.filter((n) => canAccess(identity, n.key)).map((n) => ({
    key: n.path,
    icon: n.icon,
    label:
      n.key === 'notifications' && (unread.data?.unreadCount ?? 0) > 0 ? (
        <Space>
          {n.label}
          <Badge count={unread.data?.unreadCount} size="small" />
        </Space>
      ) : (
        n.label
      ),
  }));
  const selected =
    NAV.filter((n) => n.path !== '/' && location.pathname.startsWith(n.path)).map((n) => n.path)[0] ?? '/';

  return (
    <Layout style={{ minHeight: '100vh' }}>
      <Layout.Sider width={220} theme="light" breakpoint="lg" collapsedWidth={64} aria-label="Main navigation">
        <div style={{ padding: '16px 20px', fontWeight: 600 }}>
          <AuditOutlined /> PeopleMind
        </div>
        <Menu mode="inline" selectedKeys={[selected]} items={items} onClick={(e) => navigate(e.key)} />
      </Layout.Sider>
      <Layout>
        <Layout.Header
          style={{
            background: '#fff',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            paddingInline: 24,
            borderBottom: '1px solid #f0f0f0',
          }}
        >
          <Typography.Text strong data-testid="top-bar-title">
            PeopleMind AI / {tenantLabel(identity.tenantCode)} · {primaryRoleLabel(identity.roles)}
          </Typography.Text>
          <Space>
            <Badge count={unread.data?.unreadCount ?? 0} size="small">
              <Button
                type="text"
                aria-label="Notifications"
                icon={<BellOutlined />}
                onClick={() => navigate('/notifications')}
              />
            </Badge>
            <Typography.Text>{identity.displayName}</Typography.Text>
            <Button icon={<LogoutOutlined />} onClick={() => void logout()}>
              Sign out
            </Button>
          </Space>
        </Layout.Header>
        <Layout.Content style={{ padding: 24 }}>
          <Outlet />
        </Layout.Content>
      </Layout>
    </Layout>
  );
}
