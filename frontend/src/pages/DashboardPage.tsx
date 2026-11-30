import { Card, Col, Descriptions, List, Row, Space, Tag, Typography } from 'antd';
import { Link } from 'react-router-dom';
import type { Page } from '../api/client';
import { ACTIVE_JOB_STATUSES, type AgentJob } from '../api/types';
import { canAccess, roleLabel, tenantLabel } from '../auth/access';
import { useAuth } from '../auth/AuthContext';
import { AsyncView } from '../components/StateViews';
import { formatDateTime, statusColor } from '../components/format';
import { useApi } from '../hooks/useApi';
import { NAV } from '../layout/AppLayout';

const DESCRIPTIONS: Record<string, string> = {
  chat: 'Ask policy questions; answers cite the documents you may read.',
  knowledge: 'Knowledge bases, documents, versions and sharing.',
  hr: 'Leave balance, leave drafts and your request history.',
  reports: 'Monthly HR reports with KPIs and charts.',
  approvals: 'Leave and report approvals assigned to you.',
  'agent-jobs': 'Background agent tasks with live progress.',
  notifications: 'Workflow notifications for you.',
  admin: 'Users, roles, groups, model policy and audit.',
};

export default function DashboardPage() {
  const { identity } = useAuth();
  const statusQuery = ACTIVE_JOB_STATUSES.map((s) => `status=${s}`).join('&');
  const jobs = useApi<Page<AgentJob>>(`/api/v1/agent-jobs?${statusQuery}&size=10`, 15000);
  if (!identity) return null;
  return (
    <Space orientation="vertical" size="large" style={{ width: '100%' }}>
      <Card title="My identity">
        <Descriptions column={{ xs: 1, md: 3 }} size="small">
          <Descriptions.Item label="Name">{identity.displayName}</Descriptions.Item>
          <Descriptions.Item label="Username">{identity.username}</Descriptions.Item>
          <Descriptions.Item label="Tenant">{tenantLabel(identity.tenantCode)}</Descriptions.Item>
          <Descriptions.Item label="Roles">
            {identity.roles.map((r) => (
              <Tag key={r}>{roleLabel(r)}</Tag>
            ))}
          </Descriptions.Item>
        </Descriptions>
      </Card>
      <Row gutter={[16, 16]}>
        {NAV.filter((n) => n.key !== 'dashboard' && canAccess(identity, n.key)).map((n) => (
          <Col key={n.key} xs={24} sm={12} lg={8}>
            <Link to={n.path}>
              <Card hoverable>
                <Card.Meta avatar={n.icon} title={n.label} description={DESCRIPTIONS[n.key]} />
              </Card>
            </Link>
          </Col>
        ))}
      </Row>
      <Card title="Pending agent tasks" extra={<Link to="/agent-jobs">All tasks</Link>}>
        <AsyncView state={jobs} isEmpty={(p) => p.items.length === 0} emptyText="No pending agent tasks">
          {(p) => (
            <List
              dataSource={p.items}
              renderItem={(j) => (
                <List.Item>
                  <Link to={`/agent-jobs?job=${j.id}`}>{j.intent ?? j.jobType}</Link>
                  <Space>
                    <Tag color={statusColor(j.status)}>{j.status}</Tag>
                    <Typography.Text type="secondary">{formatDateTime(j.createdAt)}</Typography.Text>
                  </Space>
                </List.Item>
              )}
            />
          )}
        </AsyncView>
      </Card>
    </Space>
  );
}
