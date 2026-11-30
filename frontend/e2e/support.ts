/* TEST-ONLY helpers for the browser E2E suite: demo credentials, sign-in, read-only evidence SQL and demo-data
 * reset. Nothing here is used by the application. */
import { execFileSync } from 'node:child_process';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, type Locator, type Page } from '@playwright/test';

export const ROOT = resolve(import.meta.dirname, '../..');

let creds: Map<string, string> | null = null;
function password(tenant: string, user: string): string {
  if (!creds) {
    creds = new Map(
      readFileSync(resolve(ROOT, 'secrets/demo-credentials.txt'), 'utf8')
        .split('\n')
        .filter((l) => l && !l.startsWith('#'))
        .map((l) => l.split(','))
        .filter((r) => r.length >= 3)
        .map((r) => [`${r[0]}/${r[1]}`, r[2]!.trim()] as [string, string]),
    );
  }
  const p = creds.get(`${tenant}/${user}`);
  if (!p) throw new Error(`no demo password for ${tenant}/${user}`);
  return p;
}

/** Signs in through the real login form. The token stays in page memory, so tests navigate client-side only. */
export async function signIn(page: Page, tenant: string, user: string): Promise<void> {
  await page.goto('/');
  await page.getByLabel('Tenant Code', { exact: true }).fill(tenant);
  await page.getByLabel('Username', { exact: true }).fill(user);
  await page.getByLabel('Password', { exact: true }).fill(password(tenant, user));
  await page.getByRole('button', { name: 'Sign in' }).click();
  // generous: in the 2-CPU sandbox the first render after sign-in stalled for up to a minute while the model ran
  await expect(page.getByTestId('top-bar-title')).toBeVisible({ timeout: 120_000 });
}

/** Client-side navigation (a full reload would end the in-memory session by design). */
export async function goClient(page: Page, path: string): Promise<void> {
  await page.evaluate((p) => {
    window.history.pushState({}, '', p);
    window.dispatchEvent(new PopStateEvent('popstate'));
  }, path);
}

/**
 * A side-navigation entry by its visible label. The accessible name also carries the icon's aria-label
 * ("message AI Chat"), so match on the item's text instead.
 */
export function navItem(page: Page, label: string): Locator {
  // optional trailing unread badge ("Notifications 3", "99+")
  return page.getByRole('menuitem').filter({ hasText: new RegExp(`^\\s*${label}[\\s\\d+]*$`) });
}

export async function openNav(page: Page, label: string): Promise<void> {
  await navItem(page, label).click();
}

/** Waits until no loading skeleton is shown, then asserts that no error / permission state is rendered. */
export async function expectSettled(page: Page): Promise<void> {
  await expect(page.getByTestId('state-loading')).toHaveCount(0, { timeout: 90_000 });
  await expect(page.getByTestId('state-error')).toHaveCount(0);
  await expect(page.getByTestId('state-forbidden')).toHaveCount(0);
}

function env(name: string): string {
  const v = process.env[name];
  if (!v) throw new Error(`${name} is not set (run scripts/frontend-e2e.sh)`);
  return v;
}

/** Evidence query as the application DB user inside the postgres container (values are never interpolated
 *  from page content: callers pass constants or UUIDs checked by uuid()). */
export function sql(query: string): string[] {
  const out = execFileSync(
    'docker',
    ['compose', 'exec', '-T', '-e', 'PGPASSWORD', 'postgres', 'psql', '-h', '127.0.0.1', '-U', env('DB_USER'), '-d',
      env('DB_NAME'), '-tAc', query],
    { cwd: ROOT, env: { ...process.env, PGPASSWORD: env('DB_PASSWORD') }, encoding: 'utf8' },
  );
  return out.split('\n').filter((l) => l.length > 0);
}

export function uuid(s: string): string {
  if (!/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(s)) throw new Error(`not a UUID: ${s}`);
  return s;
}

/** TEST-ONLY demo-data reset: removes david's leave requests in [from, to] (with their approvals, outbox rows and
 *  notifications) and restores his 2026 balance, in one transaction. Same approach as scripts/n8n_workflow_check.py. */
export function resetDavidLeave(from: string, to: string): void {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(from) || !/^\d{4}-\d{2}-\d{2}$/.test(to)) throw new Error('bad date');
  sql(`begin;
    create temp table x on commit drop as
      select lr.id, lr.status, lr.working_days, lr.employee_id
        from leave_requests lr join employees e on e.id = lr.employee_id join tenants t on t.id = lr.tenant_id
       where t.code = 'apex' and e.employee_no = 'APX-0091'
         and daterange(lr.start_date, lr.end_date, '[]') && daterange('${from}', '${to}', '[]');
    update leave_balances b set
           approved_days = b.approved_days - coalesce((select sum(working_days) from x where status = 'APPROVED'), 0),
           reserved_days = b.reserved_days
                           - coalesce((select sum(working_days) from x where status = 'PENDING_APPROVAL'), 0),
           version = b.version + 1, updated_at = now()
     where b.employee_id = (select distinct employee_id from x limit 1) and b.year = 2026;
    delete from notifications where event_id in (select id from outbox_events where aggregate_id in (select id from x));
    delete from outbox_events where aggregate_id in (select id from x);
    delete from approval_requests where resource_id in (select id from x);
    delete from job_confirmations where resource_id in (select id from x);
    delete from leave_requests where id in (select id from x);
    commit;`);
}

/** Polls until fn() returns a truthy value (or throws after timeoutMs). */
export async function until<T>(fn: () => T | Promise<T>, timeoutMs: number, label: string): Promise<NonNullable<T>> {
  const deadline = Date.now() + timeoutMs;
  for (;;) {
    const v = await fn();
    if (v) return v as NonNullable<T>;
    if (Date.now() > deadline) throw new Error(`timed out waiting for ${label}`);
    await new Promise((r) => setTimeout(r, 2000));
  }
}

/** TEST-ONLY API session for set-up / clean-up steps that the UI deliberately does not offer (e.g. deleting a probe
 *  document). Signs in through the same public login endpoint as the UI. */
export async function apiToken(tenant: string, user: string): Promise<string> {
  const base = process.env.E2E_BASE_URL ?? 'http://127.0.0.1:3000';
  const res = await fetch(`${base}/api/v1/auth/login`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ tenantCode: tenant, username: user, password: password(tenant, user) }),
  });
  if (!res.ok) throw new Error(`login ${tenant}/${user} failed: ${res.status}`);
  return ((await res.json()) as { accessToken: string }).accessToken;
}

/** A minimal, valid one-page PDF with the given ASCII lines (Helvetica), built byte by byte with a correct xref
 *  table - no PDF library needed. Used as a TEST-ONLY upload fixture. */
export function makePdf(lines: string[]): Buffer {
  const esc = (t: string) => t.replace(/[\\()]/g, (c) => `\\${c}`);
  const text = lines.map((l, i) => `BT /F1 12 Tf 72 ${720 - i * 18} Td (${esc(l)}) Tj ET`).join('\n');
  const objects = [
    '<< /Type /Catalog /Pages 2 0 R >>',
    '<< /Type /Pages /Kids [3 0 R] /Count 1 >>',
    '<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] /Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>',
    '<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>',
    `<< /Length ${Buffer.byteLength(text, 'latin1')} >>\nstream\n${text}\nendstream`,
  ];
  let out = '%PDF-1.4\n';
  const offsets: number[] = [];
  objects.forEach((o, i) => {
    offsets.push(Buffer.byteLength(out, 'latin1'));
    out += `${i + 1} 0 obj\n${o}\nendobj\n`;
  });
  const xref = Buffer.byteLength(out, 'latin1');
  out += `xref\n0 ${objects.length + 1}\n0000000000 65535 f \n`;
  out += offsets.map((o) => `${String(o).padStart(10, '0')} 00000 n \n`).join('');
  out += `trailer\n<< /Size ${objects.length + 1} /Root 1 0 R >>\nstartxref\n${xref}\n%%EOF\n`;
  return Buffer.from(out, 'latin1');
}

