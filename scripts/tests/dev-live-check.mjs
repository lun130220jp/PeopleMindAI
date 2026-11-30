// Explicit live check: run only with a managed gateway and a temporary relay to a real backend.
// Credentials/tokens remain in memory and are never printed.
import fs from 'node:fs';
import assert from 'node:assert/strict';
import { test } from 'node:test';
import { ROOT } from '../dev.mjs';
import path from 'node:path';

const gateway = 'http://127.0.0.1:18080';
const relay = 'http://127.0.0.1:18081';
const get = (url, options) => fetch(url, { ...options, signal: AbortSignal.timeout(10000) });

test('public development gateway blocks internal and actuator routes', async () => {
  for (const route of ['/internal/v1/jobs/claim', '/actuator/health']) {
    assert.equal((await get(gateway + route)).status, 404);
  }
});

test('TCP relay forwards real Java readiness and retains authentication', async () => {
  assert.equal((await get(relay + '/actuator/health/readiness')).status, 200);
  assert.ok([401, 403].includes((await get(relay + '/api/v1/auth/me')).status));
});

test('gateway and relay both support real authenticated backend requests', async () => {
  const line = fs.readFileSync(path.join(ROOT, 'secrets/demo-credentials.txt'), 'utf8')
    .split(/\r?\n/).find(value => value.startsWith('apex,alice,'));
  assert.ok(line, 'Synthetic demo credentials must already be initialized');
  const password = line.split(',').slice(2).join(',');
  for (const base of [gateway, relay]) {
    const login = await get(base + '/api/v1/auth/login', { method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ tenantCode: 'apex', username: 'alice', password }) });
    assert.equal(login.status, 200, 'Real database-backed login must succeed');
    const { accessToken } = await login.json();
    assert.ok(typeof accessToken === 'string');
    const headers = { Authorization: `Bearer ${accessToken}` };
    try {
      const me = await get(base + '/api/v1/auth/me', { headers });
      assert.equal(me.status, 200);
      const identity = await me.json();
      assert.ok(identity.tenantCode === 'apex' && identity.username === 'alice', 'Trusted identity must be retained');
    } finally {
      await get(base + '/api/v1/auth/logout', { method: 'POST', headers });
    }
  }
});
