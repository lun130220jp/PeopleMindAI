"""LIVE: the real pinned cross-encoder (runs inside the agent-service image, which has torch and the model cache).

    docker compose run --rm --no-deps -v ./agent-service/tests:/app/tests:ro agent-service \
        python tests/live/test_reranker_live.py
"""

import os
import time

from app.reranker import CrossEncoderScorer


def main() -> None:
    scorer = CrossEncoderScorer(os.environ["RERANKER_MODEL"], os.environ["RERANKER_REVISION"])
    query = "入職滿三年的年假有多少日？"
    passages = [
        (
            "Annual Leave Policy (HR-POL-001)\nEntitlement 年假日數\n- 3 or more completed years of service: 18 days. "
            "入職滿三年：18 日。"
        ),
        "Printer Vendor Notice\nService visit\nThe printer vendor will service the 12th floor printers.",
        "員工福利 Employee Benefits\n進修資助\n員工每年可申請最多 HKD 8,000 的進修資助。",
        "病假政策 Sick Leave Policy\n病假日數\n員工每年可享有 12 日有薪病假。",
    ] * 5  # 20 candidates, the production batch size
    t0 = time.perf_counter()
    scores = scorer.score(query, passages)
    first = time.perf_counter() - t0
    t1 = time.perf_counter()
    scorer.score(query, passages)
    warm = time.perf_counter() - t1
    best = max(range(len(passages)), key=lambda i: scores[i])
    print(f"model={scorer.model_id} first_call_s={first:.2f} warm_20_pairs_s={warm:.2f}")
    for i in range(4):
        print(f"  score={scores[i]:+.4f}  {passages[i][:40]!r}")
    assert len(scores) == 20
    assert best % 4 == 0, "the annual-leave passage must be ranked first"
    assert scores[0] > max(scores[1], scores[2], scores[3])
    print("PASS")


if __name__ == "__main__":
    main()
