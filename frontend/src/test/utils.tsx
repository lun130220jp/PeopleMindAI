import { render } from '@testing-library/react';
import type { ReactNode } from 'react';
import { MemoryRouter } from 'react-router-dom';
import { vi } from 'vitest';
import { Providers } from '../App';
import { setAccessToken } from '../api/client';
import type { Identity, RoleCode } from '../api/types';

/** TEST-ONLY identity factory (permissions mirror RolePermissions.java for the given roles). */
export function fakeIdentity(roles: RoleCode[], overrides: Partial<Identity> = {}): Identity {
  const p = new Set<string>(['knowledge:read', 'chat:use']);
  if (roles.includes('EMPLOYEE')) ['leave:read:own', 'leave:submit:own'].forEach((x) => p.add(x));
  if (roles.includes('MANAGER') || roles.includes('HR_MANAGER')) p.add('approval:decide:assigned');
  if (roles.includes('MANAGER')) p.add('report:generate:department');
  if (roles.includes('HR') || roles.includes('HR_MANAGER'))
    ['leave:read:tenant', 'employee:read:tenant', 'knowledge:manage'].forEach((x) => p.add(x));
  if (roles.includes('HR_MANAGER')) ['report:generate:tenant', 'report:approve'].forEach((x) => p.add(x));
  if (roles.includes('ADMIN')) ['user:manage', 'group:manage', 'model-policy:manage', 'audit:read'].forEach((x) => p.add(x));
  return {
    userId: 'a1000000-0000-4000-8000-000000000001',
    tenantId: 't1000000-0000-4000-8000-000000000001',
    tenantCode: 'apex',
    username: 'helen',
    displayName: 'Helen Ho',
    employeeId: 'e1000000-0000-4000-8000-000000000001',
    roles,
    permissions: [...p].sort(),
    ...overrides,
  };
}

export type Route = (url: string, init: RequestInit) => Response | Promise<Response> | undefined;

export function json(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
}

export function problem(status: number, errorCode: string, detail = errorCode): Response {
  return new Response(JSON.stringify({ status, title: 'Error', detail, errorCode, traceId: '0123456789abcdef0123456789abcdef' }), {
    status,
    headers: { 'Content-Type': 'application/problem+json' },
  });
}

export function sseStream(chunks: string[], { hold = false }: { hold?: boolean } = {}): Response {
  const enc = new TextEncoder();
  const body = new ReadableStream<Uint8Array>({
    start(c) {
      chunks.forEach((ch) => c.enqueue(enc.encode(ch)));
      if (!hold) c.close();
    },
  });
  return new Response(body, { status: 200, headers: { 'Content-Type': 'text/event-stream' } });
}

export function sse(id: number, event: string, data: unknown = {}): string {
  return `id: ${id}\nevent: ${event}\ndata: ${JSON.stringify(data)}\n\n`;
}

/** TEST-ONLY fetch stub: the first matching route answers; unmatched calls fail the test loudly. */
export function stubFetch(...routes: Route[]) {
  const calls: { url: string; init: RequestInit }[] = [];
  const fn = vi.fn(async (input: RequestInfo | URL, init: RequestInit = {}) => {
    const url = typeof input === 'string' ? input : input instanceof URL ? input.toString() : input.url;
    calls.push({ url, init });
    for (const r of routes) {
      const res = await r(url, init);
      if (res) return res;
    }
    throw new Error(`unexpected fetch ${init.method ?? 'GET'} ${url}`);
  });
  vi.stubGlobal('fetch', fn);
  return { fn, calls };
}

export function header(init: RequestInit, name: string): string | undefined {
  const h = init.headers as Record<string, string> | undefined;
  if (!h) return undefined;
  const key = Object.keys(h).find((k) => k.toLowerCase() === name.toLowerCase());
  return key ? h[key] : undefined;
}

export function renderApp(ui: ReactNode, { identity = null, path = '/' }: { identity?: Identity | null; path?: string } = {}) {
  setAccessToken(identity ? 'test-token' : null);
  return render(
    <Providers identity={identity}>
      <MemoryRouter initialEntries={[path]}>{ui}</MemoryRouter>
    </Providers>,
  );
}
