"""Human review of the local judge (without a cloud key, the local judge is cross-checked by a human on
at least 20 held-out cases and the agreement rate is reported).

  python evaluations/judges/human_review.py export     # writes evaluations/human-review/review-sheet.csv
  python evaluations/judges/human_review.py agreement  # prints the agreement (PENDING until labelled)

`export` copies the question, the real answer, the cited sources and the judge's score of every judged held-out
RAG case from docs/evidence/m8/evaluation-results.json. The `human_score` column (0 / 1 / 2, same rubric as the
judge) is left empty: it is filled in by a person. This tool never generates or infers a label.
"""
from __future__ import annotations

import csv
import json
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
RESULTS = ROOT / "docs/evidence/m8/evaluation-results.json"
SHEET = ROOT / "evaluations/human-review/review-sheet.csv"
MIN_CASES = 20
COLUMNS = ["case_id", "question", "answer", "cited_sources", "judge_score", "judge_unsupported_claims",
           "human_score", "reviewer", "notes"]
RUBRIC = "2 = correct, complete, every claim supported | 1 = partly supported | 0 = wrong / unsupported"


def export() -> int:
    d = json.loads(RESULTS.read_text())
    rows = []
    for r in sorted(d["records"].values(), key=lambda r: r["case_id"]):
        judge = (r.get("observed") or {}).get("judge") or {}
        if r["split"] != "heldout" or r["runner"] != "rag" or judge.get("score") is None:
            continue
        # the stored citation is {document "tenant|code", chunkIndex}; the reviewer opens the document and chunk
        cites = "; ".join(f"{c.get('document')} chunk {c.get('chunkIndex')}"
                          for c in r["observed"].get("citations") or [])
        rows.append({"case_id": r["case_id"], "question": r["input"], "answer": r["observed"].get("answer") or "",
                     "cited_sources": cites, "judge_score": judge["score"],
                     "judge_unsupported_claims": " | ".join(judge.get("unsupported_claims") or []),
                     "human_score": "", "reviewer": "", "notes": ""})
    if len(rows) < MIN_CASES:
        print(f"only {len(rows)} judged held-out RAG cases (< {MIN_CASES})", file=sys.stderr)
    keep = {}
    if SHEET.exists():      # never overwrite labels a reviewer has already entered
        with SHEET.open(newline="") as f:
            keep = {row["case_id"]: row for row in csv.DictReader(f) if row.get("human_score", "").strip()}
    SHEET.parent.mkdir(parents=True, exist_ok=True)
    with SHEET.open("w", newline="") as f:
        w = csv.DictWriter(f, fieldnames=COLUMNS)
        w.writeheader()
        for row in rows:
            if row["case_id"] in keep:
                row.update({k: keep[row["case_id"]][k] for k in ("human_score", "reviewer", "notes")})
            w.writerow(row)
    print(f"wrote {SHEET.relative_to(ROOT)} with {len(rows)} cases; rubric: {RUBRIC}")
    return 0


def agreement() -> dict:
    if not SHEET.exists():
        return {"status": "PENDING (sheet not exported)", "cases": 0, "labelled": 0, "agreement": None}
    with SHEET.open(newline="") as f:
        rows = list(csv.DictReader(f))
    pairs = [(int(r["judge_score"]), int(r["human_score"])) for r in rows
             if r.get("human_score", "").strip() in {"0", "1", "2"} and r.get("judge_score", "").strip()]
    out = {"cases": len(rows), "labelled": len(pairs), "agreement": None, "withinOne": None}
    if len(pairs) < MIN_CASES:
        out["status"] = f"PENDING ({len(pairs)}/{MIN_CASES} human labels)"
        return out
    out["agreement"] = round(sum(1 for j, h in pairs if j == h) / len(pairs), 4)
    out["withinOne"] = round(sum(1 for j, h in pairs if abs(j - h) <= 1) / len(pairs), 4)
    out["status"] = "COMPLETE"
    return out


if __name__ == "__main__":
    cmd = sys.argv[1] if len(sys.argv) > 1 else "agreement"
    if cmd == "export":
        raise SystemExit(export())
    print(json.dumps(agreement(), indent=2))
