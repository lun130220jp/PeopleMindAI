import { screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { describe, expect, it } from 'vitest';
import { AppRoutes } from '../App';
import { getAccessToken } from '../api/client';
import { fakeIdentity, header, json, problem, renderApp, stubFetch } from '../test/utils';
import { backgroundGets } from './common';

async function signIn(tenant: string, user: string, password: string) {
  await userEvent.type(screen.getByLabelText('Tenant Code'), tenant);
  await userEvent.type(screen.getByLabelText('Username'), user);
  await userEvent.type(screen.getByLabelText('Password'), password);
  await userEvent.click(screen.getByRole('button', { name: /sign in/i }));
}

describe('Login', () => {
  it('signs in, keeps the JWT in memory only and shows tenant and role in the top bar', async () => {
    const helen = fakeIdentity(['HR_MANAGER', 'MANAGER']);
    const { calls } = stubFetch(
      (url, init) =>
        url === '/api/v1/auth/login' && init.method === 'POST'
          ? json({ accessToken: 'jwt-in-memory', tokenType: 'Bearer', expiresIn: 900, user: helen })
          : undefined,
      backgroundGets,
    );
    renderApp(<AppRoutes />);
    await signIn('apex', 'helen', 'pw-value');

    expect(await screen.findByTestId('top-bar-title')).toHaveTextContent('PeopleMind AI / Apex · HR Manager');
    const login = calls.find((c) => c.url === '/api/v1/auth/login')!;
    expect(JSON.parse(login.init.body as string)).toEqual({ tenantCode: 'apex', username: 'helen', password: 'pw-value' });
    expect(header(login.init, 'Authorization')).toBeUndefined(); // anonymous call
    expect(getAccessToken()).toBe('jwt-in-memory');
    // no token in Web Storage or cookies
    const stored = [...Object.values(localStorage), ...Object.values(sessionStorage), document.cookie].join('|');
    expect(stored).not.toContain('jwt-in-memory');
    // later API calls carry the bearer token
    await waitFor(() => expect(calls.some((c) => c.url.startsWith('/api/v1/notifications'))).toBe(true));
    const after = calls.find((c) => c.url.startsWith('/api/v1/notifications'))!;
    expect(header(after.init, 'Authorization')).toBe('Bearer jwt-in-memory');
  });

  it('shows a generic error on 401 and stays on the login page', async () => {
    stubFetch((url) => (url === '/api/v1/auth/login' ? problem(401, 'AUTH_INVALID_CREDENTIALS') : undefined));
    renderApp(<AppRoutes />);
    await signIn('apex', 'helen', 'wrong');
    expect(await screen.findByRole('alert')).toHaveTextContent('Invalid tenant, username or password.');
    expect(screen.queryByTestId('top-bar-title')).not.toBeInTheDocument();
    expect(getAccessToken()).toBeNull();
  });

  it('shows the rate-limit message on 429', async () => {
    stubFetch((url) => (url === '/api/v1/auth/login' ? problem(429, 'RATE_LIMITED') : undefined));
    renderApp(<AppRoutes />);
    await signIn('apex', 'helen', 'x');
    expect(await screen.findByRole('alert')).toHaveTextContent('Too many attempts');
  });

  it('requires all three fields before calling the backend', async () => {
    const { fn } = stubFetch();
    renderApp(<AppRoutes />);
    await userEvent.click(screen.getByRole('button', { name: /sign in/i }));
    expect(await screen.findByText('Tenant Code is required')).toBeInTheDocument();
    expect(fn).not.toHaveBeenCalled();
  });

  it('drops the session when the server answers 401 to an authenticated call', async () => {
    stubFetch((url) => (url.startsWith('/api/v1/') ? problem(401, 'AUTH_TOKEN_INVALID') : undefined));
    renderApp(<AppRoutes />, { identity: fakeIdentity(['EMPLOYEE']) });
    expect(await screen.findByText('Your session ended. Please sign in again.')).toBeInTheDocument();
    expect(getAccessToken()).toBeNull();
  });
});
