import { PlusOutlined } from '@ant-design/icons';
import { Alert, Button, Form, Input, Modal, Select, Space, Switch, Table, Tag } from 'antd';
import { useState } from 'react';
import { api, type Page } from '../../api/client';
import type { Role, RoleCode, UserItem } from '../../api/types';
import { roleLabel } from '../../auth/access';
import { useAuth } from '../../auth/AuthContext';
import { AsyncView, errorText } from '../../components/StateViews';
import { useApi } from '../../hooks/useApi';

const HUMAN_ROLES: RoleCode[] = ['EMPLOYEE', 'MANAGER', 'HR', 'HR_MANAGER', 'ADMIN'];

interface NewUser {
  username: string;
  displayName: string;
  password: string;
  roles: RoleCode[];
}

export default function UsersTab() {
  const { identity } = useAuth();
  const users = useApi<Page<UserItem>>('/api/v1/users?size=100');
  const roles = useApi<Role[]>('/api/v1/roles');
  const [error, setError] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);
  const [editing, setEditing] = useState<UserItem | null>(null);
  const [editRoles, setEditRoles] = useState<string[]>([]);
  const [busy, setBusy] = useState(false);
  const [form] = Form.useForm<NewUser>();
  const roleByCode = new Map((roles.data ?? []).map((r) => [r.code, r]));

  const act = async (fn: () => Promise<unknown>) => {
    setBusy(true);
    setError(null);
    try {
      await fn();
      users.reload();
      return true;
    } catch (e) {
      setError(errorText(e));
      return false;
    } finally {
      setBusy(false);
    }
  };

  const create = async () => {
    let v: NewUser;
    try {
      v = await form.validateFields();
    } catch {
      return;
    }
    if (await act(() => api('/api/v1/users', { method: 'POST', body: { ...v, username: v.username.trim() } }))) {
      form.resetFields();
      setCreating(false);
    }
  };

  return (
    <>
      {error && <Alert type="error" role="alert" title={error} closable style={{ marginBottom: 12 }} />}
      <Space style={{ marginBottom: 12 }}>
        <Button type="primary" icon={<PlusOutlined />} onClick={() => setCreating(true)}>
          New user
        </Button>
      </Space>
      <AsyncView state={users} isEmpty={(p) => p.items.length === 0} emptyText="No users">
        {(p) => (
          <Table<UserItem>
            size="small"
            rowKey="id"
            dataSource={p.items}
            pagination={{ pageSize: 20 }}
            columns={[
              { title: 'Username', dataIndex: 'username' },
              { title: 'Name', dataIndex: 'displayName' },
              {
                title: 'Roles',
                render: (_, u) => u.roles.map((r) => <Tag key={r}>{roleLabel(r)}</Tag>),
              },
              {
                title: 'Enabled',
                render: (_, u) => (
                  <Switch
                    aria-label={`Enabled ${u.username}`}
                    checked={u.enabled}
                    disabled={busy || u.id === identity?.userId || u.roles.includes('REPORT_SCHEDULER')}
                    onChange={(enabled) =>
                      void act(() => api(`/api/v1/users/${u.id}/status`, { method: 'PATCH', body: { enabled } }))
                    }
                  />
                ),
              },
              {
                title: '',
                render: (_, u) =>
                  !u.roles.includes('REPORT_SCHEDULER') && (
                    <Button
                      size="small"
                      onClick={() => {
                        setEditing(u);
                        setEditRoles(u.roles.map((r) => roleByCode.get(r)?.id ?? '').filter(Boolean));
                      }}
                    >
                      Edit roles
                    </Button>
                  ),
              },
            ]}
          />
        )}
      </AsyncView>
      <Modal title="New user" open={creating} onCancel={() => setCreating(false)} onOk={() => void create()} confirmLoading={busy} destroyOnHidden>
        <Form<NewUser> form={form} layout="vertical" initialValues={{ roles: ['EMPLOYEE'] }}>
          <Form.Item
            label="Username"
            name="username"
            rules={[{ required: true, pattern: /^[a-z0-9._-]{3,50}$/, message: '3–50 chars: a-z 0-9 . _ -' }]}
          >
            <Input autoComplete="off" />
          </Form.Item>
          <Form.Item label="Display name" name="displayName" rules={[{ required: true, whitespace: true, max: 120 }]}>
            <Input />
          </Form.Item>
          <Form.Item label="Initial password" name="password" rules={[{ required: true, min: 12, max: 200 }]}>
            <Input.Password autoComplete="new-password" />
          </Form.Item>
          <Form.Item label="Roles" name="roles" rules={[{ required: true, type: 'array', min: 1 }]}>
            <Select mode="multiple" options={HUMAN_ROLES.map((r) => ({ value: r, label: roleLabel(r) }))} />
          </Form.Item>
        </Form>
      </Modal>
      <Modal
        title={`Roles of ${editing?.displayName ?? ''}`}
        open={editing !== null}
        onCancel={() => setEditing(null)}
        confirmLoading={busy}
        onOk={() =>
          editing &&
          void act(() => api(`/api/v1/users/${editing.id}/roles`, { method: 'PATCH', body: { roleIds: editRoles } })).then(
            (ok) => ok && setEditing(null),
          )
        }
      >
        <AsyncView state={roles}>
          {(list) => (
            <Select
              mode="multiple"
              style={{ width: '100%' }}
              value={editRoles}
              onChange={setEditRoles}
              options={list.filter((r) => r.code !== 'REPORT_SCHEDULER').map((r) => ({ value: r.id, label: r.name }))}
            />
          )}
        </AsyncView>
      </Modal>
    </>
  );
}
