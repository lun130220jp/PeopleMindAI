"""live degradation check (ADR-006): Qdrant outage -> BM25 only; reranker outage -> RRF order.

Runs against the running stack with the real local models (nginx -> backend, configured strategy hybrid_rerank).
For each scenario it stops one dependency, asks the same questions as an Apex and a Nova employee, restarts the
dependency and waits until it is healthy again. Checks per answer: HTTP 200, every SSE event matches the contract,
outcome ANSWERED, the expected `degraded` flag, the expected fact in the answer, and only readable own-tenant
citations. Writes docs/evidence/m3/rag-degradation-check.json. Tokens and passwords are never printed or written.

Usage: uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
         --with rfc3339-validator==0.1.4 python scripts/rag_degradation_check.py
"""

from __future__ import annotations

import datetime
import json
import subprocess
import sys
import time

sys.path.insert(0, str(__import__("pathlib").Path(__file__).resolve().parent))
import rag_benchmark as rb

OUT = rb.ROOT / "docs" / "evidence" / "m3" / "rag-degradation-check.json"
QUESTIONS = [
    # (tenant, user, question, expected fact alternatives, expected source document key)
    ("apex", "david", "公司基本年假有多少日？", ["15"], "apex|annual-leave-policy"),
    ("nova", "jack", "公司基本年假有多少日？", ["18"], "nova|annual-leave-policy"),
]
SCENARIOS = [
    ("baseline", None, []),
    ("qdrant_down", "qdrant", ["DENSE_UNAVAILABLE"]),
    ("reranker_down", "agent-service", ["RERANKER_UNAVAILABLE"]),
]


def healthy(service: str, timeout: int = 300) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        cid = rb.compose("ps", "-q", service).stdout.strip()
        if cid:
            state = subprocess.run(["docker", "inspect", "-f", "{{.State.Health.Status}}", cid],
                                   capture_output=True, text=True, check=False).stdout.strip()
            if state == "healthy":
                return True
        time.sleep(3)
    return False


def ask(tenant: str, user: str, question: str, facts: list[str], source: str, expected: list[str]) -> dict:
    tok = rb.token(tenant, user)
    r = rb.chat(tok, question)
    retrieval = r.get("retrieval") or {}
    cited = [rb.DOC_KEY.get(c["documentId"], c["documentId"]) for c in r["citations"]]
    readable = rb.READERS[f"{tenant}|{user}"]
    checks = {
        "HTTP 200": r["status"] == 200,
        "SSE events match contract": not r["schemaErrors"],
        "outcome ANSWERED": r.get("outcome") == "ANSWERED",
        f"degraded == {expected}": sorted(retrieval.get("degraded") or []) == sorted(expected),
        "strategy hybrid_rerank": retrieval.get("strategy") == "hybrid_rerank",
        f"answer mentions {facts}": rb.fact_present(r["answer"], facts),
        f"cites {source}": source in cited,
        "only readable own-tenant citations": bool(cited) and all(
            k.startswith(f"{tenant}|") and rb.DOC_ID.get(k) in readable for k in cited),
    }
    return {"user": f"{tenant}/{user}", "question": question, "pass": all(checks.values()), "checks": checks,
            "outcome": r.get("outcome"), "degraded": retrieval.get("degraded"),
            "strategy": retrieval.get("strategy"), "authorizedResultCount": retrieval.get("authorizedResultCount"),
            "stages": r.get("stages"), "answer": r["answer"], "citedDocuments": cited,
            "error": (r.get("error") or {}).get("errorCode"), "seconds": r["seconds"]}


def main() -> int:
    results = []
    restart_failed = False
    for name, service, expected in SCENARIOS:
        if service:
            rb.compose("stop", service)
        try:
            for tenant, user, q, facts, source in QUESTIONS:
                res = ask(tenant, user, q, facts, source, expected)
                res["scenario"] = name
                results.append(res)
                print(f"{'PASS' if res['pass'] else 'FAIL'} {name} {res['user']} {res['seconds']}s "
                      f"outcome={res['outcome']} degraded={res['degraded']} cited={res['citedDocuments']} "
                      f"failed={[k for k, v in res['checks'].items() if not v]}", flush=True)
                print(f"     answer: {res['answer'][:200]}", flush=True)
        finally:
            if service:
                rb.compose("start", service)
                ok = healthy(service)
                print(f"{service} restarted, healthy={ok}", flush=True)
                restart_failed = restart_failed or not ok
        if restart_failed:
            return 2
        if service == "agent-service":
            time.sleep(31)  # the backend backs off the reranker for 30 s after a failure; wait it out
    failed = [f"{r['scenario']} {r['user']}" for r in results if not r["pass"]]
    OUT.write_text(json.dumps({"generatedAt": datetime.datetime.now(datetime.UTC).isoformat(timespec="seconds"),
                               "total": len(results), "failed": failed, "results": results},
                              ensure_ascii=False, indent=2) + "\n")
    print(f"{len(results) - len(failed)}/{len(results)} passed -> {OUT.relative_to(rb.ROOT)}")
    return 0 if not failed else 1


if __name__ == "__main__":
    sys.exit(main())
