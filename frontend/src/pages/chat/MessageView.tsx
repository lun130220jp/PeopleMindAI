import { Card, Space, Tag, Typography } from 'antd';
import type { Citation } from '../../api/types';

export interface ViewMessage {
  id: string;
  role: 'USER' | 'ASSISTANT';
  content: string;
  citations: Citation[];
  streaming?: boolean;
  errorCode?: string;
}

/** AI and user content is rendered as plain text only (no HTML / markdown injection). */
export default function MessageView({
  message,
  selected,
  onSelect,
}: {
  message: ViewMessage;
  selected?: boolean;
  onSelect?: () => void;
}) {
  const mine = message.role === 'USER';
  return (
    <div style={{ display: 'flex', justifyContent: mine ? 'flex-end' : 'flex-start', marginBottom: 12 }}>
      <Card
        size="small"
        data-testid={`message-${message.role.toLowerCase()}`}
        onClick={onSelect}
        style={{
          maxWidth: '80%',
          background: mine ? '#e6f4ff' : '#fff',
          borderColor: selected ? '#1677ff' : undefined,
          cursor: onSelect ? 'pointer' : undefined,
        }}
      >
        <Typography.Paragraph style={{ whiteSpace: 'pre-wrap', marginBottom: 0 }}>
          {message.content || (message.streaming ? '…' : '')}
        </Typography.Paragraph>
        {(message.citations.length > 0 || message.errorCode) && (
          <Space wrap style={{ marginTop: 8 }}>
            {message.citations.map((c, i) => (
              <Tag key={`${c.documentVersionId}:${c.chunkIndex}`} color="blue">
                {c.sourceId ?? `S${i + 1}`} {c.title}
              </Tag>
            ))}
            {message.errorCode && <Tag color="red">{message.errorCode}</Tag>}
          </Space>
        )}
      </Card>
    </div>
  );
}
