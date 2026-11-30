"""Benchmark history.

``run_evaluation.py`` calls :func:`record` after every completed run. The same function imports an existing results
file, so earlier evidence (for example the run) can be loaded into an empty database:

    bash scripts/evaluation-history.sh docs/evidence/m8/evaluation-results.json (make evaluation-history)

Only aggregate numbers and per-case pass / fail are stored - never case inputs, answers or retrieved text. The run id
is derived from the results file identity, so importing the same file twice inserts nothing new.
"""
from __future__ import annotations

import json
import os
import pathlib
import subprocess
import sys
import uuid

ROOT = pathlib.Path(__file__).resolve().parents[2]
SPLITS = {"development": "DEVELOPMENT", "heldout": "TEST", "all": "ALL"}
STRATEGIES = {"dense", "hybrid", "hybrid_rerank"}
NAMESPACE = uuid.UUID("6f1d3c52-6a0e-4e55-9b52-6d3a1f0e2a10")

SQL = """
WITH p AS (SELECT :'payload'::jsonb AS j),
run AS (
    INSERT INTO evaluation_runs (id, dataset_version, dataset_split, model_id, retrieval_strategy, status,
                                 started_at, completed_at, metrics_json)
    SELECT (j->>'id')::uuid, j->>'datasetVersion', j->>'split', j->>'modelId', j->>'strategy', 'COMPLETED',
           (j->>'startedAt')::timestamptz, (j->>'completedAt')::timestamptz, j->'metrics'
      FROM p
    ON CONFLICT (id) DO NOTHING
    RETURNING id)
INSERT INTO evaluation_results (run_id, case_id, passed, scores_json, failure_reason)
SELECT run.id, r->>'caseId', (r->>'passed')::boolean, r->'scores', r->>'failure'
  FROM run, p, jsonb_array_elements(p.j->'results') AS r
RETURNING case_id;
"""


def _numeric(d: dict) -> dict[str, float]:
    return {k: float(v) for k, v in (d or {}).items() if isinstance(v, (int, float)) and not isinstance(v, bool)}


def payload(state: dict) -> dict:
    """Builds the history row from a results file (``state`` as written by run_evaluation.py)."""
    env = state.get("environment") or {}
    strategy = env.get("RAG_STRATEGY") or ""
    model = env.get("LOCAL_CHAT_MODEL") or ""
    if strategy not in STRATEGIES:
        raise ValueError(f"unknown RAG_STRATEGY {strategy!r}")
    if not model:
        raise ValueError("LOCAL_CHAT_MODEL missing from the results environment")
    split = state.get("split", "all")
    summary = (state.get("summary") or {}).get("all") or {}
    metrics = _numeric(summary)
    metrics["cases"] = float(summary.get("cases", 0))
    metrics["passed"] = float(summary.get("passed", 0))
    invocations = state.get("invocations") or []
    started = invocations[0].get("startedAt") if invocations else state.get("generatedAt")
    identity = f"{state.get('datasetChecksum')}|{state.get('generatedAt')}|{split}|{sorted(state.get('records', {}))}"
    results = []
    for cid, rec in sorted((state.get("records") or {}).items()):
        failed = "; ".join(rec.get("failedChecks") or [])[:500] or None
        results.append({"caseId": cid[:16], "passed": bool(rec.get("passed")),
                        "scores": _numeric(rec.get("metrics") or {}), "failure": failed})
    return {"id": str(uuid.uuid5(NAMESPACE, identity)),
            "datasetVersion": f"sha256:{(state.get('datasetChecksum') or '')[:16]}",
            "split": SPLITS.get(split, "ALL"), "modelId": model[:80], "strategy": strategy,
            "startedAt": started, "completedAt": state.get("completedAt"), "metrics": metrics, "results": results}


def record(state: dict) -> int:
    """Inserts the run (idempotent). Returns the number of case rows inserted (0 when it already exists)."""
    body = json.dumps(payload(state), ensure_ascii=False)
    env = dict(os.environ)
    cmd = ["docker", "compose", "exec", "-T", "-e", "PGPASSWORD", "postgres", "psql", "-h", "127.0.0.1",
           "-U", env["DB_USER"], "-d", env["DB_NAME"], "-v", "ON_ERROR_STOP=1", "-v", f"payload={body}", "-tA", "-f", "-"]
    res = subprocess.run(cmd, cwd=ROOT, env={**env, "PGPASSWORD": env["DB_PASSWORD"]}, input=SQL,
                         capture_output=True, text=True, check=True, timeout=120)
    return len([line for line in res.stdout.splitlines() if line.strip()])


def main(argv: list[str]) -> int:
    if len(argv) != 1:
        print("usage: run_history.py <results.json>", file=sys.stderr)
        return 2
    state = json.loads((ROOT / argv[0]).read_text(encoding="utf-8"))
    n = record(state)
    print(f"evaluation run {payload(state)['id']}: {n} case rows inserted" + (" (already recorded)" if n == 0 else ""))
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
