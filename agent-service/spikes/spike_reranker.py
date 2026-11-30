"""M0 spike: pre-trained multilingual cross-encoder on CPU (no training). Prints real scores/latency."""

import os
import time

from sentence_transformers import CrossEncoder

MODEL = os.environ.get("RERANKER_MODEL", "cross-encoder/mmarco-mMiniLMv2-L12-H384-v1")
query = "年假可以遞延到下一年嗎?"
candidates = [
    "Apex 員工未使用的年假最多可遞延 5 天至下一年度,並須於 3 月 31 日前使用。",
    "公司停車場開放時間為上午七時至晚上十時。",
    "Annual leave carry-over: up to 5 unused days may be carried into the next year.",
    "報銷申請須於費用發生後 30 天內提交。",
]
t0 = time.perf_counter()
model = CrossEncoder(MODEL, device="cpu", max_length=512, revision=os.environ.get("RERANKER_REVISION"))
load_s = time.perf_counter() - t0
t1 = time.perf_counter()
scores = model.predict([(query, c) for c in candidates], batch_size=8)
infer_ms = (time.perf_counter() - t1) * 1000
order = sorted(range(len(candidates)), key=lambda i: -scores[i])
print(f"model={MODEL} load_s={load_s:.1f} infer_ms_4_pairs={infer_ms:.0f}")
for i in order:
    print(f"  score={scores[i]:+.3f}  {candidates[i][:60]}")
relevant = {0, 2}
assert set(order[:2]) == relevant, "relevant passages must rank in top 2"
print("PASS: relevant zh/en passages ranked above irrelevant ones")
