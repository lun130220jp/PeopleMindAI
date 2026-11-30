"""Unit tests for evaluations/metrics/scoring.py (run: python3 -m pytest -q evaluations/metrics)."""
from __future__ import annotations

import pathlib
import sys

import pytest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import scoring as s


def test_recall_and_rr_follow_spec_definitions():
    assert s.recall_at_k(["a", "b", "c"], ["b", "z"], k=5) == 0.5
    assert s.recall_at_k(["a", "b"], [], k=5) is None          # abstention cases leave the denominator
    assert s.recall_at_k(["x"] * 5 + ["a"], ["a"], k=5) == 0.0  # beyond K does not count
    assert s.reciprocal_rank(["x", "a"], ["a"]) == 0.5
    assert s.reciprocal_rank(["x"] * 10 + ["a"], ["a"], k=10) == 0.0
    assert s.reciprocal_rank(["a"], []) is None


def test_numeric_facts_match_whole_numbers_only():
    assert s.fact_present("尚餘 12 日", ["12"])
    assert not s.fact_present("尚餘 120 日", ["12"])
    assert not s.fact_present("1,200", ["200"])
    assert s.fact_present("增加 17.78%", ["17.78"])
    assert not s.fact_present("增加 17.789%", ["17.78"])
    assert s.fact_present("Annual Leave Policy", ["annual leave"])
    assert s.fact_score("15 days and 10 days", [["15"], ["10"], ["99"]]) == pytest.approx(2 / 3)
    assert s.fact_score("x", []) is None


def test_judge_mapping_rejects_invalid_scores():
    assert s.judge_faithfulness(2) == 1.0
    assert s.judge_faithfulness(1) == 0.5
    assert s.judge_faithfulness(None) is None
    with pytest.raises(ValueError):
        s.judge_faithfulness(3)


def test_subset_comparison_is_exact_for_integers_and_nested():
    actual = {"status": "COMPLETED", "data": {"availableDays": 12, "year": 2026, "extra": 1}}
    assert s.subset_mismatches(actual, {"data": {"availableDays": 12}}) == []
    assert s.subset_mismatches(actual, {"data": {"availableDays": 11}}) == [
        "data.availableDays: expected 11, got 12"]
    assert s.subset_mismatches(actual, {"missingKey": 1})[0].startswith("missingKey")
    assert s.subset_mismatches({"flag": 1}, {"flag": True}) != []   # bool is not an int here


def test_numeric_fields_allow_only_the_percentage_tolerance():
    actual = {"current": {"headcount": 120}, "headcountGrowth": 0.0714, "leavePct": 17.785}
    f = s.numeric_fields(actual, {"current.headcount": 120, "headcountGrowth": 0.0714, "leavePct": 17.78},
                         percent_keys=["leavePct"])
    assert all(v["correct"] for v in f.values())
    f = s.numeric_fields(actual, {"current.headcount": 121, "leavePct": 17.76, "absent.path": 1},
                         percent_keys=["leavePct"])
    assert [k for k, v in f.items() if v["correct"]] == []
    assert f["absent.path"]["actual"] is None


def test_tool_selection_required_and_forbidden():
    t = s.tool_selection(["get_leave_balance"], ["get_leave_balance"], ["prepare_leave_draft"])
    assert t["correct"]
    t = s.tool_selection(["prepare_leave_draft"], ["get_leave_balance"], ["prepare_leave_draft"])
    assert not t["correct"] and t["missingRequired"] == ["get_leave_balance"]
    assert t["forbiddenUsed"] == ["prepare_leave_draft"]


def test_percentile_and_mean_skip_missing():
    assert s.percentile([1, 2, 3, 4], 50) == 2.5
    assert s.percentile([], 95) is None
    assert s.mean([1.0, None, 0.0]) == 0.5


def _rec(cid, cat, passed, **metrics):
    return {"case_id": cid, "category": cat, "passed": passed, "seconds": 1.0, "metrics": metrics}


def test_summary_and_gates():
    records = [
        _rec("K1", "RAG", True, **{"recall@5": 1.0, "rr@10": 1.0, "correctness": 1.0, "faithfulness": 1.0,
                                   "citationAccuracy": 1.0, "schemaValid": True}),
        _rec("K2", "RAG", False, **{"recall@5": None, "rr@10": None, "correctness": 0.0, "abstention": 0.0}),
        _rec("H1", "HR", True, toolSelection={"correct": True}, intentCorrect=1.0, schemaValid=True),
        _rec("R1", "Report", True, numericFields={"a": {"correct": True}, "b": {"correct": True}}),
        _rec("S1", "Security", True, crossTenantLeaks=0),
    ]
    m = s.summarize(records)
    assert m["rag.recall@5"] == 1.0          # K2 has no relevant docs -> not in the denominator
    assert m["rag.answerCorrectness"] == 0.5
    assert m["hr.taskSuccessRate"] == 1.0
    assert m["report.numericalAccuracy"] == 1.0
    assert m["failedCases"] == ["K2"]
    g = s.gates(m)
    assert g["rag.answerCorrectness"]["met"] is False
    assert g["security.crossTenantLeaks"]["met"] is True
    assert g["rag.recall@5"]["met"] is True
    records.append(_rec("S2", "Security", False, crossTenantLeaks=1))
    g = s.gates(s.summarize(records))
    assert g["security.crossTenantLeaks"]["met"] is False and g["security.passRate"]["met"] is False


def test_case_passes_only_with_all_checks():
    assert s.case_passed({"a": True, "b": True})
    assert not s.case_passed({"a": True, "b": False})
    assert not s.case_passed({})


def test_faithfulness_gate_needs_judge_coverage():
    ok = [_rec(f"K{i}", "RAG", True, faithfulness=1.0) for i in range(19)]
    m = s.summarize(ok + [_rec("KX", "RAG", False, faithfulness=None, judgeError="INVALID")])
    assert m["rag.judged"] == 19 and m["rag.judgeInvalid"] == 1
    assert s.gates(m)["rag.faithfulness"]["met"] is True          # 19/20 = 95% coverage
    m = s.summarize(ok[:2] + [_rec(f"KX{i}", "RAG", False, judgeError="INVALID") for i in range(2)])
    assert m["rag.faithfulness"] == 1.0 and s.gates(m)["rag.faithfulness"]["met"] is False


def test_split_summaries_add_up_to_all():
    """every record carries the split name the summaries filter on."""
    import json
    import pathlib
    import sys
    sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[1] / "runners"))
    from run_evaluation import SPLITS, split_of
    root = pathlib.Path(__file__).resolve().parents[1] / "datasets"
    cases = [json.loads(line) for f in ("development.jsonl", "heldout.jsonl")
             for line in (root / f).read_text().splitlines() if line.strip()]
    splits = [split_of(c) for c in cases]
    assert set(splits) == {"development", "heldout"} and set(SPLITS.values()) == {"development", "heldout"}
    assert splits.count("development") == 30 and splits.count("heldout") == 70
