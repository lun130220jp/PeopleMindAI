import { DeleteOutlined } from '@ant-design/icons';
import { Alert, Button, Form, Input, Modal, Select, Space, Table, Tag } from 'antd';
import { useState } from 'react';
import { api, type Page } from '../../api/client';
import type { Grant, Group, Permission, Role, UserItem } from '../../api/types';
import { useAuth } from '../../auth/AuthContext';
import { AsyncView, errorText } from '../../components/StateViews';
import { useApi } from '../../hooks/useApi';

type PrincipalType = Grant['principalType'];
const UUID_RE = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/i;

/**
 * Document share dialog (grants). Only shown for MANAGE permission; the backend re-checks MANAGE, the principal's
 * tenant and existence. Administrators pick principals from lists; others enter the principal id.
 */
export default function ShareDialog({ documentId, title, onClose }: { documentId: string; title: string; onClose: () => void }) {
  const { identity } = useAuth();
  const isAdmin = identity?.roles.includes('ADMIN') ?? false;
  const grants = useApi<Grant[]>(`/api/v1/documents/${documentId}/grants`);
  const users = useApi<Page<UserItem>>(isAdmin ? '/api/v1/users?size=100' : null);
  const roles = useApi<Role[]>(isAdmin ? '/api/v1/roles' : null);
  const groups = useApi<Page<Group>>(isAdmin ? '/api/v1/groups?size=100' : null);
  const [type, setType] = useState<PrincipalType>('USER');
  const [principalId, setPrincipalId] = useState('');
  const [permission, setPermission] = useState<Permission>('READ');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);

  const names = new Map<string, string>();
  users.data?.items.forEach((u) => names.set(u.id, `${u.displayName} (${u.username})`));
  roles.data?.forEach((r) => names.set(r.id, r.name));
  groups.data?.items.forEach((g) => names.set(g.id, g.name));

  const options: { value: string; label: string }[] | null = !isAdmin
    ? null
    : type === 'USER'
      ? (users.data?.items ?? []).map((u) => ({ value: u.id, label: `${u.displayName} (${u.username})` }))
      : type === 'ROLE'
        ? (roles.data ?? []).map((r) => ({ value: r.id, label: r.name }))
        : type === 'GROUP'
          ? (groups.data?.items ?? []).map((g) => ({ value: g.id, label: g.name }))
          : null;

  const add = async () => {
    const id = type === 'TENANT_MEMBER' ? (identity?.tenantId ?? '') : principalId.trim();
    if (!UUID_RE.test(id)) {
      setError('Choose a principal (a valid id is required).');
      return;
    }
    setBusy(true);
    setError(null);
    try {
      await api(`/api/v1/documents/${documentId}/grants`, {
        method: 'POST',
        body: { principalType: type, principalId: id, permission },
      });
      setPrincipalId('');
      grants.reload();
    } catch (e) {
      setError(errorText(e));
    } finally {
      setBusy(false);
    }
  };

  const remove = async (grantId: string) => {
    setError(null);
    try {
      await api(`/api/v1/documents/${documentId}/grants/${grantId}`, { method: 'DELETE' });
      grants.reload();
    } catch (e) {
      setError(errorText(e));
    }
  };

  return (
    <Modal title={`Share “${title}”`} open onCancel={onClose} footer={null} width={720}>
      {error && <Alert type="error" role="alert" title={error} style={{ marginBottom: 12 }} />}
      <Form layout="inline" style={{ marginBottom: 16, rowGap: 8 }}>
        <Form.Item label="Principal">
          <Select<PrincipalType>
            aria-label="Principal type"
            value={type}
            style={{ width: 150 }}
            onChange={(v) => {
              setType(v);
              setPrincipalId('');
            }}
            options={[
              { value: 'USER', label: 'User' },
              { value: 'ROLE', label: 'Role' },
              { value: 'GROUP', label: 'Group' },
              { value: 'TENANT_MEMBER', label: 'All tenant members' },
            ]}
          />
        </Form.Item>
        {type !== 'TENANT_MEMBER' && (
          <Form.Item>
            {options ? (
              <Select
                aria-label="Principal"
                showSearch={{ optionFilterProp: 'label' }}
                style={{ width: 220 }}
                value={principalId || undefined}
                placeholder="Select"
                onChange={setPrincipalId}
                options={options}
              />
            ) : (
              <Input
                aria-label="Principal id"
                style={{ width: 300 }}
                placeholder="Principal id (UUID)"
                value={principalId}
                onChange={(e) => setPrincipalId(e.target.value)}
              />
            )}
          </Form.Item>
        )}
        <Form.Item>
          <Select<Permission>
            aria-label="Permission"
            value={permission}
            style={{ width: 110 }}
            onChange={setPermission}
            options={['READ', 'WRITE', 'MANAGE'].map((p) => ({ value: p, label: p }))}
          />
        </Form.Item>
        <Button type="primary" onClick={() => void add()} loading={busy}>
          Add grant
        </Button>
      </Form>
      <AsyncView state={grants} isEmpty={(g) => g.length === 0} emptyText="No explicit grants">
        {(list) => (
          <Table<Grant>
            size="small"
            rowKey="id"
            pagination={false}
            dataSource={list}
            columns={[
              { title: 'Type', dataIndex: 'principalType' },
              {
                title: 'Principal',
                render: (_, g) =>
                  g.principalType === 'TENANT_MEMBER'
                    ? 'All tenant members'
                    : (names.get(g.principalId ?? '') ?? g.principalId ?? '—'),
              },
              { title: 'Permission', dataIndex: 'permission', render: (p: string) => <Tag>{p}</Tag> },
              {
                title: '',
                render: (_, g) => (
                  <Space>
                    <Button
                      size="small"
                      danger
                      icon={<DeleteOutlined />}
                      aria-label="Remove grant"
                      onClick={() => void remove(g.id)}
                    />
                  </Space>
                ),
              },
            ]}
          />
        )}
      </AsyncView>
    </Modal>
  );
}
