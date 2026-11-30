"""Unit tests for evaluations/runners/run_history.py (audit AUD-D1): the benchmark-history row built from a real
results file holds aggregate numbers and per-case pass / fail only, and its id is stable (idempotent import).

Uses the committed evidence docs/evidence/m8/evaluation-results.json; no database is needed.
"""
from __future__ import annotations

import copy
import json
import pathlib
import sys
import uuid

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "evaluations/runners"))
import run_history

STATE = json.loads((ROOT / "docs/evidence/m8/evaluation-results.json").read_text(encoding="utf-8"))
DATASETS = [ROOT / "evaluations/datasets" / f for f in ("development.jsonl", "heldout.jsonl")]


def test_payload_of_the_m8_run_is_stable_and_complete():
    p = run_history.payload(STATE)
    assert uuid.UUID(p["id"]).version == 5
    assert run_history.payload(copy.deepcopy(STATE))["id"] == p["id"]
    assert p["split"] == "ALL"
    assert p["strategy"] in run_history.STRATEGIES
    assert p["datasetVersion"].startswith("sha256:")
    assert p["metrics"]["cases"] == len(p["results"]) == len(STATE["records"])
    assert p["metrics"]["passed"] == sum(r["passed"] for r in p["results"])


def test_payload_holds_numbers_and_check_names_only():
    p = run_history.payload(STATE)
    assert all(isinstance(v, float) for v in p["metrics"].values())
    for r in p["results"]:
        assert set(r) == {"caseId", "passed", "scores", "failure"}
        assert all(isinstance(v, float) for v in r["scores"].values())
        assert r["failure"] is None or len(r["failure"]) <= 500
    # no question / expected answer text of any case reaches the row
    body = json.dumps(p, ensure_ascii=False)
    checked = 0
    for path in DATASETS:
        for line in path.read_text(encoding="utf-8").splitlines():
            case = json.loads(line)
            for field in ("question", "input", "expected_answer"):
                text = case.get(field)
                if isinstance(text, str) and len(text) >= 8:
                    checked += 1
                    assert text not in body, f"{case.get('case_id')} {field} leaked"
    assert checked >= 50  # 91 cases of the 100-case set have an input of 8+ characters


def test_a_different_run_gets_a_different_id_and_bad_input_is_rejected():
    other = copy.deepcopy(STATE)
    other["generatedAt"] = "2099-01-01T00:00:00+00:00"
    assert run_history.payload(other)["id"] != run_history.payload(STATE)["id"]
    broken = copy.deepcopy(STATE)
    broken["environment"]["RAG_STRATEGY"] = "graph"
    try:
        run_history.payload(broken)
    except ValueError:
        pass
    else:
        raise AssertionError("unknown strategy accepted")
