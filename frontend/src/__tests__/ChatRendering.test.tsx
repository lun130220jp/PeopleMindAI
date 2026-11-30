import { screen, waitFor, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import ChatPage from '../pages/chat/ChatPage';
import MessageView from '../pages/chat/MessageView';
import { fakeIdentity, header, json, renderApp, sse, sseStream, stubFetch } from '../test/utils';
import { backgroundGets } from './common';

const citation = {
  documentId: 'd1',
  documentVersionId: 'v1',
  title: 'Annual Leave Policy',
  chunkIndex: 2,
  pageNumber: 3,
  sectionPath: 'Leave > Annual',
  sourceId: 'S1',
  versionNumber: 2,
};

describe('Chat rendering', () => {
  it('renders AI text as plain text, never as HTML', () => {
    renderApp(
      <MessageView
        message={{ id: 'm1', role: 'ASSISTANT', content: '<img src=x onerror="alert(1)"><b>bold</b>', citations: [] }}
      />,
    );
    const card = screen.getByTestId('message-assistant');
    expect(card).toHaveTextContent('<img src=x onerror="alert(1)"><b>bold</b>');
    expect(card.querySelector('img')).toBeNull();
    expect(card.querySelector('b')).toBeNull();
  });

  it('streams an answer with citations over SSE and shows the source chunk', async () => {
    const stored = [
      { id: 'u1', role: 'USER', content: 'How many annual leave days?', hidden: false, citations: [], createdAt: '2026-11-24T01:00:00Z' },
      {
        id: 'a1',
        role: 'ASSISTANT',
        content: 'Employees get 14 days of annual leave [S1].',
        hidden: false,
        citations: [citation],
        createdAt: '2026-11-24T01:00:05Z',
      },
    ];
    const { calls } = stubFetch((url, init) => {
      if (url.startsWith('/api/v1/conversations?')) return json({ items: [], totalElements: 0, page: 0, size: 50 });
      if (url === '/api/v1/chat' && init.method === 'POST')
        return sseStream([
          sse(1, 'request_started', { conversationId: 'c1' }),
          sse(2, 'retrieval_started', { stage: 'HYBRID_SEARCH' }),
          sse(3, 'heartbeat'),
          sse(4, 'answer_delta', { text: 'Employees get 14 days ' }),
          sse(5, 'answer_delta', { text: 'of annual leave [S1].' }),
          sse(6, 'citations', { citations: [citation] }),
          sse(7, 'completed', { conversationId: 'c1' }),
        ]);
      if (url === '/api/v1/conversations/c1/messages') return json(stored);
      if (url === '/api/v1/documents/d1/versions/v1/chunks/2')
        return json({
          documentId: 'd1',
          documentTitle: 'Annual Leave Policy',
          versionId: 'v1',
          versionNumber: 2,
          chunkIndex: 2,
          pageNumber: 3,
          sectionPath: 'Leave > Annual',
          language: 'en',
          text: 'Full-time employees are entitled to 14 working days of annual leave.',
        });
      return undefined;
    }, backgroundGets);
    renderApp(<ChatPage />, { identity: fakeIdentity(['EMPLOYEE']) });

    await userEvent.type(screen.getByLabelText('Message'), 'How many annual leave days?');
    await userEvent.click(screen.getByRole('button', { name: /send/i }));

    await waitFor(() =>
      expect(screen.getAllByTestId('message-assistant').at(-1)).toHaveTextContent('Employees get 14 days of annual leave [S1].'),
    );
    const panel = screen.getByTestId('citation-panel');
    expect(within(panel).getByText('v2 · page 3 · Leave > Annual')).toBeInTheDocument();
    await userEvent.click(within(panel).getByText('[S1] Annual Leave Policy'));
    expect(await within(panel).findByText(/entitled to 14 working days/)).toBeInTheDocument();

    const chat = calls.find((c) => c.url === '/api/v1/chat')!;
    expect(JSON.parse(chat.init.body as string)).toEqual({ message: 'How many annual leave days?', modelPreference: 'AUTO' });
    expect(header(chat.init, 'Authorization')).toBe('Bearer test-token');
    expect(calls.filter((c) => c.url === '/api/v1/chat')).toHaveLength(1); // a chat POST is never retried
  });

  it('shows the safe error message from an error event and does not retry the question', async () => {
    const { calls } = stubFetch((url) => {
      if (url.startsWith('/api/v1/conversations?')) return json({ items: [], totalElements: 0, page: 0, size: 50 });
      if (url === '/api/v1/chat')
        return sseStream([
          sse(1, 'request_started', { conversationId: 'c2' }),
          sse(2, 'error', { errorCode: 'MODEL_UNAVAILABLE', safeMessage: 'The model is unavailable. Please try again later.' }),
        ]);
      return undefined;
    }, backgroundGets);
    renderApp(<ChatPage />, { identity: fakeIdentity(['EMPLOYEE']) });
    await userEvent.type(screen.getByLabelText('Message'), 'hello');
    await userEvent.click(screen.getByRole('button', { name: /send/i }));
    expect(await screen.findByText('The model is unavailable. Please try again later.')).toBeInTheDocument();
    expect(screen.getByText('MODEL_UNAVAILABLE')).toBeInTheDocument();
    expect(calls.filter((c) => c.url === '/api/v1/chat')).toHaveLength(1);
  });
});
