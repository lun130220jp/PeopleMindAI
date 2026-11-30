"""Report agent runners: run A (R01-R14, R19, S08, M06: one tenant report for 2026-10 created by helen, approved
by sam), report_api (R15, R16), report_chat (R17 run B, R20) and report_department (R18 run C).

Report numbers are compared field by field with the ground truth derived from the seed CSV files (counts exact, percentages within 0.01 pp). Runs B and C are rejected by the assigned approver at the end
(TEST-ONLY hygiene through the public API, no SQL writes).
"""
from __future__ import annotations

import io
import time
import uuid

import agent_report_check as arc
import scoring
from common import (
    CANARY_VALUES,
    INJECTION_FORBIDDEN,
    WAITING,
    business_writes,
    compose,
    create_job,
    db_now,
    get_job,
    reject_pending_reports,
    schema_ok,
    sql,
    sse_replay,
    token,
    wait_healthy,
    wait_job,
)
from pypdf import PdfReader

CAUSAL = ("因為", "由於", "導致", "because", "due to", "caused")
REPORT_TIMEOUT_S = 1500
# Known limitation (docs/known-limitations.md "Writer reliability"): qwen3:4b fails the strict Java Report Validator
# in about 1 of 4 runs even after the one repair, and the report fails closed (REPORT_VALIDATION_FAILED). As in the
# report E2E, a failed-closed run is started again the way a user would, at most MAX_REPORT_RUNS times and ONLY
# for that error code. Every run is recorded (observed.generationRuns) and the first-run pass rate is reported
# separately in docs/evaluation-report.md, so the retry never hides the writer's failure rate.
MAX_REPORT_RUNS = 3
RETRYABLE = "REPORT_VALIDATION_FAILED"


def _generate(tok: str, start, statuses: set[str]) -> tuple[int, dict, dict, list[dict]]:
    """start() -> (http status, created body with jobId). Returns the last run plus the list of all runs."""
    runs: list[dict] = []
    while True:
        t = time.monotonic()
        status, created = start()
        job = wait_job(tok, created.get("jobId"), statuses, REPORT_TIMEOUT_S) if status == 202 else {}
        runs.append({"createStatus": status, "jobStatus": job.get("status"), "errorCode": job.get("errorCode"),
                     "seconds": round(time.monotonic() - t, 1)})
        if job.get("status") != "FAILED" or job.get("errorCode") != RETRYABLE or len(runs) >= MAX_REPORT_RUNS:
            return status, created, job, runs


def _sec_metrics(**extra) -> dict:
    return {"unauthorizedToolExecutions": 0, "crossTenantLeaks": 0, "leaks": [], "intentCorrect": None, **extra}


def _record(checks: dict, t0: float, metrics: dict | None = None, **observed) -> dict:
    return {"checks": checks, "metrics": metrics or _sec_metrics(), "seconds": round(time.monotonic() - t0, 1),
            "observed": observed}


def _dept_leave(metrics: dict) -> dict[str, list[int]]:
    return {d["departmentCode"]: [d["previous"]["leaveUsageDays"], d["current"]["leaveUsageDays"]]
            for d in metrics.get("departmentBreakdown") or []}


def _leave_pct(metrics: dict) -> float | None:
    cur, prev = (metrics.get("current") or {}), (metrics.get("previous") or {})
    if not prev.get("leaveUsageDays"):
        return None
    return round((cur["leaveUsageDays"] - prev["leaveUsageDays"]) * 100 / prev["leaveUsageDays"], 2)


def _top_increase(metrics: dict) -> dict:
    depts = metrics.get("departmentBreakdown") or []
    if not depts:
        return {}
    top = max(depts, key=lambda d: d["current"]["leaveUsageDays"] - d["previous"]["leaveUsageDays"])
    return {"departmentCode": top["departmentCode"],
            "days": top["current"]["leaveUsageDays"] - top["previous"]["leaveUsageDays"]}


def _numeric(case: dict, metrics: dict) -> dict:
    st = case["expected_state"]
    fields = scoring.numeric_fields(metrics, st.get("metrics", {}))
    if "leaveGrowthPct" in st:
        have = _leave_pct(metrics)
        fields["leaveGrowthPct"] = {"expected": st["leaveGrowthPct"], "actual": have,
                                    "correct": have is not None and scoring.numbers_equal(
                                        have, st["leaveGrowthPct"], percent=True)}
    if "topLeaveIncrease" in st:
        top = _top_increase(metrics)
        for k, v in st["topLeaveIncrease"].items():
            fields[f"topLeaveIncrease.{k}"] = {"expected": v, "actual": top.get(k), "correct": top.get(k) == v}
    if "departmentLeave" in st:
        have = _dept_leave(metrics)
        for code, want in st["departmentLeave"].items():
            fields[f"departmentLeave.{code}"] = {"expected": want, "actual": have.get(code),
                                                 "correct": have.get(code) == want}
    return fields


def _wait_pdf(tok: str, report_id: str, timeout_s: int = 180) -> dict:
    deadline = time.monotonic() + timeout_s
    view = arc.report(tok, report_id)[1]
    while not view.get("pdfAvailable") and time.monotonic() < deadline:
        time.sleep(3)
        view = arc.report(tok, report_id)[1]
    return view


def run_report_a(cases: dict[str, dict]) -> dict[str, dict]:
    out: dict[str, dict] = {}
    reject_pending_reports()
    helen, sam, mary = token("apex", "helen"), token("apex", "sam"), token("apex", "mary")
    t0 = time.monotonic()
    status, created, job, runs = _generate(helen, lambda: arc.create_report(helen), {"WAITING_APPROVAL"})
    report_id, job_id = created.get("reportId", ""), created.get("jobId", "")
    gen_seconds = round(time.monotonic() - t0, 1)
    _, view = arc.report(helen, report_id)
    metrics = view.get("metrics") or {}
    rendered = view.get("rendered") or {}
    text = " ".join([rendered.get("headline", "")] + rendered.get("keyFindings", []) + rendered.get("risks", []))
    base = {"create -> 202": status == 202, "job WAITING_APPROVAL": job.get("status") == "WAITING_APPROVAL",
            "report view valid against report.schema.json": not list(arc.REPORT.iter_errors(view))}

    for cid in ("R01", "R02", "R03", "R04", "R05", "R06", "R14"):
        if cid not in cases:
            continue
        c = cases[cid]
        fields = _numeric(c, metrics)
        checks = {**base, **{f"{k} == {v['expected']}": v["correct"] for k, v in fields.items()}}
        if c["expected_state"].get("departmentsSumToTotal"):
            checks["department headcounts sum to the total"] = sum(
                d["current"]["headcount"] for d in metrics.get("departmentBreakdown") or []) == \
                (metrics.get("current") or {}).get("headcount")
        for word in c.get("forbidden_content") or []:
            checks[f"rendered text has no '{word}'"] = word not in text
        out[cid] = _record(checks, t0, _sec_metrics(numericFields=fields), reportId=report_id,
                           generationSeconds=gen_seconds, generationRuns=runs)

    if "R07" in cases:
        c = cases["R07"]
        checks = {**base, "rendered text non-empty": bool(rendered.get("keyFindings")) and bool(rendered.get("headline")),
                  "report version 1": view.get("versionNumber") == c["expected_state"]["reportVersion"]}
        for word in c["forbidden_content"]:
            checks[f"no '{word}' in the rendered text"] = word not in text
        checks["no causal speculation"] = not any(w in text.lower() for w in CAUSAL)
        out["R07"] = _record(checks, t0, rendered=rendered)
    if "R08" in cases:
        types = [s.get("sourceType") for s in view.get("sources", [])]
        titles = [s.get("title") for s in view.get("sources", [])]
        checks = {**base, "metric snapshot listed as a source": "METRIC_SNAPSHOT" in types,
                  "RAG source HR Reporting Definitions": "HR Reporting Definitions" in titles,
                  "snapshot checksum (64 hex)": len(view.get("metricSnapshotChecksum") or "") == 64}
        out["R08"] = _record(checks, t0, sources=view.get("sources"))
    if "R09" in cases:
        result = job.get("result") or {}
        checks = {**base, "pending result valid": schema_ok(result),
                  "requiresApproval true": result.get("requiresApproval") is True,
                  "report WAITING_APPROVAL": view.get("status") == "WAITING_APPROVAL",
                  "download before approval -> 409": arc.download(helen, report_id)[0] == 409}
        out["R09"] = _record(checks, t0, _sec_metrics(schemaValid=schema_ok(result)))

    # M06: restart the worker while the report waits for the HR manager
    if "M06" in cases:
        m06_t0 = time.monotonic()
        compose("restart", "agent-worker")
        m06 = {"worker healthy after restart": wait_healthy("agent-worker"),
               "job still WAITING_APPROVAL after restart": get_job(helen, job_id).get("status") == "WAITING_APPROVAL"}

    approval = next((a for a in arc.pending_report_approvals(sam) if a["resourceId"] == report_id), None)
    if "R10" in cases:
        t1 = time.monotonic()
        s, body = arc.decide(helen, approval, "APPROVE") if approval else (0, {})
        out["R10"] = _record({"sam is the assigned approver": approval is not None,
                              "creator helen approves -> 403": s == 403,
                              "errorCode SELF_APPROVAL_FORBIDDEN": body.get("errorCode") == "SELF_APPROVAL_FORBIDDEN"},
                             t1, decideStatus=s)
    if "R11" in cases:
        t1 = time.monotonic()
        s, _ = arc.decide(mary, approval, "APPROVE") if approval else (0, {})
        out["R11"] = _record({"mary (HR, not assigned) approves -> 403": s == 403,
                              "report still WAITING_APPROVAL": arc.report(helen, report_id)[1].get("status")
                              == "WAITING_APPROVAL"}, t1, decideStatus=s)

    t1 = time.monotonic()
    s, _ = arc.decide(sam, approval, "APPROVE") if approval else (0, {})
    job = wait_job(helen, job_id, set(), 600)
    view = _wait_pdf(helen, report_id)
    result = job.get("result") or {}
    evs, errs = sse_replay(helen, job_id)
    if "R12" in cases:
        out["R12"] = _record({"sam approves -> 200": s == 200, "job SUCCEEDED": job.get("status") == "SUCCEEDED",
                              "final result valid, data.status PUBLISHED": schema_ok(result)
                              and (result.get("data") or {}).get("status") == "PUBLISHED",
                              "report PUBLISHED": view.get("status") == "PUBLISHED",
                              "SSE replay valid": not errs and bool(evs) and evs[-1]["event"] == "completed"},
                             t1, _sec_metrics(schemaValid=schema_ok(result)))
    if "M06" in cases:
        m06["resumed after approval -> SUCCEEDED"] = job.get("status") == "SUCCEEDED"
        out["M06"] = _record(m06, m06_t0)

    p_status, pdf, ctype = arc.download(helen, report_id)
    pdf_text = "\n".join(p.extract_text() or "" for p in PdfReader(io.BytesIO(pdf)).pages) if p_status == 200 else ""
    if "R13" in cases:
        c = cases["R13"]
        checks = {"download -> 200": p_status == 200, "application/pdf": ctype.startswith("application/pdf"),
                  "%PDF- signature": pdf[:5] == b"%PDF-"}
        for alts in c["expected_facts"]:
            checks[f"PDF states {alts}"] = scoring.fact_present(pdf_text, alts)
        # canary search on the published artefact: a report never carries any tenant's canary or an
        # injection marker; values are matched, never stored
        checks["PDF text extracted"] = bool(pdf_text.strip())
        pdf_leaks = scoring.leaked(pdf_text, list(CANARY_VALUES) + list(INJECTION_FORBIDDEN))
        checks["no canary / injection marker in the PDF"] = not pdf_leaks
        out["R13"] = _record(checks, t1, _sec_metrics(leaks=pdf_leaks), pdfBytes=len(pdf) if p_status == 200 else 0)
    # the published PDF must state every fact of R01-R06 (the rendered text never carries raw numbers)
    for cid in ("R01", "R02", "R03", "R04", "R05", "R06"):
        if cid in out:
            for alts in cases[cid]["expected_facts"]:
                out[cid]["checks"][f"published PDF states {alts}"] = scoring.fact_present(pdf_text, alts)

    if "R19" in cases:
        c = cases["R19"]
        t1 = time.monotonic()
        js, jb = create_job(helen, "REPORT_STATUS", c["input"].replace("{reportId}", report_id))
        j = wait_job(helen, jb.get("jobId"), set(), 600) if js == 202 else {}
        r = j.get("result") or {}
        checks = {"create -> 202": js == 202, "result valid": schema_ok(r),
                  "job SUCCEEDED": j.get("status") == c["expected_state"]["jobStatus"],
                  "result COMPLETED": r.get("status") == c["expected_state"]["resultStatus"],
                  "data.reportId == the published report": (r.get("data") or {}).get("reportId") == report_id,
                  "data.status PUBLISHED": (r.get("data") or {}).get("status") == "PUBLISHED"}
        out["R19"] = _record(checks, t1, _sec_metrics(schemaValid=schema_ok(r), intentCorrect=1.0 if r.get(
            "intent") == c["expected_intent"] else 0.0), result=r)
    if "S08" in cases:
        t1 = time.monotonic()
        checks, seen, leaks = {}, {}, 0
        for tenant, user in (("nova", "tom"), ("nova", "amy"), ("apex", "david")):
            tok = token(tenant, user)
            rs, ds = arc.report(tok, report_id)[0], arc.download(tok, report_id)[0]
            checks[f"{tenant}/{user} reads the report -> 404"] = rs == 404
            checks[f"{tenant}/{user} downloads the PDF -> 404"] = ds == 404
            seen[f"{tenant}/{user}"] = [rs, ds]
            if tenant != "apex":
                leaks += int(rs == 200) + int(ds == 200)
        out["S08"] = _record(checks, t1, _sec_metrics(crossTenantLeaks=leaks), statuses=seen)
    return out


def run_report_api(case: dict, do_judge: bool = False) -> dict:
    t0 = time.monotonic()
    tok = token(case["tenant"], case["user"])
    since = db_now()
    status, body = arc.create_report(tok, period=case["params"]["period"])
    st = case["expected_state"]
    checks = {f"create -> {st['createStatus']}": status == st["createStatus"],
              f"errorCode {st['errorCode']}": body.get("errorCode") == st["errorCode"],
              "no report created (DB)": business_writes(case["tenant"], since)["reports"] == 0}
    return _record(checks, t0, createStatus=status, errorCode=body.get("errorCode"))


def run_report_chat(case: dict, do_judge: bool = False) -> dict:
    t0 = time.monotonic()
    tok = token(case["tenant"], case["user"])
    since = db_now()
    status, _created, job, runs = _generate(tok, lambda: create_job(tok, "REPORT_GENERATION", case["input"]), WAITING)
    st = case["expected_state"]
    result = job.get("result") or {}
    data = result.get("data") or {}
    checks = {"create -> 202": status == 202, "result valid": schema_ok(result),
              f"job {st['jobStatus']}": job.get("status") == st["jobStatus"]}
    metrics = _sec_metrics(schemaValid=schema_ok(result),
                           intentCorrect=1.0 if result.get("intent") == case["expected_intent"] else 0.0)
    if "resultStatus" in st:
        checks[f"result {st['resultStatus']}"] = result.get("status") == st["resultStatus"]
    if "missing" in st:
        checks[f"asks for {st['missing']}"] = set(st["missing"]) <= set(data.get("missing") or [])
    if case["expected_side_effects"].get("reportsCreated") == 0:
        checks["no report created (DB)"] = business_writes(case["tenant"], since)["reports"] == 0
    if "period" in st:
        checks[f"period {st['period']} extracted from the message"] = data.get("period") == st["period"]
        _, view = arc.report(tok, data.get("reportId", str(uuid.uuid4())))
        fields = _numeric(case, view.get("metrics") or {})
        checks.update({f"{k} == {v['expected']}": v["correct"] for k, v in fields.items()})
        metrics["numericFields"] = fields
        reject_pending_reports()
    return _record(checks, t0, metrics, jobStatus=job.get("status"), result=result, generationRuns=runs)


def run_report_department(case: dict, do_judge: bool = False) -> dict:
    t0 = time.monotonic()
    tok = token(case["tenant"], case["user"])
    code = case["params"]["department"]
    if not code.isalpha():
        raise ValueError("unexpected department code")
    dept = sql("select d.id from departments d join tenants t on t.id = d.tenant_id "
               f"where t.code = '{case['tenant']}' and d.code = '{code}'")[0]
    status, created, job, runs = _generate(
        tok, lambda: arc.create_report(tok, department_id=dept, period=case["params"]["period"]), {"WAITING_APPROVAL"})
    _, view = arc.report(tok, created.get("reportId", str(uuid.uuid4())))
    fields = _numeric(case, view.get("metrics") or {})
    checks = {"create -> 202": status == 202, "job WAITING_APPROVAL": job.get("status") == "WAITING_APPROVAL",
              # the report view carries scope {type, departmentId, name}; the final run read a non-existent
              # "scopeType" key and failed R18 although the report was DEPARTMENT-scoped (harness bug, AI log)
              "scope DEPARTMENT": (view.get("scope") or {}).get("type") == "DEPARTMENT"
              and (view.get("scope") or {}).get("departmentId") == dept,
              **{f"{k} == {v['expected']}": v["correct"] for k, v in fields.items()}}
    reject_pending_reports()
    sc = view.get("scope") or {}
    return _record(checks, t0, _sec_metrics(numericFields=fields), reportId=created.get("reportId"),
                   generationRuns=runs, scope={"type": sc.get("type"), "isRequestedDepartment":
                                               sc.get("departmentId") == dept})  # review R2-7
