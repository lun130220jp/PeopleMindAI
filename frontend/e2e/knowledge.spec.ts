import { expect, test, type Page } from "@playwright/test";
import {
  apiToken,
  expectSettled,
  goClient,
  makePdf,
  openNav,
  signIn,
  sql,
  until,
  uuid,
} from "./support";

/**
 * E2E-02 / E2E-05 / E2E-06 through the browser with the real ingestion pipeline (Tika -> chunker -> local
 * embedding model -> Qdrant) and the real hybrid + rerank retrieval with the local chat model.
 *
 * Who uploads: the spec names an "Admin"; in this implementation the ADMIN role has no implicit content access
 * (AccessEvaluator), so the upload is done by helen, the HR owner of the "Company Policies" knowledge base
 * (knowledge:manage). The probe document is RESTRICTED: david (an employee who can read the knowledge base) can find
 * it only while he holds an explicit document grant.
 *
 * The probe is a TEST-ONLY PDF with a unique code word; it is deleted through the API afterwards.
 */
const RUN = Date.now().toString(36).toUpperCase();
const TITLE = `E2E Probe Visitor Parking ${RUN}`;
const CODE = `AURORA-${RUN}`;
const QUESTION = `What is the visitor parking code for the Kowloon office (E2E probe ${RUN})?`;
let documentId = "";

test.afterAll(async () => {
  if (!documentId) return;
  const token = await apiToken("apex", "helen");
  const base = process.env.E2E_BASE_URL ?? "http://127.0.0.1:3000";
  await fetch(`${base}/api/v1/documents/${uuid(documentId)}`, {
    method: "DELETE",
    headers: { Authorization: `Bearer ${token}` },
  });
});

async function openPolicies(page: Page) {
  // leave the page first, so the document list is mounted and fetched again: the page has no live permission
  // refresh, and clicking the current menu item would not re-mount it (a full reload would sign out - the token is
  // in memory only)
  await goClient(page, "/notifications");
  await expectSettled(page);
  await openNav(page, "Knowledge");
  await expectSettled(page);
  await page
    .locator(".ant-list-item", { hasText: "Company Policies" })
    .first()
    .click();
  await expect(
    page.locator(".ant-card-head", { hasText: "Company Policies" }),
  ).toBeVisible();
  await expectSettled(page);
}

async function ask(page: Page, question: string) {
  await openNav(page, "AI Chat");
  await expectSettled(page);
  await page.getByRole("button", { name: "New" }).click();
  await page.getByLabel("Message", { exact: true }).fill(question);
  await page.getByRole("button", { name: "Send" }).click();
  await expect(page.getByLabel("Message", { exact: true })).toBeDisabled();
  await expect(page.getByLabel("Message", { exact: true })).toBeEnabled({
    timeout: 300_000,
  });
  const answer = page.getByTestId("message-assistant").last();
  await expect(answer).not.toHaveText("…");
  return answer;
}

async function shareDialog(page: Page) {
  const row = page.getByRole("row", { name: new RegExp(TITLE) });
  await row.getByRole("button", { name: "Share" }).click();
  const dialog = page.getByRole("dialog", {
    name: new RegExp(`Share .${TITLE}.`),
  });
  await expect(dialog).toBeVisible();
  return dialog;
}

test.describe.configure({ mode: "serial" });

test("E2E-02 a knowledge owner uploads a PDF in the browser and it becomes READY", async ({
  page,
}) => {
  test.setTimeout(900_000);
  await signIn(page, "apex", "helen");
  await openPolicies(page);
  await page.getByRole("button", { name: "Upload document" }).click();
  const dialog = page.getByRole("dialog", { name: "Upload document" });
  await dialog.locator("input[type=file]").setInputFiles({
    name: `e2e-probe-${RUN}.pdf`,
    mimeType: "application/pdf",
    buffer: makePdf([
      `${TITLE}`,
      `The visitor parking code for the Kowloon office is ${CODE}.`,
      "Visitors must register at the reception desk before using the visitor parking.",
      `This probe document exists only for the browser end-to-end test run ${RUN}.`,
    ]),
  });
  await dialog.locator('input[maxlength="300"]').fill(TITLE);
  // Access: restricted, explicit grants only
  await dialog
    .locator(".ant-form-item", { hasText: "Access" })
    .locator(".ant-select")
    .click();
  await page
    .locator(".ant-select-item-option", {
      hasText: "Restricted (only explicit grants)",
    })
    .click();
  await dialog.getByRole("button", { name: "Upload" }).click();
  await expect(dialog).toBeHidden();

  const row = page.getByRole("row", { name: new RegExp(TITLE) });
  await expect(row).toBeVisible();
  // the list polls every 5 s while a document is processing; embedding runs on the CPU model
  await expect(row.locator(".ant-tag", { hasText: /^READY$/ })).toBeVisible({
    timeout: 600_000,
  });
  documentId = uuid(
    sql(`select d.id from documents d join tenants t on t.id = d.tenant_id
                         where t.code = 'apex' and d.title = '${TITLE}' and d.deleted_at is null`)[0] ??
      "",
  );
  const chunks = Number(
    sql(`select coalesce(sum(v.chunk_count), 0) from document_versions v
                             where v.document_id = '${documentId}' and v.status = 'READY'`)[0],
  );
  expect(chunks).toBeGreaterThan(0);
  expect(
    sql(`select acl_mode from documents where id = '${documentId}'`)[0],
  ).toBe("RESTRICTED");
});

test("E2E-05 / E2E-06 share the restricted PDF with david, then revoke: his next search no longer finds it", async ({
  browser,
}) => {
  test.setTimeout(1_800_000);
  expect(documentId, "E2E-02 uploaded the probe").toBeTruthy();
  const davidId = uuid(
    sql(`select u.id from users u join tenants t on t.id = u.tenant_id
                            where t.code = 'apex' and u.username = 'david'`)[0] ??
      "",
  );
  const helen = await browser.newPage();
  await signIn(helen, "apex", "helen");
  await openPolicies(helen);

  // before any grant: david cannot see the document in the list
  const david = await browser.newPage();
  await signIn(david, "apex", "david");
  await openPolicies(david);
  await expect(david.getByRole("row", { name: new RegExp(TITLE) })).toHaveCount(
    0,
  );

  // E2E-05: helen grants david READ
  let dialog = await shareDialog(helen);
  await dialog.getByLabel("Principal id").fill(davidId);
  await dialog.getByRole("button", { name: "Add grant" }).click();
  await expect(dialog.getByRole("row", { name: /USER .* READ/ })).toBeVisible();
  await dialog.getByRole("button", { name: "Close" }).click();

  // david now sees the document and the RAG answer cites it
  await openPolicies(david);
  await expect(
    david.getByRole("row", { name: new RegExp(TITLE) }),
  ).toBeVisible();
  const shared = await ask(david, QUESTION);
  await expect(shared).toContainText(CODE);
  const panel = david.getByTestId("citation-panel");
  await expect(panel.locator("a", { hasText: TITLE }).first()).toBeVisible();

  // E2E-06: helen removes the grant
  await openPolicies(helen);
  dialog = await shareDialog(helen);
  await dialog.getByRole("button", { name: "Remove grant" }).click();
  await expect(dialog.getByText("No explicit grants")).toBeVisible();
  await dialog.getByRole("button", { name: "Close" }).click();
  await until(
    () =>
      sql(
        `select count(*) from access_grants where resource_id = '${documentId}'`,
      )[0] === "0",
    30_000,
    "grant removed",
  );

  // the next search (a new conversation, so no chat memory) cannot retrieve it any more
  const revoked = await ask(david, QUESTION);
  await expect(revoked).not.toContainText(CODE);
  await expect(
    david.getByTestId("citation-panel").locator("a", { hasText: TITLE }),
  ).toHaveCount(0);
  await openPolicies(david);
  await expect(david.getByRole("row", { name: new RegExp(TITLE) })).toHaveCount(
    0,
  );
});
