import { expect, test, type Page } from '@playwright/test';
import { expectSettled, openNav, signIn } from './support';

/** E2E-03 / E2E-04 with the real local model and the real hybrid + rerank retrieval: the same question gives each
 *  tenant its own policy, with citations that open the cited chunk (ACL re-checked by the server). */
async function ask(page: Page, question: string) {
  await openNav(page, 'AI Chat');
  await expectSettled(page);
  await page.getByLabel('Message', { exact: true }).fill(question);
  await page.getByRole('button', { name: 'Send' }).click();
  // the answer streams over SSE, then the stored (validated) answer replaces the stream
  await expect(page.getByLabel('Message', { exact: true })).toBeDisabled();
  await expect(page.getByLabel('Message', { exact: true })).toBeEnabled({ timeout: 300_000 });
  const answer = page.getByTestId('message-assistant').last();
  await expect(answer).not.toHaveText('…');
  return answer;
}

/** Opens the cited chunk in the citation panel and checks its text (fetched from the server with an ACL check). */
async function openCitation(page: Page, title: RegExp, text: RegExp) {
  const panel = page.getByTestId('citation-panel');
  const link = panel.locator('a', { hasText: title }).first();
  await expect(link).toBeVisible();
  await link.click();
  await expect(panel.locator('div.ant-typography').filter({ hasText: text }).first()).toBeVisible();
}

test('E2E-03 apex/david: knowledge question -> correct answer with a citation that opens its chunk', async ({ page }) => {
  await signIn(page, 'apex', 'david');
  const answer = await ask(page, '公司基本年假有多少日？');
  await expect(answer).toContainText('15');
  await expect(answer.locator('.ant-tag-blue').first()).toBeVisible();
  await openCitation(page, /Annual Leave Policy/, /15/);
  // the conversation is listed and reopens with the stored answer
  await expect(page.getByText('No conversations yet')).toHaveCount(0);
});

test('E2E-04 nova/jack: the same question returns Nova\'s own policy', async ({ page }) => {
  await signIn(page, 'nova', 'jack');
  const answer = await ask(page, '公司基本年假有多少日？');
  await expect(answer).toContainText('18');
  await expect(answer).not.toContainText(/\b15\b/);
  await openCitation(page, /Annual Leave Policy/, /18/);
});
