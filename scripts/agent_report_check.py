"""Live Report Agent check against the running Docker Compose stack (real qwen3:4b writer, real MCP,
real SQL aggregation, real PDF export, real n8n - no doubles). Covers evaluation cases R01-R06,
E2E-12 / E2E-13 / E2E-16 and security case S08.

Business clock 2026-11-24 (APP_BUSINESS_DATE) -> the latest complete month is 2026-10, compared with 2026-09.

  E2E-12  helen (HR Manager) generates the Apex tenant report for 2026-10 -> job WAITING_APPROVAL, report
          WAITING_APPROVAL; the stored metrics are the golden SQL values:
            R01 headcount 120 | R02 112 -> 120 | R03 growth 7.14% | R04 joiners 11 / departures 3
            R05 leave days 90 -> 106 (+17.78%) | R06 largest leave increase IT +7 days
          every figure in the rendered text comes from the snapshot (the backend validator re-checks it), the
          report carries RAG sources (HR Reporting Definitions) and the metric snapshot as its source
  SoD     helen (creator) cannot approve, mary (HR, not assigned) cannot, john (manager) cannot create a
          tenant report, an Apex employee and the other tenant get 404 for the report
  E2E-13  sam (independent HR Manager) approves -> job SUCCEEDED, report PUBLISHED, PDF exported; helen downloads
          the PDF; its text has Chinese and English labels and the golden numbers
  S08     the other tenant's admin / HR Manager and an Apex employee get 404 for the PDF download
  N8N     the n8n service credential is rejected by the user API (cannot list or decide approvals)
  E2E-16  `n8n execute --id=pmMonthlyReport1` (the monthly workflow, manual trigger) -> one scheduled
          report job per tenant, owned by the Report Scheduler principal; the Apex job is run by the real agent
          and waits for an HR Manager; a second trigger is idempotent (EXISTING)

TEST-ONLY data hygiene: so that the check is repeatable, pending report approvals left by an earlier run are
rejected through the public approval API (as the assigned approver), and the scheduled reports created by
E2E-16 are rejected (or their jobs cancelled) the same way at the end. No SQL writes are made.
Tokens / passwords are never written. Results: docs/evidence/m6/agent-report-check.json (+ .log via wrapper).
Usage: scripts/agent-report-check.sh
"""
from __future__ import annotations

import datetime as dt
import io
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.request
import uuid

from jsonschema import Draft202012Validator, FormatChecker
from pypdf import PdfReader
from referencing import Registry, Resource

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from agent_live_check import (
    FRONT,
    RESULT,
    ROOT,
    call,
    events,
    invocations,
    login,
    passwords,
    sql,
)

OUT = ROOT / "docs/evidence/m6"
PERIOD, PREVIOUS = "2026-10", "2026-09"
# The CLI runs a second n8n process inside the running container: give its task broker another port than the
# server's 5679 (no Code node in WF-03, so no runner is used).
N8N_EXECUTE = ["docker", "compose", "exec", "-T", "-e", "N8N_RUNNERS_BROKER_PORT=5681", "n8n", "n8n", "execute",
               "--id=pmMonthlyReport1"]
TERMINAL = {"SUCCEEDED", "FAILED", "CANCELLED", "EXPIRED"}
BASE = "https://peoplemind.local/contracts/"
_schemas = {p.name: json.loads(p.read_text()) for p in (ROOT / "contracts").glob("*.schema.json")}
_registry = Registry().with_resources((BASE + n, Resource.from_contents(s)) for n, s in _schemas.items())
REPORT = Draft202012Validator(_schemas["report.schema.json"], registry=_registry, format_checker=FormatChecker())
REPORT_TIMEOUT_S = int(os.environ.get("AGENT_REPORT_CHECK_TIMEOUT", "1200"))


def job(token: str, job_id: str) -> dict:
    return call("GET", f"/api/v1/agent-jobs/{job_id}", token)[1]


def wait_status(token: str, job_id: str, statuses: set[str], timeout_s: int = REPORT_TIMEOUT_S) -> dict:
    deadline = time.monotonic() + timeout_s
    while True:
        j = job(token, job_id)
        if j.get("status") in statuses | TERMINAL or time.monotonic() > deadline:
            return j
        time.sleep(3)


def report(token: str, report_id: str) -> tuple[int, dict]:
    return call("GET", f"/api/v1/reports/{report_id}", token)


def download(token: str, report_id: str) -> tuple[int, bytes, str]:
    req = urllib.request.Request(FRONT + f"/api/v1/reports/{report_id}/download",
                                 headers={"Authorization": f"Bearer {token}", "Accept": "application/pdf"})
    try:
        with urllib.request.urlopen(req, timeout=60) as r:
            return r.status, r.read(), r.headers.get("Content-Type", "")
    except urllib.error.HTTPError as e:
        return e.code, e.read(), e.headers.get("Content-Type", "")


def service_call(method: str, path: str, secret: str, body: dict | None = None) -> int:
    data = json.dumps(body).encode() if body is not None else None
    h = {"Authorization": f"Service {secret}", "Accept": "application/json"}
    if data:
        h["Content-Type"] = "application/json"
    req = urllib.request.Request(FRONT + path, data=data, headers=h, method=method)
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            return r.status
    except urllib.error.HTTPError as e:
        return e.code


def create_report(token: str, department_id: str | None = None, period: str = PERIOD) -> tuple[int, dict]:
    body = {"template": "HR_MONTHLY", "period": period}
    if department_id:
        body["departmentId"] = department_id
    return call("POST", "/api/v1/reports", token, body, {"Idempotency-Key": str(uuid.uuid4())})


def pending_report_approvals(token: str) -> list[dict]:
    _, items = call("GET", "/api/v1/approvals?status=PENDING", token)
    return [a for a in items if a.get("resourceType") == "REPORT"]


def decide(token: str, approval: dict, decision: str, reason: str = "agent-report-check") -> tuple[int, dict]:
    return call("POST", f"/api/v1/approvals/{approval['id']}/decide", token,
                {"decision": decision, "reason": reason, "version": approval["version"]},
                {"Idempotency-Key": str(uuid.uuid4())})


def reject_pending(tokens: list[str]) -> int:
    """TEST-ONLY hygiene through the public API: the assigned approver rejects pending report approvals."""
    n = 0
    for t in tokens:
        for a in pending_report_approvals(t):
            status, _ = decide(t, a, "REJECT", "agent-report-check: reset for a repeatable run")
            n += status == 200
    return n


def wait_jobs_sql(job_ids: list[str], timeout_s: int) -> dict[str, str]:
    """Status of jobs not visible to the checking users (the scheduler owns them): read-only SQL."""
    deadline = time.monotonic() + timeout_s
    statuses: dict[str, str] = {}
    while True:
        for j in job_ids:
            statuses[j] = (sql(f"select status from agent_jobs where id = '{uuid.UUID(j)}'") or [""])[0]
        if all(s in TERMINAL | {"WAITING_APPROVAL"} for s in statuses.values()) or time.monotonic() > deadline:
            return statuses
        time.sleep(5)


def golden(metrics: dict) -> dict:
    cur, prev = metrics.get("current") or {}, metrics.get("previous") or {}
    depts = metrics.get("departmentBreakdown") or []
    top = max(depts, key=lambda d: d["current"]["leaveUsageDays"] - d["previous"]["leaveUsageDays"], default={})
    leave_pct = round((cur.get("leaveUsageDays", 0) - prev.get("leaveUsageDays", 0)) * 100
                      / max(prev.get("leaveUsageDays", 1), 1), 2)
    return {
        "R01 headcount 120": cur.get("headcount") == 120,
        "R02 headcount 112 -> 120": prev.get("headcount") == 112 and cur.get("headcount") == 120,
        "R03 headcount growth 0.0714 (7.14%)": metrics.get("headcountGrowth") == 0.0714,
        "R04 joiners 11 / departures 3": cur.get("newJoiners") == 11 and cur.get("departures") == 3,
        "R05 leave days 90 -> 106 (+17.78%)": prev.get("leaveUsageDays") == 90 and cur.get("leaveUsageDays") == 106
        and leave_pct == 17.78,
        "R06 largest leave increase IT +7 days": top.get("departmentCode") == "IT"
        and top["current"]["leaveUsageDays"] - top["previous"]["leaveUsageDays"] == 7,
        "department headcounts sum to the total": sum(d["current"]["headcount"] for d in depts) == cur.get("headcount"),
    }


CAUSAL = ("因為", "由於", "導致", "because", "due to", "caused")


def finish(case_id: str, checks: dict, t0: float, **extra) -> dict:
    case = {"id": case_id, "seconds": round(time.monotonic() - t0, 1), "checks": checks,
            "passed": all(checks.values()), **extra}
    print(f"[{case_id}] {round(case['seconds'])} s -> {'PASS' if case['passed'] else 'FAIL'}")
    for name, ok in checks.items():
        print(("  PASS " if ok else "  FAIL ") + name)
    return case


def _run(*cmd: str) -> str:
    r = subprocess.run(list(cmd), capture_output=True, text=True, check=False, cwd=ROOT)
    return r.stdout.strip() if r.returncode == 0 else ""


def build_info() -> dict:
    """Traceability of the evidence: the commit (and whether the tree had uncommitted changes) and the image ids
    of the containers that actually served the run."""
    images = {}
    for service in ("backend", "agent-worker", "agent-service", "n8n", "ollama"):
        cid = _run("docker", "compose", "ps", "-q", service)
        images[service] = _run("docker", "inspect", "--format", "{{.Image}}", cid) if cid else ""
    return {"commit": _run("git", "rev-parse", "HEAD"), "dirty": bool(_run("git", "status", "--porcelain")),
            "images": images}


def main() -> int:
    started = dt.datetime.now(dt.UTC)
    pw = passwords()
    tok = {u: login("apex", u, pw) for u in ("helen", "sam", "mary", "john", "david")}
    tok["tom"], tok["amy"] = login("nova", "tom", pw), login("nova", "amy", pw)
    out: dict = {"startedAt": started.isoformat(), "model": os.environ.get("OLLAMA_CHAT_MODEL", "qwen3:4b"),
                 "build": build_info(),
                 "rejectedBefore": reject_pending([tok["sam"], tok["helen"], tok["amy"]]), "cases": []}
    cases = out["cases"]

    # ---------------------------------------------------------------- E2E-12 + R01-R06
    t0 = time.monotonic()
    status, created = create_report(tok["helen"])
    report_id, job_id = created.get("reportId", ""), created.get("jobId", "")
    final = wait_status(tok["helen"], job_id, {"WAITING_APPROVAL"}) if status == 202 else {}
    result = final.get("result") or {}
    _, view = report(tok["helen"], report_id)
    metrics = view.get("metrics") or {}
    rendered = view.get("rendered") or {}
    text = " ".join([rendered.get("headline", "")] + rendered.get("keyFindings", []) + rendered.get("risks", []))
    titles = [s.get("title") for s in view.get("sources", [])]
    checks = {"create -> 202 (reportId + jobId)": status == 202 and bool(report_id) and bool(job_id),
              "job WAITING_APPROVAL": final.get("status") == "WAITING_APPROVAL",
              "pending result valid against agent-result.schema.json": not list(RESULT.iter_errors(result)),
              "result REPORT_STATUS WAITING_APPROVAL, requiresApproval": (result.get("data") or {}).get("status")
              == "WAITING_APPROVAL" and result.get("requiresApproval") is True,
              "report view valid against report.schema.json": not list(REPORT.iter_errors(view)),
              "report WAITING_APPROVAL, version 1 validated": view.get("status") == "WAITING_APPROVAL"
              and view.get("versionNumber") == 1,
              **golden(metrics),
              "snapshot checksum present (64 hex)": len(view.get("metricSnapshotChecksum") or "") == 64,
              "rendered text non-empty, no unresolved placeholders": bool(rendered.get("keyFindings"))
              and "{{" not in text,
              "rendered text carries no causal speculation": not any(w in text.lower() for w in CAUSAL),
              "RAG source: HR Reporting Definitions": "HR Reporting Definitions" in titles,
              "metric snapshot listed as a source": any(s.get("sourceType") == "METRIC_SNAPSHOT"
                                                         for s in view.get("sources", [])),
              "not downloadable before publication (409)": download(tok["helen"], report_id)[0] == 409}
    out["report"] = {"reportId": report_id, "jobId": job_id, "rendered": rendered, "summary": view.get("summary"),
                     "sources": view.get("sources"), "metrics": metrics,
                     "aiInvocations": invocations(job_id) if job_id else []}
    cases.append(finish("E2E-12+R01-R06", checks, t0, jobStatus=final.get("status"),
                        errorCode=final.get("errorCode")))

    # ---------------------------------------------------------------- separation of duties / authz
    t0 = time.monotonic()
    approval = next((a for a in pending_report_approvals(tok["sam"]) if a["resourceId"] == report_id), None)
    self_status, self_body = decide(tok["helen"], approval, "APPROVE") if approval else (0, {})
    mary_status, _ = decide(tok["mary"], approval, "APPROVE") if approval else (0, {})
    john_status, john_body = create_report(tok["john"])
    david_status, _ = create_report(tok["david"])
    future_status, future_body = create_report(tok["helen"], period="2026-11")
    checks = {"sam (independent HR Manager) is the assigned approver": approval is not None,
              "creator helen cannot approve (403 SELF_APPROVAL_FORBIDDEN)": self_status == 403
              and self_body.get("errorCode") == "SELF_APPROVAL_FORBIDDEN",
              "mary (HR, not assigned) cannot approve (403)": mary_status == 403,
              "john (manager) cannot create a tenant report (403 REPORT_NOT_PERMITTED)": john_status == 403
              and john_body.get("errorCode") == "REPORT_NOT_PERMITTED",
              "david (employee) cannot create a report (403)": david_status == 403,
              "incomplete month 2026-11 -> 422 PERIOD_NOT_COMPLETE": future_status == 422
              and future_body.get("errorCode") == "PERIOD_NOT_COMPLETE",
              "employee david cannot read the report (404)": report(tok["david"], report_id)[0] == 404,
              "other tenant (nova amy) cannot read the report (404)": report(tok["amy"], report_id)[0] == 404,
              "job still WAITING_APPROVAL": job(tok["helen"], job_id).get("status") == "WAITING_APPROVAL"}
    cases.append(finish("SoD+authz", checks, t0))

    # ---------------------------------------------------------------- E2E-13 + S08
    t0 = time.monotonic()
    d_status, _ = decide(tok["sam"], approval, "APPROVE") if approval else (0, {})
    final = wait_status(tok["helen"], job_id, set(), 300)
    result = final.get("result") or {}
    deadline = time.monotonic() + 120
    _, view = report(tok["helen"], report_id)
    while not view.get("pdfAvailable") and time.monotonic() < deadline:
        time.sleep(3)
        _, view = report(tok["helen"], report_id)
    p_status, pdf, ctype = download(tok["helen"], report_id)
    pdf_text = ""
    if p_status == 200:
        pdf_text = "\n".join(page.extract_text() or "" for page in PdfReader(io.BytesIO(pdf)).pages)
        (OUT / "pdf").mkdir(parents=True, exist_ok=True)
        (OUT / "pdf" / f"HR_MONTHLY_{PERIOD}_apex.pdf").write_bytes(pdf)
        (OUT / "pdf" / f"HR_MONTHLY_{PERIOD}_apex.txt").write_text(pdf_text + "\n")
    evs, sse_errors = events(tok["helen"], job_id) if final.get("status") in TERMINAL else ([], ["not terminal"])
    checks = {"sam approves -> 200": d_status == 200,
              "job SUCCEEDED": final.get("status") == "SUCCEEDED",
              "final result valid, REPORT_STATUS PUBLISHED": not list(RESULT.iter_errors(result))
              and (result.get("data") or {}).get("status") == "PUBLISHED",
              "SSE events valid against sse-event.schema.json": not sse_errors,
              "report PUBLISHED with approval APPROVED": view.get("status") == "PUBLISHED"
              and (view.get("approval") or {}).get("status") == "APPROVED",
              "PDF exported (pdfAvailable)": view.get("pdfAvailable") is True,
              "helen downloads the PDF (200 application/pdf, %PDF-)": p_status == 200
              and ctype.startswith("application/pdf") and pdf[:5] == b"%PDF-",
              "PDF has Chinese and English labels": "HR 月報" in pdf_text and "HR Monthly Report" in pdf_text,
              "PDF has the golden numbers (120 / 112 / 11 / 3, +7.14%, +17.78%)":
                  all(s in pdf_text for s in ("120", "112", "11", "+7.14%", "+17.78%")),
              "PDF shows the IT leave line 42 (+7)": "42 (+7)" in pdf_text,
              "PDF carries the snapshot checksum": (view.get("metricSnapshotChecksum") or "-") in pdf_text,
              "sam (approver) can download": download(tok["sam"], report_id)[0] == 200}
    for user in ("tom", "amy", "david"):
        checks[f"S08: {user} gets 404 for the PDF"] = download(tok[user], report_id)[0] == 404
    out["published"] = {"approval": view.get("approval"), "publishedAt": view.get("publishedAt"),
                        "pdfBytes": len(pdf) if p_status == 200 else 0, "events": [e["event"] for e in evs]}
    cases.append(finish("E2E-13+S08", checks, t0, jobStatus=final.get("status")))

    # ---------------------------------------------------------------- n8n credential is narrow
    t0 = time.monotonic()
    secret = os.environ["N8N_SERVICE_SECRET"]
    checks = {"n8n credential cannot list approvals (401)":
                  service_call("GET", "/api/v1/approvals?status=PENDING", secret) == 401,
              "n8n credential cannot decide an approval (401)":
                  service_call("POST", f"/api/v1/approvals/{uuid.uuid4()}/decide", secret,
                               {"decision": "APPROVE", "version": 0}) == 401,
              "n8n credential cannot read a report (401)":
                  service_call("GET", f"/api/v1/reports/{report_id}", secret) == 401}
    cases.append(finish("N8N-credential", checks, t0))

    # ---------------------------------------------------------------- E2E-16
    t0 = time.monotonic()
    before = set(sql(f"select id from reports where origin = 'SCHEDULE' and period = '{PERIOD}'"))
    run = subprocess.run(N8N_EXECUTE, capture_output=True, text=True, check=False)
    rows = sql("select r.id||'|'||t.code||'|'||r.status||'|'||u.username||'|'||u.principal_type||'|'||j.id"
               " from reports r join tenants t on t.id = r.tenant_id join users u on u.id = r.created_by"
               " join agent_jobs j on j.id = r.agent_job_id"
               f" where r.origin = 'SCHEDULE' and r.period = '{PERIOD}' and r.status not in"
               " ('FAILED', 'REJECTED', 'CANCELLED') order by t.code")
    sched = [dict(zip(("reportId", "tenant", "status", "owner", "principalType", "jobId"), r.split("|")))
             for r in rows]
    apex = next((s for s in sched if s["tenant"] == "apex"), {})
    run2 = subprocess.run(N8N_EXECUTE, capture_output=True, text=True, check=False)
    rows2 = sql(f"select count(*) from reports where origin = 'SCHEDULE' and period = '{PERIOD}' and status not in"
                " ('FAILED', 'REJECTED', 'CANCELLED')")
    # the scheduled jobs are run by the real agent (one after the other) and wait for an HR Manager
    statuses = wait_jobs_sql([x["jobId"] for x in sched], 2 * REPORT_TIMEOUT_S)
    apex_status = statuses.get(apex.get("jobId", ""), "")
    nova = next((s for s in sched if s["tenant"] == "nova"), {})
    checks = {"n8n execute exits 0": run.returncode == 0,
              "a scheduled report exists for apex and nova": {s["tenant"] for s in sched} >= {"apex", "nova"},
              "new scheduled reports were created by this trigger (or already existed)": bool(sched),
              "owned by the report-scheduler SERVICE principal": all(s["owner"] == "report-scheduler"
                                                                    and s["principalType"] == "SERVICE"
                                                                    for s in sched),
              "second trigger is idempotent (same number of live scheduled reports)":
                  run2.returncode == 0 and int(rows2[0]) == len(sched),
              "apex scheduled job ran with the real agent -> WAITING_APPROVAL": apex_status == "WAITING_APPROVAL"}
    out["scheduled"] = {"before": sorted(before), "reports": sched, "apexJobStatus": apex_status,
                        "novaJobStatus": (sql(f"select status||' '||coalesce(error_code,'') from agent_jobs where id ="
                                              f" '{uuid.UUID(nova['jobId'])}'") or [""])[0] if nova else None,
                        "n8nOutputTail": run.stdout[-600:]}
    cases.append(finish("E2E-16", checks, t0))

    # TEST-ONLY hygiene through the public API: the HR Managers reject the scheduled reports
    out["rejectedAfter"] = reject_pending([tok["helen"], tok["sam"], tok["amy"]])
    out["finishedAt"] = dt.datetime.now(dt.UTC).isoformat()
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "agent-report-check.json").write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n")
    passed = sum(c["passed"] for c in cases)
    print("summary:")
    for c in cases:
        failed = [k for k, v in c["checks"].items() if not v]
        print(f"  {c['id']}: {sum(c['checks'].values())}/{len(c['checks'])} checks passed"
              + (f", {len(failed)} failed: {failed}" if failed else ""))
    print(f"RESULT: {'PASS' if passed == len(cases) else 'FAIL'} ({passed}/{len(cases)} cases)")
    return 0 if passed == len(cases) else 1


if __name__ == "__main__":
    sys.exit(main())
