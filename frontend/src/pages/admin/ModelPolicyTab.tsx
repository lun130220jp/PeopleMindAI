import { Alert, Button, Select, Table, Tag, Typography } from 'antd';
import { useState } from 'react';
import { api, ApiError } from '../../api/client';
import type { ModelPolicy } from '../../api/types';
import { AsyncView, errorText } from '../../components/StateViews';
import { formatDateTime } from '../../components/format';
import { useApi } from '../../hooks/useApi';

/**
 * Model policy editor. Only PUBLIC data may ever be routed to a cloud model; the selects for other
 * classifications are locked to LOCAL and the backend rejects any attempt with 422 LOCAL_ONLY_CLASSIFICATION.
 */
export default function ModelPolicyTab() {
  const policies = useApi<ModelPolicy[]>('/api/v1/model-policies');
  const [edits, setEdits] = useState<Record<string, Partial<ModelPolicy>>>({});
  const [error, setError] = useState<string | null>(null);
  const [saved, setSaved] = useState(false);
  const [busy, setBusy] = useState(false);

  const save = async (list: ModelPolicy[]) => {
    const changed = list
      .filter((p) => edits[p.classification])
      .map((p) => ({ ...p, ...edits[p.classification] }))
      .map(({ classification, allowedProvider, fallbackPolicy, version }) => ({
        classification,
        allowedProvider,
        fallbackPolicy,
        version,
      }));
    if (changed.length === 0) return;
    setBusy(true);
    setError(null);
    setSaved(false);
    try {
      await api('/api/v1/model-policies', { method: 'PUT', body: changed });
      setEdits({});
      setSaved(true);
      policies.reload();
    } catch (e) {
      setError(
        e instanceof ApiError && e.status === 409 ? 'Another administrator changed the policy. Reload and retry.' : errorText(e),
      );
    } finally {
      setBusy(false);
    }
  };

  return (
    <AsyncView state={policies}>
      {(list) => (
        <>
          {error && <Alert type="error" role="alert" title={error} style={{ marginBottom: 12 }} />}
          {saved && <Alert type="success" title="Model policy saved." style={{ marginBottom: 12 }} />}
          <Table<ModelPolicy>
            size="small"
            rowKey="classification"
            dataSource={list}
            pagination={false}
            columns={[
              { title: 'Classification', dataIndex: 'classification', render: (c: string) => <Tag>{c}</Tag> },
              {
                title: 'Allowed provider',
                render: (_, p) => {
                  const local = p.classification !== 'PUBLIC';
                  return (
                    <Select
                      aria-label={`Provider ${p.classification}`}
                      style={{ width: 200 }}
                      disabled={local}
                      value={edits[p.classification]?.allowedProvider ?? p.allowedProvider}
                      onChange={(allowedProvider) =>
                        setEdits((e) => ({ ...e, [p.classification]: { ...e[p.classification], allowedProvider } }))
                      }
                      options={[
                        { value: 'LOCAL', label: 'Local only' },
                        ...(local ? [] : [{ value: 'LOCAL_OR_CLOUD', label: 'Local or cloud' }]),
                      ]}
                    />
                  );
                },
              },
              {
                title: 'When local is down',
                render: (_, p) => (
                  <Select
                    aria-label={`Fallback ${p.classification}`}
                    style={{ width: 200 }}
                    disabled={p.classification !== 'PUBLIC'}
                    value={edits[p.classification]?.fallbackPolicy ?? p.fallbackPolicy}
                    onChange={(fallbackPolicy) =>
                      setEdits((e) => ({ ...e, [p.classification]: { ...e[p.classification], fallbackPolicy } }))
                    }
                    options={[
                      { value: 'DENY', label: 'Fail closed' },
                      ...(p.classification === 'PUBLIC' ? [{ value: 'CLOUD_IF_ALLOWED', label: 'Cloud if allowed' }] : []),
                    ]}
                  />
                ),
              },
              { title: 'Updated', dataIndex: 'updatedAt', render: formatDateTime },
            ]}
          />
          <Typography.Paragraph type="secondary" style={{ marginTop: 12 }}>
            INTERNAL, CONFIDENTIAL and RESTRICTED data is always processed by the local model.
          </Typography.Paragraph>
          <Button type="primary" onClick={() => void save(list)} loading={busy} disabled={Object.keys(edits).length === 0}>
            Save policy
          </Button>
        </>
      )}
    </AsyncView>
  );
}
