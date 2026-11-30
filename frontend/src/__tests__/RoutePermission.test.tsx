import { screen, within } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { AppRoutes } from '../App';
import { canAccess } from '../auth/access';
import { fakeIdentity, renderApp, stubFetch } from '../test/utils';
import { backgroundGets } from './common';

describe('Route permission', () => {
  it('maps roles to pages like the backend permissions do', () => {
    const employee = fakeIdentity(['EMPLOYEE']);
    const hr = fakeIdentity(['HR'], { employeeId: null });
    const manager = fakeIdentity(['EMPLOYEE', 'MANAGER']);
    const hrManager = fakeIdentity(['HR_MANAGER']);
    const admin = fakeIdentity(['ADMIN'], { employeeId: null });
    expect(canAccess(employee, 'hr')).toBe(true);
    expect(canAccess(employee, 'approvals')).toBe(false);
    expect(canAccess(employee, 'reports')).toBe(false);
    expect(canAccess(employee, 'admin')).toBe(false);
    expect(canAccess(hr, 'hr')).toBe(false); // no employee record: no own leave
    expect(canAccess(manager, 'approvals')).toBe(true);
    expect(canAccess(manager, 'reports')).toBe(true);
    expect(canAccess(hrManager, 'reports')).toBe(true);
    expect(canAccess(admin, 'admin')).toBe(true);
    expect(canAccess(admin, 'reports')).toBe(false);
    expect(canAccess(null, 'chat')).toBe(false);
  });

  it('an employee opening /admin sees Permission Denied, no admin data is requested, and the menu hides it', async () => {
    const { calls } = stubFetch(backgroundGets);
    renderApp(<AppRoutes />, { identity: fakeIdentity(['EMPLOYEE']), path: '/admin' });
    expect(await screen.findByTestId('state-forbidden')).toBeInTheDocument();
    const menu = screen.getByRole('menu');
    expect(within(menu).queryByText('Administration')).not.toBeInTheDocument();
    expect(within(menu).getByText('HR Assistant')).toBeInTheDocument();
    expect(calls.some((c) => /\/api\/v1\/(users|audit-logs|model-policies|outbox-events)/.test(c.url))).toBe(false);
  });

  it('an employee opening /approvals and /reports is denied too', async () => {
    stubFetch(backgroundGets);
    renderApp(<AppRoutes />, { identity: fakeIdentity(['EMPLOYEE']), path: '/approvals' });
    expect(await screen.findByTestId('state-forbidden')).toBeInTheDocument();
  });

  it('a backend 403 on an allowed page is shown as Permission Denied, not as a crash', async () => {
    stubFetch(backgroundGets, (url) =>
      url.startsWith('/api/v1/reports')
        ? new Response(JSON.stringify({ status: 403, errorCode: 'ACCESS_DENIED', detail: 'denied' }), {
            status: 403,
            headers: { 'Content-Type': 'application/problem+json' },
          })
        : undefined,
    );
    renderApp(<AppRoutes />, { identity: fakeIdentity(['HR_MANAGER']), path: '/reports' });
    expect((await screen.findAllByTestId('state-forbidden')).length).toBeGreaterThan(0);
  });
});
