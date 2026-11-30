import { expect, test, type Page } from '@playwright/test';
import { expectSettled, openNav, resetDavidLeave, signIn, sql, until, uuid } from './support';

/**
 * E2E-07..E2E-11 through the browser, plus spec 9.9 "Notifications: the correct user receives them": david
 * drafts and confirms two leave requests in the HR page, john rejects one and approves the other in the Approvals
 * page, and the real outbox -> n8n WF-01 / WF-02 -> Notification API chain puts each notification in the right
 * inbox. TEST-ONLY reset of david's requests in this window before and after (scripts/n8n_workflow_check.py idem).
 */
const WINDOW: [string, string] = ['2026-12-21', '2026-12-23'];
test.beforeAll(() => resetDavidLeave(...WINDOW));
test.afterAll(() => resetDavidLeave(...WINDOW));

async function stat(page: Page, title: string): Promise<number> {
  const card = page.locator('.ant-statistic').filter({ has: page.locator('.ant-statistic-title', { hasText: title }) });
  return Number((await card.locator('.ant-statistic-content-value').innerText()).trim());
}

async function apply(page: Page, from: string, to: string, days: number) {
  await page.getByPlaceholder('Start date').click();
  await page.getByPlaceholder('Start date').fill(from);
  await page.getByPlaceholder('Start date').press('Enter');
  await page.getByPlaceholder('End date').fill(to);
  await page.getByPlaceholder('End date').press('Enter');
  await page.getByRole('button', { name: 'Check' }).click();
  // bordered Descriptions render a table row: "Working days <n> Available <n> Remaining after <n>"
  await expect(page.getByRole('row', { name: new RegExp(`^Working days ${days} Available`) })).toBeVisible();
  await page.getByRole('button', { name: 'Create draft' }).click();
  await expect(page.getByTestId('leave-draft')).toBeVisible();
}

function requestId(from: string): string | null {
  return sql(`select lr.id from leave_requests lr join employees e on e.id = lr.employee_id
               where e.employee_no = 'APX-0091' and lr.start_date = '${from}' and lr.status <> 'DRAFT'
               order by lr.created_at desc limit 1`)[0] ?? null;
}

function recipients(aggregateId: string, eventType: string): string[] {
  return sql(`select u.username from notifications n join outbox_events o on o.id = n.event_id
               join users u on u.id = n.recipient_id
               where o.aggregate_id = '${uuid(aggregateId)}' and o.event_type = '${eventType}'
                 and o.delivery_status = 'DELIVERED' order by 1`);
}

test('HR draft / confirm, manager reject + approve, notifications reach the right users', async ({ browser }) => {
  const david = await browser.newPage();
  await signIn(david, 'apex', 'david');
  await openNav(david, 'HR Assistant');
  await expectSettled(david);
  const available0 = await stat(david, 'Available');
  const reserved0 = await stat(david, 'Pending (reserved)');
  const approved0 = await stat(david, 'Approved');

  // E2E-08: a draft does not touch the balance
  await apply(david, '2026-12-22', '2026-12-23', 2);
  expect(sql(`select reserved_days from leave_balances b join employees e on e.id = b.employee_id
               where e.employee_no = 'APX-0091' and b.year = 2026`)[0]).toBe(String(reserved0));
  // the page keeps the draft card until the user confirms or discards it
  await david.getByRole('button', { name: 'Confirm and submit' }).click();
  // E2E-09: pending request, days reserved
  await expect(david.getByText('Leave request submitted. Your manager has been notified.')).toBeVisible();
  await expect.poll(() => stat(david, 'Pending (reserved)')).toBe(reserved0 + 2);
  const rejectId = requestId('2026-12-22')!;

  await apply(david, '2026-12-21', '2026-12-21', 1);
  await david.getByRole('button', { name: 'Confirm and submit' }).click();
  await expect(david.getByText('Leave request submitted. Your manager has been notified.')).toBeVisible();
  const approveId = requestId('2026-12-21')!;
  await expect.poll(() => stat(david, 'Pending (reserved)')).toBe(reserved0 + 3);

  // LEAVE_SUBMITTED -> WF-01 -> only john
  expect(await until(() => recipients(rejectId, 'LEAVE_SUBMITTED').length > 0, 60_000, 'submit notification')).toBe(true);
  expect(recipients(rejectId, 'LEAVE_SUBMITTED')).toEqual(['john']);
  expect(await until(() => recipients(approveId, 'LEAVE_SUBMITTED').length > 0, 60_000, 'submit 2')).toBe(true);

  // one browser page at a time: two open pages next to the local model pushed the 2-CPU / 8 GB sandbox into memory
  // thrashing (a sign-in took over 60 s to render), so david's page is closed while john decides
  await david.close();
  const john = await browser.newPage();
  await signIn(john, 'apex', 'john');
  await openNav(john, 'Notifications');
  await expectSettled(john);
  await expect(john.getByText('A leave request is waiting for your approval').first()).toBeVisible();

  await openNav(john, 'Approvals');
  await expectSettled(john);
  // E2E-11: reject with a reason
  await john.getByRole('row', { name: /2026-12-22 to 2026-12-23/ }).click();
  await john.getByRole('button', { name: 'Reject' }).click();
  await expect(john.getByRole('alert')).toHaveText('A reason is required to reject.');
  await john.getByLabel('Decision reason', { exact: true }).fill('E2E: team coverage in that week');
  await john.getByRole('button', { name: 'Reject' }).click();
  await expect(john.locator('.ant-tag', { hasText: 'REJECTED' }).first()).toBeVisible();
  // E2E-10: approve
  await john.getByRole('row', { name: /2026-12-21 to 2026-12-21/ }).click();
  await john.getByRole('button', { name: 'Approve' }).click();
  await expect(john.locator('.ant-tag', { hasText: 'APPROVED' }).first()).toBeVisible();

  // LEAVE_REJECTED / LEAVE_APPROVED -> WF-02 -> only david
  await until(() => recipients(rejectId, 'LEAVE_REJECTED').length > 0, 60_000, 'reject notification');
  await until(() => recipients(approveId, 'LEAVE_APPROVED').length > 0, 60_000, 'approve notification');
  expect(recipients(rejectId, 'LEAVE_REJECTED')).toEqual(['david']);
  expect(recipients(approveId, 'LEAVE_APPROVED')).toEqual(['david']);
  await john.close();

  const david2 = await browser.newPage();
  await signIn(david2, 'apex', 'david');
  await openNav(david2, 'Notifications');
  await expectSettled(david2);
  await expect(david2.getByText('Your leave request was rejected').first()).toBeVisible();
  await expect(david2.getByText('Your leave request was approved').first()).toBeVisible();
  await david2.getByRole('button', { name: 'Open' }).first().click();     // marks read and opens the HR page
  await expectSettled(david2);
  await expect(david2.getByRole('row', { name: /2026-12-22.*REJECTED.*E2E: team coverage/ })).toBeVisible();
  await expect(david2.getByRole('row', { name: /2026-12-21.*APPROVED/ })).toBeVisible();
  // reserved days released, the approved day deducted
  await expect.poll(() => stat(david2, 'Pending (reserved)')).toBe(reserved0);
  await expect.poll(() => stat(david2, 'Approved')).toBe(approved0 + 1);
  await expect.poll(() => stat(david2, 'Available')).toBe(available0 - 1);
});
