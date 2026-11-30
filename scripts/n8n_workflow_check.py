"""Live notification-workflow check against the running Docker Compose stack: the real backend outbox
dispatcher calls the real n8n WF-01 / WF-02 webhooks, and n8n calls the real Notification API. No doubles.
Checks three active n8n workflows, notification recipients, the n8n trust boundary and outbox delivery
(retry 5 / 15 / 60 / 300 s, DEAD_LETTER and admin redelivery).

Business clock 2026-11-24. Apex users: david (employee, manager john), peter (employee), john (IT manager),
helen / sam (HR managers), alice (admin); nova: tom (admin).

  N01  WF-01 / WF-02 / WF-03 are imported and active in n8n
  N02  david submits leave (REST draft + confirm) -> LEAVE_SUBMITTED delivered by WF-01 -> exactly john is notified;
       the body n8n received (read from n8n's not yet purged execution record) holds identifiers only
  N03  john approves -> LEAVE_APPROVED via WF-02 -> only david is notified
  N04  second request, john rejects -> LEAVE_REJECTED -> only david is notified
  N05  third request, david cancels -> LEAVE_CANCELLED -> only john is notified
  N06  replaying a delivered event to the webhook creates nothing new (created 0 / existing 1)
  N07  trust boundary: webhook without / with a wrong secret -> 403; LEAVE_SUBMITTED sent to WF-02 -> rejected
       (UNMAPPED audience); an event id claimed for the other tenant -> rejected; Notification API without the
       service credential -> 401; nova users see none of these notifications
  N08  inbox API: john sees his notification, peter cannot mark it read (404), john can (readAt set)
  N09  n8n stopped -> a new LEAVE_SUBMITTED event is retried with backoff 5/15/60/300 s and becomes DEAD_LETTER
       after 5 attempts; john gets nothing; a non-admin cannot redeliver (403), nova's admin gets 404; n8n started
       -> alice redelivers -> delivered once -> john notified once
  N10  report flow (real agent): john generates the IT report -> REPORT_WAITING_APPROVAL -> the assigned HR
       manager is notified; the approver approves -> REPORT_PUBLISHED -> creator + approver notified, nobody else
  N11  n8n's execution history keeps no webhook input (it would contain the secret header): purged within 150 s

TEST-ONLY data hygiene: the leave cases use fixed December dates; before and after the run the script deletes
david's leave requests in that window (and their approvals / outbox rows / notifications) and restores his 2026
balance in one SQL transaction (demo-data reset, not an application path). Tokens/secrets are never written.
Usage: scripts/n8n-workflow-check.sh [--skip-dead-letter] [--skip-report]
"""
from __future__ import annotations

import datetime as dt
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from agent_live_check import ROOT, call, login, passwords, sql
from agent_report_check import (
    create_report,
    decide,
    pending_report_approvals,
    wait_status,
)
from pm_runtime import psql

OUT = ROOT / "docs/evidence/m7"
N8N = "http://127.0.0.1:5678"
WINDOW = ("2026-12-14", "2026-12-18")
SECRET = os.environ.get("N8N_WEBHOOK_SECRET", "")


def compose(*args: str) -> None:
    subprocess.run(["docker", "compose", *args], check=True, capture_output=True)


def uid(s: str) -> str:
    return str(uuid.UUID(s))  # values interpolated into SQL are always UUIDs


def restore_david() -> str:
    """TEST-ONLY: remove this check's requests for david in the window and recompute his 2026 balance."""
    q = f"""
    begin;
    create temp table x on commit drop as
      select lr.id, lr.status, lr.working_days, lr.employee_id
        from leave_requests lr join employees e on e.id = lr.employee_id join tenants t on t.id = lr.tenant_id
       where t.code = 'apex' and e.employee_no = 'APX-0091'
         and daterange(lr.start_date, lr.end_date, '[]') && daterange('{WINDOW[0]}', '{WINDOW[1]}', '[]');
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
    commit;"""
    return " ".join(sql(q))


def submit(token: str, day: str) -> dict:
    s, d = call("POST", "/api/v1/hr/leave-drafts", token, {"leaveType": "ANNUAL", "startDate": day, "endDate": day})
    if s != 201:
        raise SystemExit(f"draft failed: HTTP {s} {d.get('errorCode')}")
    s, c = call("POST", f"/api/v1/hr/leave-drafts/{d['id']}/confirm", token,
                {"version": d["version"], "idempotencyKey": str(uuid.uuid4())})
    if s != 200:
        raise SystemExit(f"confirm failed: HTTP {s} {c.get('errorCode')}")
    return c


def event(aggregate_id: str, event_type: str) -> dict | None:
    rows = sql(f"""select json_build_object('id', id, 'tenantId', tenant_id, 'status', delivery_status,
                     'attempts', attempt_count, 'error', last_error_code, 'aggregateType', aggregate_type,
                     'createdAt', created_at, 'payload', payload,
                     'nextInSeconds', round(extract(epoch from next_attempt_at - now())))
                     from outbox_events where aggregate_id = '{uid(aggregate_id)}' and event_type = '{event_type}'
                    order by created_at desc limit 1""")
    return json.loads(rows[0]) if rows else None


def wait_event(aggregate_id: str, event_type: str, statuses: set[str], timeout_s: int = 90) -> dict | None:
    deadline = time.monotonic() + timeout_s
    while True:
        e = event(aggregate_id, event_type)
        if (e and e["status"] in statuses) or time.monotonic() > deadline:
            return e
        time.sleep(1)


def recipients_of(event_id: str) -> list[str]:
    return sql(f"""select t.code||'/'||u.username from notifications n join users u on u.id = n.recipient_id
                    join tenants t on t.id = n.tenant_id where n.event_id = '{uid(event_id)}' order by 1""")


def webhook(path: str, body: dict, secret: str | None) -> tuple[int, dict]:
    h = {"Content-Type": "application/json"}
    if secret is not None:
        h["X-PeopleMind-Webhook-Secret"] = secret
    req = urllib.request.Request(f"{N8N}/webhook/{path}", data=json.dumps(body).encode(), headers=h, method="POST")
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            raw = r.read()
            return r.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            return e.code, {}
    except (urllib.error.URLError, ConnectionError, TimeoutError):
        return 0, {}


def wire_body(e: dict) -> dict:
    """The same identifiers-only body the dispatcher sends (outbox-event.schema.json)."""
    p = e["payload"]
    payload = {"recipientUserIds": p.get("recipientUserIds", [])}
    if isinstance(p.get("resourceVersion"), int):
        payload["resourceVersion"] = p["resourceVersion"]
    agg = sql(f"select aggregate_id from outbox_events where id = '{uid(e['id'])}'")[0]
    return {"eventId": e["id"], "eventType": None, "tenantId": e["tenantId"], "aggregateType": e["aggregateType"],
            "aggregateId": agg, "occurredAt": dt.datetime.now(dt.UTC).isoformat(), "schemaVersion": 1,
            "payload": payload}


def n8n_sql(query: str) -> list[str]:
    """Read-only query on n8n's own database (execution history) as n8n's DB user."""
    return psql("n8n", query)


def unflatten(text: str):
    """Decodes n8n's execution data (the 'flatted' format: every string inside an object is an array index)."""
    table = json.loads(text)
    done: dict[int, object] = {}

    def ref(i: int):
        if i in done:
            return done[i]
        v = table[i]
        if isinstance(v, dict):
            out: dict = {}
            done[i] = out
            out.update({k: (ref(int(x)) if isinstance(x, str) else x) for k, x in v.items()})
            return out
        if isinstance(v, list):
            lst: list = []
            done[i] = lst
            lst.extend(ref(int(x)) if isinstance(x, str) else x for x in v)
            return lst
        return v
    return ref(0)


def n8n_received(workflow_id: str, event_id: str) -> dict | None:
    """The body the n8n webhook node actually received for this event (n8n execution history)."""
    rows = n8n_sql(f"""select d.data from execution_entity e join execution_data d on d."executionId" = e.id
                       where e."workflowId" = '{workflow_id}' and d.data like '%{uid(event_id)}%'
                       order by e.id desc limit 1""")
    if not rows:
        return None
    # with saveDataSuccessExecution "none" n8n keeps only the start data: the webhook node's input item
    start = unflatten(rows[0])["executionData"]["nodeExecutionStack"][0]
    if start["node"]["name"] != "PeopleMind Event Webhook":
        return None
    return start["data"]["main"][0][0]["json"]["body"]


def approval_for(token: str, resource_id: str) -> dict | None:
    _, items = call("GET", "/api/v1/approvals?status=PENDING", token)
    return next((a for a in items if a.get("resourceId") == resource_id), None)


def wait_webhooks(timeout_s: int = 180) -> bool:
    """n8n registers published webhooks asynchronously after start: unauthenticated probe -> 403 once live."""
    deadline = time.monotonic() + timeout_s
    while time.monotonic() < deadline:
        a, _ = webhook("pm-leave-submitted", {}, None)
        b, _ = webhook("pm-business-event", {}, None)
        if a == 403 and b == 403:
            return True
        time.sleep(3)
    return False


def finish(case_id: str, checks: dict, t0: float, **extra) -> dict:
    ok = all(checks.values())
    print(f"{'PASS' if ok else 'FAIL'} {case_id} ({time.monotonic() - t0:.1f}s)")
    for k, v in checks.items():
        print(f"    {'ok ' if v else 'BAD'} {k}")
    return {"id": case_id, "passed": ok, "seconds": round(time.monotonic() - t0, 1), "checks": checks, **extra}


def main() -> int:
    skip_dlq = "--skip-dead-letter" in sys.argv
    skip_report = "--skip-report" in sys.argv
    if len(SECRET) < 32:
        raise SystemExit("N8N_WEBHOOK_SECRET missing")
    pw = passwords()
    tok = {u: login("apex", u, pw) for u in ("david", "peter", "john", "helen", "sam", "alice")}
    tom = login("nova", "tom", pw)
    out: dict = {"startedAt": dt.datetime.now(dt.UTC).isoformat(), "resetBefore": restore_david(), "cases": []}
    cases = out["cases"]

    # N01 -------------------------------------------------------------------------------------------------------
    t0 = time.monotonic()
    listed = subprocess.run(["docker", "compose", "exec", "-T", "n8n", "n8n", "list:workflow", "--active=true"],
                            capture_output=True, text=True, check=False).stdout
    cases.append(finish("N01 workflows imported and active", {
        "WF-01 pmLeaveSubmit01 active": "pmLeaveSubmit01" in listed,
        "WF-02 pmBusinessEvt01 active": "pmBusinessEvt01" in listed,
        "WF-03 pmMonthlyReport1 active": "pmMonthlyReport1" in listed,
        "both webhooks registered (unauthenticated probe -> 403)": wait_webhooks(60),
    }, t0, active=[line.split("|")[0] for line in listed.splitlines() if "|" in line]))

    # N02 -------------------------------------------------------------------------------------------------------
    t0 = time.monotonic()
    r1 = submit(tok["david"], "2026-12-14")
    e1 = wait_event(r1["requestId"], "LEAVE_SUBMITTED", {"DELIVERED", "DEAD_LETTER"})
    rec1 = recipients_of(e1["id"]) if e1 else []
    got1 = n8n_received("pmLeaveSubmit01", e1["id"]) if e1 else None
    cases.append(finish("N02 LEAVE_SUBMITTED -> WF-01 -> approver", {
        "request PENDING_APPROVAL": r1.get("status") == "PENDING_APPROVAL",
        "outbox event DELIVERED on attempt 1": bool(e1) and e1["status"] == "DELIVERED" and e1["attempts"] == 1,
        "n8n received identifiers only (no dates / day count)": bool(got1) and set(got1["payload"]) <= {
            "recipientUserIds", "resourceVersion"} and not any(k in json.dumps(got1) for k in (
                "startDate", "endDate", "workingDays", "2026-12-14")),
        "exactly john notified": rec1 == ["apex/john"],
    }, t0, eventId=e1 and e1["id"], recipients=rec1, n8nReceivedKeys=sorted(got1) if got1 else None,
        n8nReceivedPayloadKeys=sorted(got1["payload"]) if got1 else None))

    # N03 -------------------------------------------------------------------------------------------------------
    t0 = time.monotonic()
    a1 = approval_for(tok["john"], r1["requestId"])
    s, _ = decide(tok["john"], a1, "APPROVE", "n8n-workflow-check") if a1 else (0, {})
    e2 = wait_event(r1["requestId"], "LEAVE_APPROVED", {"DELIVERED", "DEAD_LETTER"})
    rec2 = recipients_of(e2["id"]) if e2 else []
    cases.append(finish("N03 LEAVE_APPROVED -> WF-02 -> requester", {
        "john sees the pending approval": a1 is not None,
        "approve -> 200": s == 200,
        "event DELIVERED": bool(e2) and e2["status"] == "DELIVERED",
        "exactly david notified": rec2 == ["apex/david"],
    }, t0, eventId=e2 and e2["id"], recipients=rec2))

    # N04 -------------------------------------------------------------------------------------------------------
    t0 = time.monotonic()
    r2 = submit(tok["david"], "2026-12-15")
    wait_event(r2["requestId"], "LEAVE_SUBMITTED", {"DELIVERED", "DEAD_LETTER"})
    a2 = approval_for(tok["john"], r2["requestId"])
    s, _ = decide(tok["john"], a2, "REJECT", "n8n-workflow-check: team coverage") if a2 else (0, {})
    e3 = wait_event(r2["requestId"], "LEAVE_REJECTED", {"DELIVERED", "DEAD_LETTER"})
    rec3 = recipients_of(e3["id"]) if e3 else []
    cases.append(finish("N04 LEAVE_REJECTED -> WF-02 -> requester", {
        "reject -> 200": s == 200,
        "event DELIVERED": bool(e3) and e3["status"] == "DELIVERED",
        "exactly david notified": rec3 == ["apex/david"],
    }, t0, eventId=e3 and e3["id"], recipients=rec3))

    # N05 -------------------------------------------------------------------------------------------------------
    t0 = time.monotonic()
    r3 = submit(tok["david"], "2026-12-16")
    wait_event(r3["requestId"], "LEAVE_SUBMITTED", {"DELIVERED", "DEAD_LETTER"})
    s, _ = call("POST", f"/api/v1/hr/leave-requests/{r3['requestId']}/cancel", tok["david"],
                {"version": r3["version"]})
    e4 = wait_event(r3["requestId"], "LEAVE_CANCELLED", {"DELIVERED", "DEAD_LETTER"})
    rec4 = recipients_of(e4["id"]) if e4 else []
    cases.append(finish("N05 LEAVE_CANCELLED -> WF-02 -> approver", {
        "cancel -> 200": s == 200,
        "event DELIVERED": bool(e4) and e4["status"] == "DELIVERED",
        "exactly john notified": rec4 == ["apex/john"],
    }, t0, eventId=e4 and e4["id"], recipients=rec4))

    # N06 -------------------------------------------------------------------------------------------------------
    t0 = time.monotonic()
    body = {**wire_body(e1), "eventType": "LEAVE_SUBMITTED"}
    s1, res1 = webhook("pm-leave-submitted", body, SECRET)
    s2, res2 = webhook("pm-leave-submitted", body, SECRET)
    cases.append(finish("N06 duplicate webhook is processed once", {
        "replay -> 200 created 0 existing 1": s1 == 200 and res1.get("created") == 0 and res1.get("existing") == 1,
        "second replay -> 200 created 0": s2 == 200 and res2.get("created") == 0,
        "still exactly one notification for john": recipients_of(e1["id"]) == ["apex/john"],
    }, t0, replay=[s1, res1, s2, res2]))

    # N07 -------------------------------------------------------------------------------------------------------
    t0 = time.monotonic()
    before = int(sql("select count(*) from notifications")[0])
    nova_tenant = sql("select id from tenants where code = 'nova'")[0]
    s_none, _ = webhook("pm-leave-submitted", body, None)
    s_bad, _ = webhook("pm-leave-submitted", body, "x" * 40)
    s_wf2, _ = webhook("pm-business-event", body, SECRET)                       # LEAVE_SUBMITTED -> UNMAPPED
    s_wrong_branch, _ = webhook("pm-leave-submitted", {**wire_body(e2), "eventType": "LEAVE_APPROVED"}, SECRET)
    s_tenant, _ = webhook("pm-leave-submitted", {**body, "tenantId": nova_tenant}, SECRET)
    s_direct, _ = call("POST", "/internal/v1/workflow/notifications", None,
                       {"tenantId": e1["tenantId"], "eventId": e1["id"], "eventType": "LEAVE_SUBMITTED",
                        "audience": "APPROVER"})
    after = int(sql("select count(*) from notifications")[0])
    _, tom_inbox = call("GET", "/api/v1/notifications?size=100", tom)
    leaked = [n for n in tom_inbox.get("items", []) if n.get("resourceId") in {r1["requestId"], r2["requestId"],
                                                                              r3["requestId"]}]
    s_tom_ev, tom_events = call("GET", "/api/v1/outbox-events?size=100", tom)
    cases.append(finish("N07 trust boundary and tenant isolation", {
        "no secret -> 403": s_none == 403,
        "wrong secret -> 403": s_bad == 403,
        "LEAVE_SUBMITTED sent to WF-02 -> rejected (UNMAPPED)": s_wf2 >= 400,
        "LEAVE_APPROVED sent to WF-01 -> rejected (audience mismatch)": s_wrong_branch >= 400,
        "event claimed for the other tenant -> rejected": s_tenant >= 400,
        "public /internal path is not exposed (404)": s_direct == 404,
        "no notification created by any of these": after == before,
        "nova admin sees none of the apex notifications": not leaked,
        "nova admin's outbox list has no apex events": s_tom_ev == 200 and not any(
            i.get("id") in {e1["id"], e2["id"]} for i in tom_events.get("items", [])),
    }, t0, statuses={"noSecret": s_none, "wrongSecret": s_bad, "wf2Unmapped": s_wf2,
                     "wf1WrongBranch": s_wrong_branch, "otherTenant": s_tenant, "publicInternal": s_direct}))

    # N08 -------------------------------------------------------------------------------------------------------
    t0 = time.monotonic()
    _, inbox = call("GET", "/api/v1/notifications?size=100", tok["john"])
    mine = next((n for n in inbox.get("items", []) if n.get("resourceId") == r1["requestId"]
                 and n.get("type") == "LEAVE_SUBMITTED"), None)
    _, peter_inbox = call("GET", "/api/v1/notifications?size=100", tok["peter"])
    s_peter, _ = call("PATCH", f"/api/v1/notifications/{mine['id']}/read", tok["peter"]) if mine else (0, {})
    s_john, read = call("PATCH", f"/api/v1/notifications/{mine['id']}/read", tok["john"]) if mine else (0, {})
    cases.append(finish("N08 inbox API", {
        "john's inbox has the LEAVE_SUBMITTED notification with a fixed title": bool(mine) and mine.get("title") ==
        "A leave request is waiting for your approval",
        "unreadCount reported": isinstance(inbox.get("unreadCount"), int),
        "peter's inbox has none of it": not any(n.get("resourceId") in {r1["requestId"], r2["requestId"]}
                                               for n in peter_inbox.get("items", [])),
        "peter cannot mark john's notification read (404)": s_peter == 404,
        "john marks it read": s_john == 200 and read.get("readAt") is not None,
    }, t0))

    # N09 -------------------------------------------------------------------------------------------------------
    if not skip_dlq:
        t0 = time.monotonic()
        compose("stop", "n8n")
        r4 = submit(tok["david"], "2026-12-17")
        timeline = []
        last = None
        deadline = time.monotonic() + 600
        while time.monotonic() < deadline:
            e = event(r4["requestId"], "LEAVE_SUBMITTED")
            key = (e["status"], e["attempts"]) if e else None
            if e and key != last:
                timeline.append({"t": round(time.monotonic() - t0, 1), "status": e["status"],
                                 "attempts": e["attempts"], "error": e["error"], "nextInSeconds": e["nextInSeconds"]})
                last = key
            if e and e["status"] == "DEAD_LETTER":
                break
            time.sleep(1)
        e5 = event(r4["requestId"], "LEAVE_SUBMITTED")
        failed = [x for x in timeline if x["status"] == "FAILED"]
        gaps = [x["nextInSeconds"] for x in failed]
        nothing_yet = recipients_of(e5["id"]) == []
        s_helen, _ = call("POST", f"/api/v1/outbox-events/{e5['id']}/redeliver", tok["helen"])
        s_tom, _ = call("POST", f"/api/v1/outbox-events/{e5['id']}/redeliver", tom)
        compose("start", "n8n")
        live = wait_webhooks(240)
        s_alice, red = call("POST", f"/api/v1/outbox-events/{e5['id']}/redeliver", tok["alice"])
        e6 = wait_event(r4["requestId"], "LEAVE_SUBMITTED", {"DELIVERED", "DEAD_LETTER"}, 120)
        s_again, _ = call("POST", f"/api/v1/outbox-events/{e5['id']}/redeliver", tok["alice"])
        cases.append(finish("N09 n8n down -> backoff -> DEAD_LETTER -> admin redelivery", {
            # a pooled keep-alive connection to the stopped container times out (20 s) instead of being refused
            "4 FAILED attempts (N8N_UNAVAILABLE / N8N_TIMEOUT)": len(failed) == 4 and all(
                x["error"] in {"N8N_UNAVAILABLE", "N8N_TIMEOUT"} for x in failed),
            "backoff 5 / 15 / 60 / 300 s (+-3 s)": len(gaps) == 4 and all(
                abs(g - w) <= 3 for g, w in zip(gaps, [5, 15, 60, 300])),
            "DEAD_LETTER after attempt 5": e5["status"] == "DEAD_LETTER" and e5["attempts"] == 5,
            "nobody notified while undelivered": nothing_yet,
            "HR manager cannot redeliver (403)": s_helen == 403,
            "other tenant's admin cannot see it (404)": s_tom == 404,
            "webhooks live again after n8n start": live,
            "alice redelivers -> 200": s_alice == 200,
            "delivered after redelivery (attempt 1 of a fresh budget)": bool(e6) and e6["status"] == "DELIVERED"
            and e6["attempts"] == 1,
            "exactly john notified once": recipients_of(e5["id"]) == ["apex/john"],
            "a delivered event cannot be redelivered (409)": s_again == 409,
        }, t0, timeline=timeline, redeliver=red))

    # N10 -------------------------------------------------------------------------------------------------------
    if not skip_report:
        t0 = time.monotonic()
        dept = sql("select d.id from departments d join tenants t on t.id = d.tenant_id "
                   "where t.code = 'apex' and d.code = 'IT'")[0]
        s, created = create_report(tok["john"], dept)
        job = wait_status(tok["john"], created["jobId"], {"WAITING_APPROVAL"}) if s == 202 else {}
        rid = created.get("reportId", "")
        ew = wait_event(rid, "REPORT_WAITING_APPROVAL", {"DELIVERED", "DEAD_LETTER"}) if rid else None
        recw = recipients_of(ew["id"]) if ew else []
        approver = recw[0].split("/")[1] if len(recw) == 1 else None
        appr = next((a for a in pending_report_approvals(tok[approver]) if a.get("resourceId") == rid),
                    None) if approver in tok else None
        s_dec, _ = decide(tok[approver], appr, "APPROVE", "n8n-workflow-check") if appr else (0, {})
        if s_dec == 200:
            wait_status(tok["john"], created["jobId"], {"SUCCEEDED"})
        ep = wait_event(rid, "REPORT_PUBLISHED", {"DELIVERED", "DEAD_LETTER"}, 300) if rid else None
        recp = recipients_of(ep["id"]) if ep else []
        cases.append(finish("N10 report events -> WF-02 -> approver / subscribers", {
            "john creates the IT report -> 202": s == 202,
            "job WAITING_APPROVAL": job.get("status") == "WAITING_APPROVAL",
            "REPORT_WAITING_APPROVAL delivered to exactly one HR manager": bool(ew) and ew["status"] == "DELIVERED"
            and approver in {"helen", "sam"},
            "approver approves -> 200": s_dec == 200,
            "REPORT_PUBLISHED delivered": bool(ep) and ep["status"] == "DELIVERED",
            "creator + approver notified, nobody else": sorted(recp) == sorted({"apex/john", f"apex/{approver}"}),
        }, t0, reportId=rid, waitingRecipients=recw, publishedRecipients=recp))

    # N11 -------------------------------------------------------------------------------------------------------
    # n8n writes each execution's start data (the webhook input, incl. the secret header) before running it; the
    # compose settings must make it soft-delete and then hard-delete that record within about a minute.
    t0 = time.monotonic()
    deadline = time.monotonic() + 150
    while True:
        stored = int(n8n_sql("select count(*) from execution_data where data like '%x-peoplemind-webhook-secret%'")[0])
        if stored == 0 or time.monotonic() > deadline:
            break
        time.sleep(5)
    kept = int(n8n_sql('select count(*) from execution_entity where "deletedAt" is null and status <> \'running\'')[0])
    cases.append(finish("N11 n8n keeps no webhook input (secret header) in its execution history", {
        "no execution data with the webhook secret header within 150 s": stored == 0,
        "no finished execution kept": kept == 0,
    }, t0, purgedAfterSeconds=round(time.monotonic() - t0), stillStored=stored, kept=kept))

    out["resetAfter"] = restore_david()
    out["finishedAt"] = dt.datetime.now(dt.UTC).isoformat()
    passed = sum(c["passed"] for c in cases)
    out["summary"] = f"{passed}/{len(cases)} cases passed"
    print(out["summary"])
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "n8n-workflow-check.json").write_text(json.dumps(out, indent=2, ensure_ascii=False) + "\n")
    return 0 if passed == len(cases) else 1


if __name__ == "__main__":
    sys.exit(main())
