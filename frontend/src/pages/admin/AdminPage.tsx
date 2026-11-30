import { Card, Tabs } from 'antd';
import AuditTab from './AuditTab';
import GroupsTab from './GroupsTab';
import ModelPolicyTab from './ModelPolicyTab';
import OutboxTab from './OutboxTab';
import UsersTab from './UsersTab';

/** Administration: users, roles, groups, model policy, audit summary and workflow delivery. */
export default function AdminPage() {
  return (
    <Card title="Administration">
      <Tabs
        destroyOnHidden
        items={[
          { key: 'users', label: 'Users & roles', children: <UsersTab /> },
          { key: 'groups', label: 'Groups', children: <GroupsTab /> },
          { key: 'policy', label: 'Model policy', children: <ModelPolicyTab /> },
          { key: 'audit', label: 'Audit', children: <AuditTab /> },
          { key: 'outbox', label: 'Workflow delivery', children: <OutboxTab /> },
        ]}
      />
    </Card>
  );
}
