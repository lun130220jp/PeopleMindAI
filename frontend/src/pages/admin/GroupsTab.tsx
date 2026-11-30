import { Alert, Button, Input, Modal, Select, Space, Table } from 'antd';
import { useState } from 'react';
import { api, type Page } from '../../api/client';
import type { Group, UserItem } from '../../api/types';
import { AsyncView, errorText } from '../../components/StateViews';
import { useApi } from '../../hooks/useApi';

export default function GroupsTab() {
  const groups = useApi<Page<Group>>('/api/v1/groups?size=100');
  const users = useApi<Page<UserItem>>('/api/v1/users?size=100');
  const [name, setName] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [members, setMembers] = useState<{ group: Group; userIds: string[] } | null>(null);
  const [busy, setBusy] = useState(false);

  const act = async (fn: () => Promise<unknown>) => {
    setBusy(true);
    setError(null);
    try {
      await fn();
      groups.reload();
      return true;
    } catch (e) {
      setError(errorText(e));
      return false;
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      {error && <Alert type="error" role="alert" title={error} closable style={{ marginBottom: 12 }} />}
      <Space.Compact style={{ marginBottom: 12 }}>
        <Input aria-label="Group name" placeholder="New group name" maxLength={120} value={name} onChange={(e) => setName(e.target.value)} />
        <Button
          type="primary"
          disabled={!name.trim()}
          loading={busy}
          onClick={() => void act(() => api('/api/v1/groups', { method: 'POST', body: { name: name.trim() } })).then((ok) => ok && setName(''))}
        >
          Create group
        </Button>
      </Space.Compact>
      <AsyncView state={groups} isEmpty={(p) => p.items.length === 0} emptyText="No groups">
        {(p) => (
          <Table<Group>
            size="small"
            rowKey="id"
            dataSource={p.items}
            pagination={false}
            columns={[
              { title: 'Name', dataIndex: 'name' },
              { title: 'Members', dataIndex: 'memberCount' },
              {
                title: '',
                render: (_, g) => (
                  <Button size="small" onClick={() => setMembers({ group: g, userIds: [] })}>
                    Set members
                  </Button>
                ),
              },
            ]}
          />
        )}
      </AsyncView>
      <Modal
        title={`Members of ${members?.group.name ?? ''}`}
        open={members !== null}
        onCancel={() => setMembers(null)}
        confirmLoading={busy}
        onOk={() =>
          members &&
          void act(() =>
            api(`/api/v1/groups/${members.group.id}/members`, { method: 'PUT', body: { userIds: members.userIds } }),
          ).then((ok) => ok && setMembers(null))
        }
      >
        <p>The selected users replace the current member list.</p>
        <Select
          mode="multiple"
          style={{ width: '100%' }}
          value={members?.userIds}
          onChange={(userIds) => members && setMembers({ ...members, userIds })}
          options={(users.data?.items ?? []).map((u) => ({ value: u.id, label: `${u.displayName} (${u.username})` }))}
        />
      </Modal>
    </>
  );
}
