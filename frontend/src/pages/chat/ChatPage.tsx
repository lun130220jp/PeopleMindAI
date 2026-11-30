import { PlusOutlined, SendOutlined } from '@ant-design/icons';
import { Alert, Button, Card, Col, Input, List, Row, Segmented, Space, Steps, Typography } from 'antd';
import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { api, ApiError, type Page } from '../../api/client';
import { streamSse } from '../../api/sse';
import type { ChatMessage, Citation, Conversation } from '../../api/types';
import { AsyncView, EmptyState, LoadingState, errorText } from '../../components/StateViews';
import { formatDateTime } from '../../components/format';
import { useApi } from '../../hooks/useApi';
import CitationPanel from './CitationPanel';
import MessageView, { type ViewMessage } from './MessageView';
import ChatAgentTasks from './ChatAgentTasks';

type Preference = 'AUTO' | 'LOCAL' | 'CLOUD';

function toView(m: ChatMessage): ViewMessage {
  return { id: m.id, role: m.role, content: m.content, citations: m.citations ?? [] };
}

export default function ChatPage() {
  const conversations = useApi<Page<Conversation>>('/api/v1/conversations?size=50');
  const [conversationId, setConversationId] = useState<string | null>(null);
  const [messages, setMessages] = useState<ViewMessage[]>([]);
  const [loadingMessages, setLoadingMessages] = useState(false);
  const [messagesError, setMessagesError] = useState<unknown>(null);
  const [input, setInput] = useState('');
  const [preference, setPreference] = useState<Preference>('AUTO');
  const [streaming, setStreaming] = useState(false);
  const [stages, setStages] = useState<string[]>([]);
  const [streamError, setStreamError] = useState<string | null>(null);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [taskRevision, setTaskRevision] = useState(0);
  const abort = useRef<AbortController | null>(null);

  const loadMessages = useCallback(async (id: string) => {
    setLoadingMessages(true);
    setMessagesError(null);
    try {
      const list = await api<ChatMessage[]>(`/api/v1/conversations/${id}/messages`);
      const visible = list.filter((m) => !m.hidden).map(toView);
      setMessages(visible);
      setSelectedId([...visible].reverse().find((m) => m.role === 'ASSISTANT')?.id ?? null);
    } catch (e) {
      setMessagesError(e);
    } finally {
      setLoadingMessages(false);
    }
  }, []);

  useEffect(() => () => abort.current?.abort(), []);

  const openConversation = (id: string | null) => {
    if (streaming) return;
    setConversationId(id);
    setStreamError(null);
    if (id) void loadMessages(id);
    else {
      setMessages([]);
      setSelectedId(null);
    }
  };

  const citations: Citation[] = useMemo(
    () => messages.find((m) => m.id === selectedId)?.citations ?? [],
    [messages, selectedId],
  );

  const send = async () => {
    const text = input.trim();
    if (!text || streaming) return;
    setInput('');
    setStreamError(null);
    setStages([]);
    setStreaming(true);
    const pendingId = `pending-${Date.now()}`;
    setMessages((m) => [
      ...m,
      { id: `${pendingId}-q`, role: 'USER', content: text, citations: [] },
      { id: pendingId, role: 'ASSISTANT', content: '', citations: [], streaming: true },
    ]);
    setSelectedId(pendingId);
    const ctrl = new AbortController();
    abort.current = ctrl;
    let convo = conversationId;
    let failed = false;
    const patch = (fn: (m: ViewMessage) => ViewMessage) =>
      setMessages((all) => all.map((m) => (m.id === pendingId ? fn(m) : m)));
    try {
      await streamSse('/api/v1/chat', {
        method: 'POST',
        body: { ...(convo ? { conversationId: convo } : {}), message: text, modelPreference: preference },
        signal: ctrl.signal,
        reconnect: false, // never re-POST a question
        onEvent: (e) => {
          switch (e.event) {
            case 'request_started':
              if (!convo && typeof e.data.conversationId === 'string') {
                convo = e.data.conversationId;
                setConversationId(convo);
              }
              break;
            case 'retrieval_started':
              setStages((s) => [...s, String(e.data.stage)]);
              break;
            case 'answer_delta':
              patch((m) => ({ ...m, content: m.content + String(e.data.text ?? '') }));
              break;
            case 'citations':
              patch((m) => ({ ...m, citations: (e.data.citations as Citation[]) ?? [] }));
              break;
            case 'error':
              failed = true;
              patch((m) => ({ ...m, streaming: false, errorCode: String(e.data.errorCode) }));
              setStreamError(String(e.data.safeMessage ?? 'The answer could not be completed.'));
              break;
            case 'completed':
              if (e.data.outcome === 'AGENT_JOB_CREATED') setTaskRevision((n) => n + 1);
              if (!convo && typeof e.data.conversationId === 'string') {
                convo = e.data.conversationId;
                setConversationId(convo);
              }
              patch((m) => ({ ...m, streaming: false }));
              break;
            default:
              break;
          }
        },
      });
      if (convo && !failed) await loadMessages(convo); // the stored, validated answer replaces the stream
      conversations.reload();
    } catch (e) {
      patch((m) => ({ ...m, streaming: false, errorCode: e instanceof ApiError ? e.errorCode : 'ERROR' }));
      setStreamError(errorText(e));
    } finally {
      setStreaming(false);
      abort.current = null;
    }
  };

  return (
    <Row gutter={16}>
      <Col xs={24} md={6}>
        <Card
          title="Conversations"
          size="small"
          extra={
            <Button size="small" icon={<PlusOutlined />} onClick={() => openConversation(null)} disabled={streaming}>
              New
            </Button>
          }
        >
          <AsyncView state={conversations} isEmpty={(p) => p.items.length === 0} emptyText="No conversations yet">
            {(p) => (
              <List
                size="small"
                dataSource={p.items}
                renderItem={(c) => (
                  <List.Item
                    onClick={() => openConversation(c.id)}
                    style={{ cursor: 'pointer', background: c.id === conversationId ? '#e6f4ff' : undefined }}
                  >
                    <List.Item.Meta title={c.title} description={formatDateTime(c.updatedAt)} />
                  </List.Item>
                )}
              />
            )}
          </AsyncView>
        </Card>
      </Col>
      <Col xs={24} md={12}>
        <Card
          title="AI Chat"
          size="small"
          extra={
            <Segmented<Preference>
              aria-label="Model preference"
              value={preference}
              onChange={setPreference}
              options={['AUTO', 'LOCAL', 'CLOUD']}
              disabled={streaming}
            />
          }
        >
          <div style={{ minHeight: 360, maxHeight: '60vh', overflowY: 'auto', marginBottom: 12 }} aria-live="polite">
            {loadingMessages && <LoadingState />}
            {messagesError !== null && <Alert type="error" title={errorText(messagesError)} />}
            {!loadingMessages && messagesError === null && messages.length === 0 && (
              <EmptyState description="可查詢公司政策、年假或報告狀態，亦可申請年假及生成已完結月份的整公司 HR 月報。部門月報請使用報告頁面。" />
            )}
            {messages.map((m) => (
              <MessageView
                key={m.id}
                message={m}
                selected={m.id === selectedId}
                onSelect={m.role === 'ASSISTANT' ? () => setSelectedId(m.id) : undefined}
              />
            ))}
            {conversationId && <ChatAgentTasks key={`${conversationId}:${taskRevision}`} conversationId={conversationId} />}
          </div>
          {streaming && stages.length > 0 && (
            <Steps
              size="small"
              style={{ marginBottom: 12 }}
              current={stages.length - 1}
              items={stages.map((s) => ({ title: s }))}
            />
          )}
          {streamError && <Alert type="warning" showIcon style={{ marginBottom: 12 }} title={streamError} />}
          {preference === 'CLOUD' && (
            <Typography.Paragraph type="secondary" style={{ fontSize: 12 }}>
              Cloud is used only for PUBLIC sources when the tenant model policy allows it; anything else stays on the
              local model.
            </Typography.Paragraph>
          )}
          <Space.Compact style={{ width: '100%' }}>
            <Input.TextArea
              aria-label="Message"
              value={input}
              maxLength={2000}
              autoSize={{ minRows: 1, maxRows: 4 }}
              onChange={(e) => setInput(e.target.value)}
              onPressEnter={(e) => {
                if (!e.shiftKey) {
                  e.preventDefault();
                  void send();
                }
              }}
              placeholder="例如：生成 2026-10 HR 月報，或幫我申請年假"
              disabled={streaming}
            />
            <Button
              type="primary"
              icon={<SendOutlined />}
              onClick={() => void send()}
              loading={streaming}
              disabled={!input.trim()}
            >
              Send
            </Button>
          </Space.Compact>
        </Card>
      </Col>
      <Col xs={24} md={6}>
        <CitationPanel citations={citations} />
      </Col>
    </Row>
  );
}
