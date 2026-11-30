import { Alert, Form, Input, Modal, Select } from 'antd';
import { useState } from 'react';
import { api, ApiError } from '../../api/client';
import type { Classification } from '../../api/types';
import { errorText } from '../../components/StateViews';

export interface KnowledgeBaseInput {
  name: string;
  description?: string;
  visibility: 'TENANT' | 'RESTRICTED';
  classification: Classification;
}

export const CLASSIFICATIONS: Classification[] = ['PUBLIC', 'INTERNAL', 'CONFIDENTIAL', 'RESTRICTED'];

/** Create Knowledge Base dialog; the backend validates again (name length, enums, knowledge:manage). */
export default function KnowledgeBaseForm({
  open,
  onClose,
  onCreated,
}: {
  open: boolean;
  onClose: () => void;
  onCreated: (id: string) => void;
}) {
  const [form] = Form.useForm<KnowledgeBaseInput>();
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const submit = async () => {
    let values: KnowledgeBaseInput;
    try {
      values = await form.validateFields();
    } catch {
      return;
    }
    setSubmitting(true);
    setError(null);
    try {
      const body: KnowledgeBaseInput = {
        name: values.name.trim(),
        visibility: values.visibility,
        classification: values.classification,
        ...(values.description?.trim() ? { description: values.description.trim() } : {}),
      };
      const res = await api<{ knowledgeBaseId: string }>('/api/v1/knowledge-bases', { method: 'POST', body });
      form.resetFields();
      onCreated(res.knowledgeBaseId);
    } catch (e) {
      setError(e instanceof ApiError && e.status === 409 ? 'A knowledge base with this name already exists.' : errorText(e));
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <Modal
      title="Create knowledge base"
      open={open}
      onOk={() => void submit()}
      okText="Create"
      confirmLoading={submitting}
      onCancel={onClose}
      destroyOnHidden
    >
      {error && <Alert type="error" role="alert" title={error} style={{ marginBottom: 12 }} />}
      <Form<KnowledgeBaseInput>
        form={form}
        layout="vertical"
        initialValues={{ visibility: 'TENANT', classification: 'INTERNAL' }}
      >
        <Form.Item
          label="Name"
          name="name"
          rules={[
            { required: true, whitespace: true, message: 'Name is required' },
            { max: 120, message: 'At most 120 characters' },
          ]}
        >
          <Input />
        </Form.Item>
        <Form.Item label="Description" name="description" rules={[{ max: 500, message: 'At most 500 characters' }]}>
          <Input.TextArea rows={2} />
        </Form.Item>
        <Form.Item label="Visibility" name="visibility" rules={[{ required: true }]}>
          <Select
            options={[
              { value: 'TENANT', label: 'Tenant (all members can read)' },
              { value: 'RESTRICTED', label: 'Restricted (explicit grants only)' },
            ]}
          />
        </Form.Item>
        <Form.Item label="Classification" name="classification" rules={[{ required: true }]}>
          <Select options={CLASSIFICATIONS.map((c) => ({ value: c, label: c }))} />
        </Form.Item>
      </Form>
    </Modal>
  );
}
