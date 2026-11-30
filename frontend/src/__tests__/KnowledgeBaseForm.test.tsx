import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it, vi } from 'vitest';
import KnowledgeBaseForm from '../pages/knowledge/KnowledgeBaseForm';
import { fakeIdentity, json, problem, renderApp, stubFetch } from '../test/utils';

function open(onCreated = vi.fn()) {
  renderApp(<KnowledgeBaseForm open onClose={() => {}} onCreated={onCreated} />, { identity: fakeIdentity(['HR']) });
  return onCreated;
}

const ok = () => screen.getByRole('button', { name: 'Create' });

describe('Knowledge base form', () => {
  it('requires a name and does not call the backend when invalid', async () => {
    const { fn } = stubFetch();
    open();
    await userEvent.click(ok());
    expect(await screen.findByText(/name is required/i)).toBeInTheDocument();
    expect(fn).not.toHaveBeenCalled();
  });

  it('rejects a name longer than 120 characters (backend limit)', async () => {
    const { fn } = stubFetch();
    open();
    await userEvent.click(screen.getByLabelText('Name'));
    await userEvent.paste('x'.repeat(121));
    await userEvent.click(ok());
    expect(await screen.findByText('At most 120 characters')).toBeInTheDocument();
    expect(fn).not.toHaveBeenCalled();
  });

  it('posts the trimmed values and reports the new id', async () => {
    const { calls } = stubFetch((url, init) =>
      url === '/api/v1/knowledge-bases' && init.method === 'POST' ? json({ knowledgeBaseId: 'kb-1' }, 201) : undefined,
    );
    const onCreated = open();
    await userEvent.type(screen.getByLabelText('Name'), '  HR Policies  ');
    await userEvent.type(screen.getByLabelText('Description'), ' Leave and benefits ');
    await userEvent.click(ok());
    await waitFor(() => expect(onCreated).toHaveBeenCalledWith('kb-1'));
    const body = JSON.parse(calls[0]!.init.body as string);
    expect(body.name).toBe('HR Policies');
    expect(body.description).toBe('Leave and benefits');
    expect(body).toEqual({ name: 'HR Policies', description: 'Leave and benefits', visibility: 'TENANT', classification: 'INTERNAL' });
  });

  it('shows a duplicate-name message on 409', async () => {
    stubFetch((url) => (url === '/api/v1/knowledge-bases' ? problem(409, 'KNOWLEDGE_BASE_NAME_EXISTS') : undefined));
    const onCreated = open();
    await userEvent.type(screen.getByLabelText('Name'), 'HR Policies');
    await userEvent.click(ok());
    expect(await screen.findByText('A knowledge base with this name already exists.')).toBeInTheDocument();
    expect(onCreated).not.toHaveBeenCalled();
  });
});
