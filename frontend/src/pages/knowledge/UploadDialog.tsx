import { InboxOutlined } from '@ant-design/icons';
import { Alert, Form, Input, Modal, Select, Upload } from 'antd';
import { useState } from 'react';
import { api } from '../../api/client';
import type { Classification } from '../../api/types';
import { errorText } from '../../components/StateViews';
import { CLASSIFICATIONS } from './KnowledgeBaseForm';

const MAX_BYTES = 10 * 1024 * 1024;
const ACCEPT = '.pdf,.docx,.txt,.md';

/**
 * Upload a new document (knowledgeBaseId set) or a new version of an existing one (documentId set). Size and type
 * are pre-checked for a fast answer; the backend checks magic bytes, size and classification again.
 */
export default function UploadDialog({
  open,
  knowledgeBaseId,
  documentId,
  defaultClassification,
  onClose,
  onUploaded,
}: {
  open: boolean;
  knowledgeBaseId?: string;
  documentId?: string;
  defaultClassification: Classification;
  onClose: () => void;
  onUploaded: () => void;
}) {
  const [file, setFile] = useState<File | null>(null);
  const [title, setTitle] = useState('');
  const [classification, setClassification] = useState<Classification>(defaultClassification);
  const [aclMode, setAclMode] = useState<'INHERIT' | 'RESTRICTED'>('INHERIT');
  const [error, setError] = useState<string | null>(null);
  const [submitting, setSubmitting] = useState(false);
  const isVersion = Boolean(documentId);

  const submit = async () => {
    if (!file) {
      setError('Choose a file first.');
      return;
    }
    if (file.size > MAX_BYTES) {
      setError('The file is larger than 10 MB.');
      return;
    }
    const fd = new FormData();
    fd.append('file', file);
    fd.append('classification', classification);
    if (!isVersion) {
      fd.append('knowledgeBaseId', knowledgeBaseId ?? '');
      fd.append('aclMode', aclMode);
      if (title.trim()) fd.append('title', title.trim());
    }
    setSubmitting(true);
    setError(null);
    try {
      await api(isVersion ? `/api/v1/documents/${documentId}/versions` : '/api/v1/documents', {
        method: 'POST',
        body: fd,
      });
      setFile(null);
      setTitle('');
      onUploaded();
    } catch (e) {
      setError(errorText(e));
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <Modal
      title={isVersion ? 'Upload new version' : 'Upload document'}
      open={open}
      onOk={() => void submit()}
      okText="Upload"
      okButtonProps={{ disabled: !file }}
      confirmLoading={submitting}
      onCancel={onClose}
      destroyOnHidden
    >
      {error && <Alert type="error" role="alert" title={error} style={{ marginBottom: 12 }} />}
      <Form layout="vertical">
        <Form.Item label="File (PDF, DOCX, TXT, MD; max 10 MB)">
          <Upload.Dragger
            accept={ACCEPT}
            maxCount={1}
            beforeUpload={(f) => {
              setFile(f);
              return false;
            }}
            onRemove={() => setFile(null)}
            fileList={file ? [{ uid: '1', name: file.name, status: 'done' }] : []}
          >
            <p className="ant-upload-drag-icon">
              <InboxOutlined />
            </p>
            <p>Click or drag a file here</p>
          </Upload.Dragger>
        </Form.Item>
        {!isVersion && (
          <Form.Item label="Title (optional)">
            <Input value={title} maxLength={300} onChange={(e) => setTitle(e.target.value)} />
          </Form.Item>
        )}
        <Form.Item label="Classification">
          <Select
            value={classification}
            onChange={setClassification}
            options={CLASSIFICATIONS.map((c) => ({ value: c, label: c }))}
          />
        </Form.Item>
        {!isVersion && (
          <Form.Item label="Access">
            <Select
              value={aclMode}
              onChange={setAclMode}
              options={[
                { value: 'INHERIT', label: 'Inherit knowledge base access' },
                { value: 'RESTRICTED', label: 'Restricted (only explicit grants)' },
              ]}
            />
          </Form.Item>
        )}
      </Form>
    </Modal>
  );
}
