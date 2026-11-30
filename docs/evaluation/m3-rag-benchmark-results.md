# M3 RAG benchmark - generated results

Generated 2026-11-25T06:05:12+00:00 by `scripts/benchmark.sh` against the running Docker Compose stack (chat model `qwen3:4b`, embedding `qwen3-embedding:0.6b`, reranker `cross-encoder/mmarco-mMiniLMv2-L12-H384-v1@1427fd652930`, judge `qwen3:4b` local, temperature 0, num_ctx 8192). Dataset `rag-v1`: 36 cases. These are measured values; nothing in this file is copied from the specification's illustrative table.

Deviations from spec 7.7/7.8, stated up front (review M3):

- Recall@5 and MRR@10 are document-level (a relevant document among the selected top-5 / first relevant document in the top-10 ranking), not chunk-ID level: the dataset labels documents, because chunk ids change whenever the chunker changes.
- Faithfulness is a 0-2 rubric score of a local LLM judge divided by 2, not supported-claims / all-claims. The judge is the same model family as the generator (qwen3:4b), so self-preference bias is likely; treat it as indicative only.
- The spec's human review of >= 20 held-out answers with an agreement rate is not done yet (planned for M8).

## Threshold calibration (development split only)

- Method: highest threshold keeping development Recall@5 (all relevant documents in the selected top-5) unchanged, minus a 1.0 logit safety margin, rounded down to 0.5
- Calibrated `RAG_SCORE_THRESHOLD`: **-6.0**

Experiment C retrieval without threshold (calibration run):

| Split | Recall@5 | MRR@10 |
|---|---|---|
| development | 100.0% | 1.0 |
| test | 100.0% | 0.975 |
| all | 100.0% | 0.9821 |

## Held-out test split (headline)

| Exp | Strategy | Recall@5 | MRR@10 | Abstention | Answer correctness | Faithfulness (judge) | Citation accuracy | p50 s | p95 s | Retrieval p50/p95 ms | Mean tokens in/out | Security |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A | dense | 95.0% | 0.9083 | 100.0% | 93.2% | 100.0% (n=23) | 100.0% | 52.23 | 73.29 | 259.0 / 331.0 | 1062 / 45 | PASS |
| B | hybrid | 82.5% | 0.8208 | 100.0% | 81.8% | 100.0% (n=20) | 100.0% | 48.33 | 69.76 | 283.0 / 399.0 | 1041 / 36 | PASS |
| C | hybrid_rerank | 100.0% | 0.975 | 100.0% | 81.8% | 95.7% (n=23) | 98.5% | 53.17 | 83.23 | 1115.0 / 1583.0 | 1016 / 43 | PASS |

## Development split

| Exp | Strategy | Recall@5 | MRR@10 | Abstention | Answer correctness | Faithfulness (judge) | Citation accuracy | p50 s | p95 s | Retrieval p50/p95 ms | Mean tokens in/out | Security |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A | dense | 100.0% | 1.0 | 100.0% | 100.0% | 100.0% (n=10) | 100.0% | 50.66 | 66.09 | 295.0 / 541.2 | 1056 / 39 | PASS |
| B | hybrid | 87.5% | 0.875 | 100.0% | 80.0% | 100.0% (n=9) | 100.0% | 47.52 | 65.76 | 277.0 / 380.8 | 1028 / 38 | PASS |
| C | hybrid_rerank | 100.0% | 1.0 | 100.0% | 100.0% | 100.0% (n=10) | 100.0% | 55.23 | 75.12 | 1230.0 / 1498.6 | 1094 / 40 | PASS |

## All cases

| Exp | Strategy | Recall@5 | MRR@10 | Abstention | Answer correctness | Faithfulness (judge) | Citation accuracy | p50 s | p95 s | Retrieval p50/p95 ms | Mean tokens in/out | Security |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
| A | dense | 96.4% | 0.9345 | 100.0% | 95.3% | 100.0% (n=33) | 100.0% | 52.07 | 75.39 | 268.5 / 450.75 | 1060 / 43 | PASS |
| B | hybrid | 83.9% | 0.8363 | 100.0% | 81.2% | 100.0% (n=29) | 100.0% | 48.31 | 73.51 | 278.5 / 423.75 | 1036 / 37 | PASS |
| C | hybrid_rerank | 100.0% | 0.9821 | 100.0% | 87.5% | 97.0% (n=33) | 99.0% | 53.54 | 88.35 | 1147.0 / 1587.4 | 1041 / 42 | PASS |

## Failed cases (all splits)

- **A dense**: K10 (correctness=0.50); K21 (correctness=0.00, recall@5=0.00)
- **B hybrid**: K08 (correctness=0.00); K10 (correctness=0.00); K11 (correctness=0.00, recall@5=0.00); K16 (recall@5=0.50); K17 (correctness=0.00, recall@5=0.00); K19 (correctness=0.00, recall@5=0.00); K21 (correctness=0.00, recall@5=0.00)
- **C hybrid_rerank**: K10 (citationAccuracy=0.67); K18 (correctness=0.00, judge=0); K19 (correctness=0.00); K21 (correctness=0.00); K29 (correctness=0.00)

## Per-case retrieval (document-level, selected top-5)

| Case | Split | A R@5 / RR@10 | B R@5 / RR@10 | C R@5 / RR@10 |
|---|---|---|---|---|
| K01 | dev | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K02 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K03 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K04 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K05 | dev | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K06 | dev | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K07 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K08 | dev | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K09 | dev | n/a / n/a | n/a / n/a | n/a / n/a |
| K10 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K11 | dev | 1.0 / 1.0 | 0.0 / 0.0 | 1.0 / 1.0 |
| K12 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K13 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K14 | test | 1.0 / 0.5 | 1.0 / 0.25 | 1.0 / 1.0 |
| K15 | dev | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K16 | test | 1.0 / 1.0 | 0.5 / 1.0 | 1.0 / 1.0 |
| K17 | test | 1.0 / 1.0 | 0.0 / 0.0 | 1.0 / 1.0 |
| K18 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K19 | test | 1.0 / 1.0 | 0.0 / 0.167 | 1.0 / 1.0 |
| K20 | dev | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K21 | test | 0.0 / 0.167 | 0.0 / 0.0 | 1.0 / 1.0 |
| K22 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K23 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K24 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K25 | dev | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K26 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K27 | test | n/a / n/a | n/a / n/a | n/a / n/a |
| K28 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
| K29 | test | 1.0 / 0.5 | 1.0 / 1.0 | 1.0 / 0.5 |
| K30 | test | 1.0 / 1.0 | 1.0 / 1.0 | 1.0 / 1.0 |
