import { execFileSync } from "node:child_process";
import { expect, test } from "@playwright/test";
import {
  apiToken,
  expectSettled,
  openNav,
  ROOT,
  signIn,
  sql,
  until,
  uuid,
} from "./support";

/**
 * E2E-17 "SSE client reconnect: no persisted agent event is lost". A real report agent job streams its
 * events to the browser through Nginx; mid-run the Nginx container is restarted, which drops the live connection.
 * The browser reconnects with Last-Event-ID and the server replays what was persisted meanwhile. At the end the
 * events shown in the page are exactly the persisted agent_events of the job: same sequence numbers, in order, no
 * gaps and no duplicates.
 */
test("E2E-17 the live job view survives a dropped connection without losing or repeating events", async ({
  page,
}) => {
  // the local model writes the report on the same 2 CPUs as the browser (see reports.spec.ts)
  test.setTimeout(1_800_000);
  await signIn(page, "apex", "john");
  await openNav(page, "Reports");
  await expectSettled(page);
  await page.getByRole("button", { name: "Generate" }).click();
  const dialog = page.getByRole("dialog");
  await expect(dialog).toContainText("Generate monthly HR report");
  await dialog.getByRole("button", { name: "Generate" }).click();
  await dialog
    .getByRole("link", { name: "Follow the agent task live" })
    .click();
  await expect(page).toHaveURL(/\/agent-jobs\?job=/);
  const jobId = uuid(new URL(page.url()).searchParams.get("job")!);
  const events = page.getByTestId("job-events");
  try {
    await expect(events).toContainText("Live events: live", {
      timeout: 240_000,
    });
    await expect(events.locator(".ant-timeline-item").first()).toBeVisible({
      timeout: 240_000,
    });
    const terminalBefore = sql(
      `select status from agent_jobs where id = '${jobId}'`,
    )[0];
    expect(["QUEUED", "RUNNING"]).toContain(terminalBefore);

    // drop the connection: stop the reverse proxy the browser talks to, keep it down until the worker has
    // persisted at least one new event (bounded by the client's retry budget of ~75 s), then bring it back.
    // Up to three outages, so that one of them provably spans a persisted event.
    const maxSeq = () =>
      Number(
        sql(
          `select coalesce(max(sequence_no), 0) from agent_events where job_id = '${jobId}'`,
        )[0],
      );
    const persistedDuringOutage: number[] = [];
    for (
      let outage = 0;
      outage < 3 && persistedDuringOutage.length === 0;
      outage += 1
    ) {
      const before = maxSeq();
      execFileSync("docker", ["compose", "stop", "frontend"], {
        cwd: ROOT,
        stdio: "ignore",
      });
      try {
        await expect(events).toContainText("Live events: reconnecting", {
          timeout: 30_000,
        });
        const deadline = Date.now() + 45_000;
        while (Date.now() < deadline && maxSeq() === before) {
          await new Promise((r) => setTimeout(r, 1_000));
        }
        const after = maxSeq();
        for (let n = before + 1; n <= after; n += 1)
          persistedDuringOutage.push(n);
      } finally {
        execFileSync("docker", ["compose", "start", "frontend"], {
          cwd: ROOT,
          stdio: "ignore",
        });
      }
      await expect(events).toContainText("Live events: live", {
        timeout: 120_000,
      });
    }
    test
      .info()
      .annotations.push({
        type: "persisted during outage",
        description: persistedDuringOutage.join(","),
      });
    expect(persistedDuringOutage.length).toBeGreaterThan(0);

    // let the run reach its HITL pause (or fail closed); the server then ends the stream
    await until(
      () =>
        sql(`select status from agent_jobs where id = '${jobId}'
                            and status in ('WAITING_APPROVAL', 'FAILED', 'CANCELLED', 'COMPLETED')`)[0],
      1_200_000,
      "report job pause or end",
    );
    await expect(events).toContainText(/Live events: (paused|closed)/, {
      timeout: 180_000,
    });

    const persisted = sql(
      `select sequence_no from agent_events where job_id = '${jobId}' order by sequence_no`,
    ).map(Number);
    const shown = (
      await events.locator(".ant-timeline-item").allInnerTexts()
    ).map((t) => Number(/#(\d+)/.exec(t)?.[1] ?? NaN));
    expect(shown).toEqual(persisted);
    // the events persisted while the connection was down were replayed after the reconnect, not lost
    expect(shown).toEqual(expect.arrayContaining(persistedDuringOutage));
  } finally {
    // TEST-ONLY clean-up: do not leave a pending report approval behind
    const token = await apiToken("apex", "john");
    const base = process.env.E2E_BASE_URL ?? "http://127.0.0.1:3000";
    await fetch(`${base}/api/v1/agent-jobs/${jobId}/cancel`, {
      method: "POST",
      headers: { Authorization: `Bearer ${token}` },
    }).catch(() => undefined);
  }
});
