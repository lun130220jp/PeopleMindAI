import { readFileSync } from 'node:fs';
import { expect, test, type Page } from '@playwright/test';
import { expectSettled, goClient, openNav, signIn, sql, until, uuid } from './support';

interface Period { headcount: number; newJoiners: number; departures: number; netChange: number; leaveUsageDays: number }
interface Snapshot {
  current: Period;
  previous: Period;
  headcountGrowth: number | null;
  departmentBreakdown: { departmentId: string; departmentName: string; current: Period; previous: Period }[];
}

async function kpi(page: Page, title: string): Promise<string> {
  const card = page.getByTestId('kpi-cards').locator('.ant-card').filter({
    has: page.locator('.ant-statistic-title', { hasText: new RegExp(`^${title}$`) }),
  });
  return (await card.locator('.ant-statistic-content').innerText()).trim();
}

async function expectKpis(page: Page, p: Period, prev: Period) {
  const rows: [string, keyof Period][] = [['Headcount', 'headcount'], ['New joiners', 'newJoiners'],
    ['Departures', 'departures'], ['Net change', 'netChange'], ['Leave usage \\(days\\)', 'leaveUsageDays']];
  for (const [title, key] of rows) {
    await expect.poll(() => kpi(page, title)).toBe(String(p[key]));
    const card = page.getByTestId('kpi-cards').locator('.ant-card').filter({
      has: page.locator('.ant-statistic-title', { hasText: new RegExp(`^${title}$`) }),
    });
    await expect(card).toContainText(`Previous: ${prev[key]}`);
  }
}

/** Spec 9.9 "Report UI: KPI / Charts - the numbers match the snapshot" and E2E-13 (download the published PDF). */
test('published report: KPI cards and charts equal the stored metric snapshot; PDF downloads', async ({ page }) => {
  const row = sql(`select r.id || '|' || ms.metrics_json::text from reports r join tenants t on t.id = r.tenant_id
                   join report_versions v on v.report_id = r.id join metric_snapshots ms on ms.id = v.metric_snapshot_id
                   where t.code = 'apex' and r.status = 'PUBLISHED' and r.scope_type = 'TENANT'
                   order by v.published_at desc nulls last limit 1`)[0];
  expect(row, 'a published apex tenant report exists (M6 evidence)').toBeTruthy();
  const [reportId, json] = [row!.slice(0, 36), row!.slice(37)];
  const snap = JSON.parse(json) as Snapshot;

  await signIn(page, 'apex', 'helen');
  await openNav(page, 'Reports');
  await expectSettled(page);
  await goClient(page, `/reports?report=${uuid(reportId)}`);
  await expectSettled(page);
  await expect(page.locator('.ant-tag', { hasText: 'PUBLISHED' }).first()).toBeVisible();
  await expectKpis(page, snap.current, snap.previous);
  expect(await kpi(page, 'Headcount growth')).toBe(
    snap.headcountGrowth === null ? 'N/A' : `${(snap.headcountGrowth * 100).toFixed(2)}%`,
  );
  // three ECharts canvases rendered from the same snapshot
  await expect(page.getByTestId('report-charts').locator('canvas')).toHaveCount(3);
  for (const c of await page.getByTestId('report-charts').locator('canvas').all()) {
    const box = await c.boundingBox();
    expect(box && box.width > 100 && box.height > 100).toBeTruthy();
  }

  // department filter: KPIs switch to that department's snapshot row
  const dept = snap.departmentBreakdown[0]!;
  await page.getByLabel('Department filter', { exact: true }).click();
  await page.locator('.ant-select-item-option', { hasText: dept.departmentName }).click();
  await expectKpis(page, dept.current, dept.previous);
  await expect(page.getByTestId('report-charts').locator('canvas')).toHaveCount(3);

  // E2E-13: the published PDF
  const [download] = await Promise.all([page.waitForEvent('download'), page.getByRole('button', { name: 'PDF' }).click()]);
  const file = await download.path();
  expect(readFileSync(file).subarray(0, 5).toString('latin1')).toBe('%PDF-');
});

/** Spec 9.9 "Agent Dashboard: SSE events show the execution status live" + report approval UI (reject). */
test('report generation from the UI: live SSE progress, then the HR manager rejects it in Approvals', async ({ browser }) => {
  // the local model runs on the same CPUs as the browser and the backend; while it writes the report every page
  // and API call slows down (2-CPU sandbox: plain GETs took 4-14 s), so this test gets a longer budget
  test.setTimeout(2_400_000);
  const john = await browser.newPage();
  await signIn(john, 'apex', 'john');
  const events = john.getByTestId('job-events');
  // the Java Report Validator fails a run closed when the small local model's text still breaks a rule after its
  // one repair (REPORT_VALIDATION_FAILED, about 1 in 4 M6 runs; docs/known-limitations.md). The user then starts
  // the report again, so the test does the same - at most 3 runs, each one recorded as an annotation.
  let jobId = '';
  for (let run = 1; ; run++) {
    await openNav(john, 'Reports');
    await expectSettled(john);
    await john.getByRole('button', { name: 'Generate' }).click();
    const dialog = john.getByRole('dialog');
    await expect(dialog).toContainText('Generate monthly HR report');
    await dialog.getByRole('button', { name: 'Generate' }).click();
    await dialog.getByRole('link', { name: 'Follow the agent task live' }).click();
    await expect(john).toHaveURL(/\/agent-jobs\?job=/);
    jobId = uuid(new URL(john.url()).searchParams.get('job')!);
    await expect(events).toContainText('Live events: live', { timeout: 240_000 });
    await expect(events).toContainText(/Tool .* started/, { timeout: 240_000 });
    const [status, errorCode] = (await until(() => {
      const r = sql(`select status || '|' || coalesce(error_code, '') from agent_jobs where id = '${jobId}'
                       and status in ('WAITING_APPROVAL', 'FAILED')`)[0];
      return r ? r.split('|') : null;
    }, 600_000, 'report job outcome'))!;
    test.info().annotations.push({ type: 'report run', description: `${run}: job ${jobId} -> ${status} ${errorCode}` });
    if (status === 'WAITING_APPROVAL') break;
    expect(errorCode).toBe('REPORT_VALIDATION_FAILED');
    // the failure reaches the live view too
    await expect(events).toContainText('REPORT_VALIDATION_FAILED', { timeout: 120_000 });
    expect(run, 'report runs that passed validation').toBeLessThan(3);
  }
  await expect(events).toContainText(/Waiting: /, { timeout: 120_000 });
  // the server ends the stream at the HITL pause; the view says so instead of reconnecting until it gives up
  await expect(events).toContainText('Live events: paused', { timeout: 60_000 });
  const firstCount = await events.locator('.ant-timeline-item').count();
  expect(firstCount).toBeGreaterThan(3);

  const reportId = sql(`select id from reports where agent_job_id = '${jobId}'`)[0]!;
  const approver = await until(
    () => sql(`select u.username from approval_requests a join users u on u.id = a.approver_id
               where a.resource_id = '${uuid(reportId)}' and a.status = 'PENDING'`)[0],
    60_000, 'report approval');
  expect(['helen', 'sam']).toContain(approver);

  // the 2-CPU / 8 GB sandbox runs the whole stack plus the local model; a second open browser page pushed it into
  // memory thrashing (clicks and API calls stalled for tens of seconds), so john's page is closed while the HR
  // manager decides and opened again afterwards. The in-place resume of a paused live view is covered by the
  // JobEventsPause unit test.
  await john.close();
  const hr = await browser.newPage();
  await signIn(hr, 'apex', approver);
  await openNav(hr, 'Approvals');
  await expectSettled(hr);
  // earlier runs may have left other pending report approvals: open the one that belongs to this report
  const rows = hr.getByRole('row', { name: /REPORT/ });
  const link = hr.getByRole('link', { name: 'Open report (KPIs and charts)' });
  let found = false;
  for (let i = 0; i < (await rows.count()) && !found; i++) {
    await rows.nth(i).click();
    await expect(link).toBeVisible();
    found = (await link.getAttribute('href')) === `/reports?report=${reportId}`;
  }
  expect(found, 'approval row of this report').toBe(true);
  await hr.getByLabel('Decision reason', { exact: true }).fill('E2E: please re-check the leave figures');
  await hr.getByRole('button', { name: 'Reject' }).click();
  await expect(hr.locator('.ant-tag', { hasText: 'REJECTED' }).first()).toBeVisible();
  await hr.close();

  // REPORT_REJECTED -> WF-02 -> the report subscribers: deciding approver + creator (ADR-019)
  const rec = await until(() => {
    const r = sql(`select u.username from notifications n join outbox_events o on o.id = n.event_id
                   join users u on u.id = n.recipient_id where o.aggregate_id = '${uuid(reportId)}'
                   and o.event_type = 'REPORT_REJECTED' order by 1`);
    return r.length > 0 ? r : null;
  }, 90_000, 'report rejected notification');
  expect(rec).toEqual([approver, 'john'].sort());

  // john again: the job's live view replays the whole run up to the terminal event, then closes
  const john2 = await browser.newPage();
  await signIn(john2, 'apex', 'john');
  await goClient(john2, `/agent-jobs?job=${jobId}`);
  const events2 = john2.getByTestId('job-events');
  await expect(events2).toContainText('Live events: closed', { timeout: 120_000 });
  await expect(events2).toContainText(/Waiting: .*Completed/s);
  await openNav(john2, 'Notifications');
  await expectSettled(john2);
  await expect(john2.getByText('A monthly HR report was rejected').first()).toBeVisible();
});
