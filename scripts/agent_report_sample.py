#!/usr/bin/env python3
"""Writer reliability sample: starts a few real report jobs with the local model and records whether each
draft passed the Java Report Validator (WAITING_APPROVAL) or failed closed (REPORT_VALIDATION_FAILED).

No fakes and no SQL writes: reports are created and, afterwards, rejected through the public API by the
assigned HR Manager (TEST-ONLY hygiene). The number of validation attempts per job is read from the audit log
(read-only SQL). Output: docs/evidence/m6/agent-report-sample.json.

Run with the stack up: bash scripts/agent-report-check.sh is the acceptance check; this script is only the
reliability sample (same environment):
  uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
    --with rfc3339-validator==0.1.4 --with pypdf==6.1.1 python scripts/agent_report_sample.py
"""

from __future__ import annotations

import datetime as dt
import json
import sys
import uuid

from agent_live_check import ROOT, login, passwords, sql
from agent_report_check import (
    build_info,
    create_report,
    reject_pending,
    report,
    wait_status,
)

OUT = ROOT / "docs" / "evidence" / "m6" / "agent-report-sample.json"
WAITING = {"WAITING_APPROVAL"}


def attempts(job_id: str) -> int:
    rows = sql("select count(*) from audit_logs where action = 'REPORT_DRAFT_VALIDATE' "
               f"and details->>'agentJobId' = '{uuid.UUID(job_id)}'")
    return int(rows[0]) if rows else 0


def main() -> int:
    pw = passwords()
    helen, sam, john = (login("apex", u, pw) for u in ("helen", "sam", "john"))
    it_dept = sql("select d.id from departments d join tenants t on t.id = d.tenant_id "
                  "where t.code = 'apex' and d.code = 'IT'")[0]
    plan = [("helen", helen, None, "2026-07"), ("helen", helen, None, "2026-08"), ("helen", helen, None, "2026-09"),
            ("john", john, it_dept, "2026-10")]
    out: dict = {"startedAt": dt.datetime.now(dt.UTC).isoformat(), "build": build_info(),
                 "rejectedBefore": reject_pending([sam, helen]), "runs": []}
    for who, token, dept, period in plan:  # one at a time: the CPU-only model serialises anyway
        status, body = create_report(token, dept, period)
        run = {"creator": who, "period": period, "scope": "DEPARTMENT IT" if dept else "TENANT", "http": status}
        if status == 202:
            j = wait_status(token, body["jobId"], WAITING)
            _, r = report(token, body["reportId"])
            run.update({"reportId": body["reportId"], "jobStatus": j.get("status"), "reportStatus": r.get("status"),
                        "failureReason": r.get("failureReason"), "validationAttempts": attempts(body["jobId"])})
        out["runs"].append(run)
        print(json.dumps(run, ensure_ascii=False), flush=True)
    out["rejectedAfter"] = reject_pending([sam, helen])
    passed = sum(r.get("jobStatus") == "WAITING_APPROVAL" for r in out["runs"])
    out["summary"] = {"runs": len(out["runs"]), "passedValidation": passed,
                      "firstAttempt": sum(r.get("jobStatus") == "WAITING_APPROVAL" and r.get("validationAttempts") == 1
                                          for r in out["runs"])}
    out["finishedAt"] = dt.datetime.now(dt.UTC).isoformat()
    OUT.write_text(json.dumps(out, ensure_ascii=False, indent=2) + "\n")
    print("SUMMARY:", json.dumps(out["summary"]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
