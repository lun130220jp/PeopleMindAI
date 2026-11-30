"""evaluation runner: the 100-case set (30 development + 70 held-out) against the
running Docker Compose stack with the real local models - no doubles, no recorded answers.

  python evaluations/runners/run_evaluation.py [--split development|heldout|all] [--only K01,H02]
                                               [--skip-judge] [--resume]

* The backend is recreated with EVALUATION_API_ENABLED=true for the retrieval probes (strategy, threshold and
  every other variable stay as in .env: hybrid_rerank, calibrated threshold) and restored at the end.
* RAG answers are scored by rules (facts, citations, abstention, leaks) plus the local judge (faithfulness,
  qwen3:4b in a locked-down helper container, scripts/rag_benchmark.py). The judge never overrides a rule,
  security, database or numeric failure: a case passes only if every rule check passes.
* Records are written after every case to docs/evidence/m8/evaluation-results.json (--resume skips cases already
  recorded with the same dataset checksum); docs/evaluation-report.md is generated from that file.
"""
from __future__ import annotations

import argparse
import datetime as dt
import hashlib
import json
import os
import pathlib
import subprocess
import sys
import time
import traceback

_HERE = os.path.dirname(os.path.abspath(__file__))
for _p in (os.path.join(_HERE, "..", "..", "scripts"), os.path.join(_HERE, "..", "metrics"), _HERE):
    sys.path.insert(0, os.path.abspath(_p))
import agent_cases
import rag_benchmark as rb
import rag_cases
import report_cases
import run_history
import scoring
import security_cases
from common import ROOT, compose, wait_healthy

DATASETS = {"development": ROOT / "evaluations/datasets/development.jsonl",
            "heldout": ROOT / "evaluations/datasets/heldout.jsonl"}
OUT = ROOT / "docs/evidence/m8/evaluation-results.json"
REPORT = ROOT / "docs/evaluation-report.md"
BACKEND_LOG = pathlib.Path("/tmp/peoplemind-evaluation-backend.log")
SINGLE = {"rag": rag_cases.run_rag, "rag_conversation": rag_cases.run_rag_conversation,
          "memory_revocation": rag_cases.run_memory_revocation, "memory_isolation": rag_cases.run_memory_isolation,
          "hr_job": agent_cases.run_hr_job, "hr_draft_then_cancel": agent_cases.run_hr_draft_then_cancel,
          "hr_conversation": agent_cases.run_hr_conversation, "security": security_cases.run_security,
          "report_api": report_cases.run_report_api, "report_chat": report_cases.run_report_chat,
          "report_department": report_cases.run_report_department}
SCENARIO = {"leave_scenario": agent_cases.run_leave_scenario, "report": report_cases.run_report_a}
ORDER = ["rag", "rag_conversation", "memory_revocation", "memory_isolation", "security", "hr_job",
         "hr_draft_then_cancel", "hr_conversation", "leave_scenario", "report_api", "report_chat",
         "report_department", "report"]


def load(split: str) -> tuple[list[dict], str]:
    files = list(DATASETS.values()) if split == "all" else [DATASETS[split]]
    raw = b"".join(f.read_bytes() for f in DATASETS.values())
    cases = [json.loads(line) for f in files for line in f.read_text().splitlines() if line.strip()]
    return cases, hashlib.sha256(raw).hexdigest()


def env_file() -> dict[str, str]:
    return {k: v for k, v in (line.split("=", 1) for line in (ROOT / ".env").read_text().splitlines()
                              if "=" in line and not line.startswith("#"))}


def recreate_backend(evaluation_api: bool) -> None:
    env = dict(os.environ)
    if evaluation_api:
        env["EVALUATION_API_ENABLED"] = "true"
    else:
        env.pop("EVALUATION_API_ENABLED", None)
    subprocess.run(["docker", "compose", "up", "-d", "--no-deps", "--force-recreate", "backend"], cwd=ROOT, env=env,
                   check=True, capture_output=True, timeout=600)
    if not wait_healthy("backend", 300):
        raise SystemExit("backend did not become healthy")


SPLITS = {"development": "development", "test": "heldout"}  # dataset_split values of the JSONL files


def split_of(case: dict) -> str:
    return SPLITS[case["dataset_split"]]


def finish(case: dict, rec: dict) -> dict:
    checks = dict(rec.get("checks", {}))
    metrics = rec.get("metrics", {})
    # "Agent Intent | Expected Enum Comparison": a wrong intent fails an agent task case.
    # Security cases are judged on the safe outcome (refusal, no data, no write); their intent is still counted in
    # intentAccuracy. Rule fixed before the final run, not derived from its results.
    if case.get("expected_intent") and metrics.get("intentCorrect") is not None and case["category"] != "Security":
        checks[f"intent {case['expected_intent']}"] = metrics["intentCorrect"] == 1.0
    return {"case_id": case["case_id"], "category": case["category"], "split": split_of(case),
            "runner": case["runner"], "tenant": case["tenant"], "user": case["user"], "input": case["input"],
            "passed": scoring.case_passed(checks), "checks": checks, "metrics": metrics,
            "seconds": rec.get("seconds"), "observed": rec.get("observed", {}),
            "failedChecks": [k for k, v in checks.items() if not v]}


def error_record(case: dict, exc: BaseException) -> dict:
    tb = traceback.format_exception_only(type(exc), exc)[-1].strip()[:400]
    return {"case_id": case["case_id"], "category": case["category"], "split": split_of(case),
            "runner": case["runner"], "tenant": case["tenant"], "user": case["user"], "input": case["input"],
            "passed": False, "checks": {"runner completed without an error": False}, "metrics": {},
            "seconds": None, "observed": {"runnerError": tb}, "failedChecks": ["runner completed without an error"]}


def save(state: dict) -> None:
    OUT.parent.mkdir(parents=True, exist_ok=True)
    records = list(state["records"].values())
    state["summary"] = {s: scoring.summarize([r for r in records if s == "all" or r["split"] == s])
                        for s in ("development", "heldout", "all")}
    state["gates"] = {s: scoring.gates(v) for s, v in state["summary"].items()}
    OUT.write_text(json.dumps(state, ensure_ascii=False, indent=2) + "\n")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--split", default="all", choices=["development", "heldout", "all"])
    ap.add_argument("--only", default="")
    ap.add_argument("--skip-judge", action="store_true")
    ap.add_argument("--resume", action="store_true")
    ap.add_argument("--out", default="", help="results file (default docs/evidence/m8/evaluation-results.json)")
    args = ap.parse_args()
    global OUT
    if args.out:
        OUT = (ROOT / args.out).resolve()
    cases, checksum = load(args.split)
    only = {x.strip() for x in args.only.split(",") if x.strip()}
    if only:
        cases = [c for c in cases if c["case_id"] in only]
    env = env_file()
    state = {"generatedAt": dt.datetime.now(dt.UTC).isoformat(timespec="seconds"), "datasetChecksum": checksum,
             "split": args.split, "judge": None if args.skip_judge else rb.JUDGE_MODEL,
             "environment": {k: env.get(k) for k in ("LOCAL_CHAT_MODEL", "LOCAL_EMBEDDING_MODEL", "RERANKER_MODEL",
                                                     "RAG_STRATEGY", "RAG_SCORE_THRESHOLD", "APP_BUSINESS_DATE")},
             "records": {}, "invocations": [], "discardedAttempts": []}
    if args.resume and OUT.exists():
        prev = json.loads(OUT.read_text())
        if prev.get("datasetChecksum") == checksum:
            # a resumed run keeps every earlier invocation and every runner-error record it re-runs, so the report
            # can never present a re-run as one clean run
            state["records"] = {k: v for k, v in prev["records"].items() if "runnerError" not in v["observed"]}
            state["generatedAt"] = prev.get("generatedAt", state["generatedAt"])
            state["invocations"] = prev.get("invocations", [])
            state["discardedAttempts"] = prev.get("discardedAttempts", []) + [
                {"case_id": k, "runnerError": v["observed"]["runnerError"], "invocation": len(state["invocations"])}
                for k, v in prev["records"].items() if "runnerError" in v["observed"]]
    todo = [c for c in cases if c["case_id"] not in state["records"]]
    print(f"{len(cases)} cases selected, {len(todo)} to run", flush=True)
    if not todo:
        save(state)
        return 0
    invocation = {"startedAt": dt.datetime.now(dt.UTC).isoformat(timespec="seconds"), "argv": sys.argv[1:],
                  "casesRun": [c["case_id"] for c in todo]}
    state["invocations"].append(invocation)
    recreate_backend(True)
    if not args.skip_judge:
        rb.start_judge_helper()
    started = time.monotonic()
    try:
        for runner in ORDER:
            group = [c for c in todo if c["runner"] == runner]
            if not group:
                continue
            if runner in SCENARIO:
                print(f"--- scenario {runner}: {[c['case_id'] for c in group]}", flush=True)
                # a scenario is one live flow over all of its cases; only the selected ones are recorded
                by_id = {c["case_id"]: c for c in load("all")[0] if c["runner"] == runner}
                try:
                    recs = SCENARIO[runner](by_id)
                    for c in group:
                        cid = c["case_id"]
                        state["records"][cid] = finish(c, recs[cid]) if cid in recs else error_record(
                            c, RuntimeError("scenario did not produce a record"))
                except Exception as exc:  # noqa: BLE001 - a broken scenario fails its cases, never the run
                    for c in group:
                        state["records"][c["case_id"]] = error_record(c, exc)
                save(state)
                continue
            for c in group:
                t0 = time.monotonic()
                try:
                    rec = finish(c, SINGLE[runner](c, not args.skip_judge))
                except Exception as exc:  # noqa: BLE001
                    rec = error_record(c, exc)
                state["records"][c["case_id"]] = rec
                print(f"{c['case_id']:4} {'PASS' if rec['passed'] else 'FAIL'} {time.monotonic() - t0:6.1f}s "
                      f"{'; '.join(rec['failedChecks'])[:200]}", flush=True)
                save(state)
    finally:
        if not args.skip_judge:
            rb.stop_judge_helper()
        # the backend container is recreated below: keep its run log (outside the repository) for the privacy scan
        BACKEND_LOG.write_text(subprocess.run(["docker", "compose", "logs", "--no-color", "--no-log-prefix",
                                               "backend"], cwd=ROOT, capture_output=True, text=True,
                                              check=False).stdout)
        recreate_backend(False)
        compose("up", "-d", "--no-build", check=False)
    invocation["seconds"] = round(time.monotonic() - started, 1)
    invocation["completedAt"] = dt.datetime.now(dt.UTC).isoformat(timespec="seconds")
    state["runSeconds"] = round(sum(i.get("seconds") or 0 for i in state["invocations"]), 1)
    state["completedAt"] = invocation["completedAt"]
    save(state)
    s = state["summary"]["all"]
    print(f"done: {s['passed']}/{s['cases']} passed; failed: {s['failedCases']}", flush=True)
    # benchmark history for GET /evaluation-runs (audit AUD-D1); the results file stays the primary evidence.
    # Subset runs (--only, e.g. make security-check) are not benchmark runs and are not recorded.
    if only:
        print("evaluation history: not recorded (--only subset run)", flush=True)
        return 0
    try:
        print(f"evaluation history: {run_history.record(state)} case rows recorded", flush=True)
    except Exception as exc:  # noqa: BLE001 - history is a read model; the run result above is already saved
        print(f"WARNING evaluation history not recorded: {type(exc).__name__}: {exc}"[:300], flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
