import { expect, test } from '@playwright/test';
import { expectSettled, goClient, navItem, openNav, signIn } from './support';

/** E2E-01 and spec 8.6: every role signs in, sees its own tenant, only its own menu entries, and every page it can
 *  open renders without an error state against the real backend (this also checks the frontend DTO shapes). */
const ROLES: { tenant: string; user: string; title: RegExp; has: string[]; hasNot: string[] }[] = [
  { tenant: 'apex', user: 'david', title: /Apex · Employee/, has: ['AI Chat', 'HR Assistant', 'Knowledge'],
    hasNot: ['Approvals', 'Reports', 'Administration'] },
  { tenant: 'apex', user: 'john', title: /Apex · Manager/, has: ['Approvals', 'Reports'], hasNot: ['Administration'] },
  { tenant: 'apex', user: 'helen', title: /Apex · HR Manager/, has: ['Approvals', 'Reports'],
    hasNot: ['Administration'] },
  { tenant: 'apex', user: 'mary', title: /Apex · HR Officer/, has: ['Knowledge'], hasNot: ['Administration'] },
  { tenant: 'apex', user: 'alice', title: /Apex · Administrator/, has: ['Administration'], hasNot: [] },
  { tenant: 'nova', user: 'tom', title: /Nova · Administrator/, has: ['Administration'], hasNot: [] },
];

for (const r of ROLES) {
  test(`E2E-01 ${r.tenant}/${r.user}: tenant dashboard, role menu, every page renders`, async ({ page }) => {
    await signIn(page, r.tenant, r.user);
    await expect(page.getByTestId('top-bar-title')).toHaveText(r.title);
    await expectSettled(page);
    for (const label of r.has) await expect(navItem(page, label)).toBeVisible();
    for (const label of r.hasNot) await expect(navItem(page, label)).toHaveCount(0);

    const labels = (await page.getByRole('menuitem').allInnerTexts()).map((t) => t.trim().split('\n')[0]!.trim());
    expect(labels.length).toBeGreaterThan(3);
    for (const label of labels) {
      await openNav(page, label);
      await expectSettled(page);
    }
    if (r.user === 'alice' || r.user === 'tom') {
      for (const tab of ['Groups', 'Model policy', 'Audit', 'Workflow delivery', 'Users & roles']) {
        await page.getByRole('tab', { name: tab }).click();
        await expectSettled(page);
      }
    }
  });
}

test('spec 8.6: a direct URL to a page the role cannot use shows Permission Denied', async ({ page }) => {
  await signIn(page, 'apex', 'peter');
  for (const path of ['/admin', '/approvals', '/reports']) {
    await goClient(page, path);
    await expect(page.getByTestId('state-forbidden')).toBeVisible();
  }
});

test('E2E-01: a wrong password is refused with a generic message', async ({ page }) => {
  await page.goto('/');
  await page.getByLabel('Tenant Code', { exact: true }).fill('apex');
  await page.getByLabel('Username', { exact: true }).fill('nobody-e2e');
  await page.getByLabel('Password', { exact: true }).fill('wrong-password-e2e');
  await page.getByRole('button', { name: 'Sign in' }).click();
  await expect(page.getByRole('alert')).toHaveText(/Invalid tenant, username or password/);
});
