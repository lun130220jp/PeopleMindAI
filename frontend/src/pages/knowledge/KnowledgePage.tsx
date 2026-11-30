import { DownloadOutlined, LockOutlined, PlusOutlined, ShareAltOutlined, UploadOutlined } from '@ant-design/icons';
import { Alert, Button, Card, Col, Descriptions, Drawer, List, Row, Space, Table, Tag, Tooltip, Typography } from 'antd';
import { useState } from 'react';
import { download, type Page } from '../../api/client';
import type { DocumentItem, KnowledgeBase, Permission } from '../../api/types';
import { hasPermission } from '../../auth/access';
import { useAuth } from '../../auth/AuthContext';
import { AsyncView, errorText } from '../../components/StateViews';
import { formatDateTime, statusColor } from '../../components/format';
import { useApi } from '../../hooks/useApi';
import KnowledgeBaseForm from './KnowledgeBaseForm';
import ShareDialog from './ShareDialog';
import UploadDialog from './UploadDialog';

const PERMISSION_COLORS: Record<Permission, string> = { READ: 'default', WRITE: 'blue', MANAGE: 'purple' };

/** Permission indicator: what the current user may do with this resource (computed by the backend ACL). */
export function PermissionTag({ permission }: { permission: Permission }) {
  const help = {
    READ: 'You can read and cite this content.',
    WRITE: 'You can upload new documents and versions.',
    MANAGE: 'You can share, upload and delete.',
  }[permission];
  return (
    <Tooltip title={help}>
      <Tag color={PERMISSION_COLORS[permission]} icon={<LockOutlined />} data-testid="permission-indicator">
        {permission}
      </Tag>
    </Tooltip>
  );
}

const canWrite = (p: Permission) => p === 'WRITE' || p === 'MANAGE';
const PROCESSING = new Set(['UPLOADED', 'QUEUED', 'PROCESSING']);

function DocumentDetail({ documentId, onClose }: { documentId: string; onClose: () => void }) {
  const doc = useApi<DocumentItem>(`/api/v1/documents/${documentId}`);
  return (
    <Drawer title="Document" open onClose={onClose} size="large">
      <AsyncView state={doc}>
        {(d) => (
          <>
            <Descriptions column={1} size="small" bordered>
              <Descriptions.Item label="Title">{d.title}</Descriptions.Item>
              <Descriptions.Item label="Status">
                <Tag color={statusColor(d.status)}>{d.status}</Tag>
              </Descriptions.Item>
              <Descriptions.Item label="Classification">{d.classification}</Descriptions.Item>
              <Descriptions.Item label="Access">{d.aclMode}</Descriptions.Item>
              <Descriptions.Item label="Your permission">
                <PermissionTag permission={d.permission} />
              </Descriptions.Item>
            </Descriptions>
            <Typography.Title level={5} style={{ marginTop: 16 }}>
              Versions
            </Typography.Title>
            <List
              size="small"
              dataSource={d.versions ?? []}
              renderItem={(v) => (
                <List.Item>
                  <Space wrap>
                    <strong>v{v.versionNumber}</strong>
                    <Tag color={statusColor(v.status)}>{v.status}</Tag>
                    {v.active && <Tag color="green">active</Tag>}
                    <span>{v.originalFilename}</span>
                    <Typography.Text type="secondary">
                      {v.chunkCount ?? 0} chunks · {formatDateTime(v.createdAt)}
                    </Typography.Text>
                    {v.errorCode && <Tag color="red">{v.errorCode}</Tag>}
                  </Space>
                </List.Item>
              )}
            />
          </>
        )}
      </AsyncView>
    </Drawer>
  );
}

function DocumentsPanel({ kb }: { kb: KnowledgeBase }) {
  const [poll, setPoll] = useState(false);
  const docs = useApi<Page<DocumentItem>>(`/api/v1/knowledge-bases/${kb.id}/documents?size=100`, poll ? 5000 : undefined);
  const [upload, setUpload] = useState<{ documentId?: string } | null>(null);
  const [share, setShare] = useState<DocumentItem | null>(null);
  const [detail, setDetail] = useState<string | null>(null);
  const [downloadError, setDownloadError] = useState<string | null>(null);
  const processing = docs.data?.items.some((d) => PROCESSING.has(d.status)) ?? false;
  if (processing !== poll) setPoll(processing);

  return (
    <Card
      title={
        <Space>
          {kb.name}
          <PermissionTag permission={kb.permission} />
        </Space>
      }
      extra={
        canWrite(kb.permission) && (
          <Button icon={<UploadOutlined />} onClick={() => setUpload({})}>
            Upload document
          </Button>
        )
      }
    >
      {downloadError && <Alert type="error" title={downloadError} closable style={{ marginBottom: 12 }} />}
      <AsyncView state={docs} isEmpty={(p) => p.items.length === 0} emptyText="No documents you can read in this knowledge base">
        {(p) => (
          <Table<DocumentItem>
            size="small"
            rowKey="id"
            dataSource={p.items}
            pagination={false}
            columns={[
              {
                title: 'Title',
                render: (_, d) => <Typography.Link onClick={() => setDetail(d.id)}>{d.title}</Typography.Link>,
              },
              { title: 'Version', render: (_, d) => (d.activeVersionNumber ? `v${d.activeVersionNumber}` : '—') },
              { title: 'Status', dataIndex: 'status', render: (s: string) => <Tag color={statusColor(s)}>{s}</Tag> },
              { title: 'Classification', dataIndex: 'classification' },
              { title: 'Access', dataIndex: 'aclMode' },
              { title: 'Permission', render: (_, d) => <PermissionTag permission={d.permission} /> },
              {
                title: 'Actions',
                render: (_, d) => (
                  <Space>
                    <Button
                      size="small"
                      icon={<DownloadOutlined />}
                      aria-label={`Download ${d.title}`}
                      onClick={() =>
                        void download(`/api/v1/documents/${d.id}/download`, d.title).catch((e: unknown) =>
                          setDownloadError(errorText(e)),
                        )
                      }
                    />
                    {canWrite(d.permission) && (
                      <Button size="small" onClick={() => setUpload({ documentId: d.id })}>
                        New version
                      </Button>
                    )}
                    {d.permission === 'MANAGE' && (
                      <Button size="small" icon={<ShareAltOutlined />} onClick={() => setShare(d)}>
                        Share
                      </Button>
                    )}
                  </Space>
                ),
              },
            ]}
          />
        )}
      </AsyncView>
      {upload && (
        <UploadDialog
          open
          knowledgeBaseId={kb.id}
          documentId={upload.documentId}
          defaultClassification={kb.classification}
          onClose={() => setUpload(null)}
          onUploaded={() => {
            setUpload(null);
            docs.reload();
          }}
        />
      )}
      {share && <ShareDialog documentId={share.id} title={share.title} onClose={() => setShare(null)} />}
      {detail && <DocumentDetail documentId={detail} onClose={() => setDetail(null)} />}
    </Card>
  );
}

export default function KnowledgePage() {
  const { identity } = useAuth();
  const kbs = useApi<Page<KnowledgeBase>>('/api/v1/knowledge-bases?size=100');
  const [selected, setSelected] = useState<string | null>(null);
  const [creating, setCreating] = useState(false);
  const mayCreate = hasPermission(identity, 'knowledge:manage');
  const current = kbs.data?.items.find((k) => k.id === selected) ?? kbs.data?.items[0];

  return (
    <Row gutter={16}>
      <Col xs={24} md={8}>
        <Card
          title="Knowledge bases"
          extra={
            mayCreate && (
              <Button type="primary" icon={<PlusOutlined />} onClick={() => setCreating(true)}>
                Create
              </Button>
            )
          }
        >
          <AsyncView state={kbs} isEmpty={(p) => p.items.length === 0} emptyText="No knowledge bases you can read">
            {(p) => (
              <List
                dataSource={p.items}
                renderItem={(k) => (
                  <List.Item
                    onClick={() => setSelected(k.id)}
                    style={{ cursor: 'pointer', background: k.id === current?.id ? '#e6f4ff' : undefined, paddingInline: 8 }}
                  >
                    <List.Item.Meta
                      title={k.name}
                      description={
                        <Space wrap>
                          <Tag>{k.visibility}</Tag>
                          <Tag>{k.classification}</Tag>
                        </Space>
                      }
                    />
                    <PermissionTag permission={k.permission} />
                  </List.Item>
                )}
              />
            )}
          </AsyncView>
        </Card>
      </Col>
      <Col xs={24} md={16}>{current && <DocumentsPanel key={current.id} kb={current} />}</Col>
      <KnowledgeBaseForm
        open={creating}
        onClose={() => setCreating(false)}
        onCreated={(id) => {
          setCreating(false);
          setSelected(id);
          kbs.reload();
        }}
      />
    </Row>
  );
}
