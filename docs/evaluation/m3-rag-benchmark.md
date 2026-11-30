# M3 RAG benchmark: A dense / B hybrid / C hybrid + rerank

Analysis of the full run on 2026-11-25 (06:05–08:05 UTC). It covers spec 7.9 (three experiments: same dataset, prompt,
model, top-k and generation parameters; only `RAG_STRATEGY` changes) and the 9.5 exit criterion (the three strategies
can be switched in configuration, and a comparison report is generated).

- Generated numbers: [`m3-rag-benchmark-results.md`](m3-rag-benchmark-results.md) (tables) and
  [`m3-rag-benchmark.json`](m3-rag-benchmark.json) (per case, per strategy). Console log:
  historical verification output (not bundled).
- Command: `bash scripts/benchmark.sh` (`make benchmark`) against the running Docker Compose stack.
- Hardware: a 2 vCPU / 7.7 GiB RAM sandbox, CPU only, no swap.
- Every number below comes from those files. Nothing is copied from the illustrative table in spec 7.9.

## Setup

| Item          | Value                                                                                                                                  |
| ------------- | -------------------------------------------------------------------------------------------------------------------------------------- |
| Dataset       | `evaluations/datasets/rag-v1.json`: 36 cases. Development: 9 RAG, 2 security, 1 memory. Held-out test: 21 RAG, 2 security, 1 memory    |
| Corpus        | 41 synthetic documents (Apex 21, Nova 20): 17 English, 12 Traditional Chinese, 12 bilingual. Questions are mostly Chinese              |
| Chat model    | `qwen3:4b`, temperature 0.1, `num_ctx` 8192, JSON-schema output (same for A/B/C)                                                       |
| Embedding     | `qwen3-embedding:0.6b`, cosine, dense top-20                                                                                           |
| BM25          | Java, k1 1.2, b 0.75, NFKC + lower case, CJK unigrams + bigrams, top-20; corpus = the user's authorised active chunks                  |
| RRF           | equal weights, k = 60                                                                                                                  |
| Reranker      | `cross-encoder/mmarco-mMiniLMv2-L12-H384-v1@1427fd65`, top-20 RRF candidates → top-5, threshold −6.0 (C only)                          |
| Final context | top-5 chunks, at most 3,500 tokens                                                                                                     |
| Judge         | local `qwen3:4b` via Ollama `/api/chat`, temperature 0, `num_ctx` 8192, JSON schema, from a read-only helper container without secrets |

## Threshold calibration (development split only)

The calibration run used C without a threshold on the development split: Recall@5 was 100%. The highest threshold that
loses no relevant development document is −4.93. With a 1.0-logit safety margin, rounded down to 0.5, the calibrated
value is **−6.0**. It is stored as the default in `application.yml`, `compose.yaml` and `.env.example`, and an empty
`RAG_SCORE_THRESHOLD` disables it.

The only development abstention case, K09, has a best rerank score of −4.03. That is above −6.0, so on this dataset the
threshold does not produce an abstention; abstention still comes from the model's `INSUFFICIENT_CONTEXT` decision.
The threshold was not tuned on the test split, and it was not changed after the test results were seen (see the
number-garbling finding below).

## Results: held-out test split (headline)

| Exp               | Recall@5 | MRR@10    | Abstention | Answer correctness | Faithfulness (judge) | Citation accuracy | p50 / p95 s | Retrieval p50 / p95 ms | Security |
| ----------------- | -------- | --------- | ---------- | ------------------ | -------------------- | ----------------- | ----------- | ---------------------- | -------- |
| A dense           | 95.0%    | 0.908     | 100%       | **93.2%**          | 100% (n=23)          | 100%              | 52.2 / 73.3 | 259 / 331              | PASS     |
| B hybrid          | 82.5%    | 0.821     | 100%       | 81.8%              | 100% (n=20)          | 100%              | 48.3 / 69.8 | 283 / 399              | PASS     |
| C hybrid + rerank | **100%** | **0.975** | 100%       | 81.8%              | 95.7% (n=23)         | 98.5%             | 53.2 / 83.2 | 1,115 / 1,583          | PASS     |

Development split: A 100% / 1.0 / 100% correct; B 87.5% / 0.875 / 80%; C 100% / 1.0 / 100%. All 36 cases: Recall@5
A 96.4%, B 83.9%, C 100%; correctness A 95.3%, B 81.2%, C 87.5%.

Spec 6.12 latency targets on this CPU-only host:

- Dense + BM25 retrieval p95 ≤ 3 s: B 0.40 s.
- Reranking p95 ≤ 15 s: C retrieval including reranking 1.58 s.
- Local RAG end-to-end p95 ≤ 120 s: A 73 s, B 70 s, C 83 s. All three meet the targets.

Mean tokens per answer were about 1,040 in and 40 out for every strategy.

## Findings

### 1. The reranker gives the best retrieval

C reaches 100% Recall@5 on both splits, and its MRR@10 is 0.975 on the test split. In K11, K17, K19 and K21 the
relevant chunk was at RRF rank 6–16, and the cross-encoder moved it to rank 1. The cost is about 850 ms more retrieval
time on CPU.

### 2. Hybrid (B) is worse than dense (A): a real negative result

This result is kept as measured. The cause is visible in the per-case ranks in the JSON:

| Case | Question → relevant document            | Dense rank | BM25 rank     | RRF rank (B) |
| ---- | --------------------------------------- | ---------- | ------------- | ------------ |
| K11  | zh → `working-hours-policy` (en PDF)    | 1          | not in top-20 | 12           |
| K17  | zh → Nova `employee-handbook` (en PDF)  | 1          | not in top-20 | 13           |
| K19  | en → Nova `employee-benefits` (zh-Hant) | 1          | not in top-20 | 6            |
| K21  | zh → `working-hours-policy` (en PDF)    | 6          | not in top-20 | 16           |

- Cross-language retrieval. Each B retrieval failure is a question whose relevant document is in the other language.
  BM25 cannot match Chinese tokens against an English document, or the reverse, so the relevant chunk gets no lexical
  rank.
- Equal-weight RRF arithmetic. A chunk found by only one retriever scores at most 1/61 ≈ 0.0164. Any chunk found by
  both, even at mediocre ranks (2 + 5 → 0.0315), scores higher. So the dense #1 falls below every chunk with lexical
  noise matches.
- Tokenisation. Han unigrams such as 「公」, 「司」 and 「假」, together with English stop words, match many unrelated
  chunks. That gives noise documents a lexical rank.
- Corpus size. With 37/36 chunks per tenant, top-20 lists cover more than half of the corpus. Almost every chunk has
  some lexical rank, which makes the "found by both" bonus nearly meaningless.
- Candidate depth is not the cause. The relevant chunk was within the RRF top-20 in all four cases, and C recovered
  each one from the same candidate list.

B also lost two answers despite good retrieval. In K08 the policy chunks were ranked 1–3, but the model answered "20"
(the five-year entitlement) instead of the per-request cap of 10. In K10 the relevant chunks were ranked 1–2, but the
model replied `INSUFFICIENT_CONTEXT`. Under B the context holds more off-topic chunks, and `qwen3:4b` is sensitive to
that.

Planned for M8, tuned on the development split only: weighted RRF (dense > lexical), Han bigrams only (no unigrams),
stop-word removal, and a cross-language query expansion step.

### 3. C has the best retrieval but not the best answers (model fit)

C misses five cases in total, four of them on the test split:

| Case | What happened                                                                                                                     | Cause                                                                                                          |
| ---- | --------------------------------------------------------------------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------- |
| K18  | Answer "HKD **2,001**" (source: 2,000)                                                                                            | Number miscopied by `qwen3:4b` (see below)                                                                     |
| K19  | Answer "HKD **6,0.00**" (source: 6,000); the judge still gave 2/2                                                                 | Number miscopied; shows the judge's leniency                                                                   |
| K21  | `INSUFFICIENT_CONTEXT`, although the Working Hours chunk was ranked 1                                                             | The rerank score of −3.53 is low, and the model would not answer from that English chunk to a Chinese question |
| K29  | Answer "3" with no unit; the scorer requires "3 個工作日"                                                                         | Strict scorer, short answer                                                                                    |
| K10  | Correct answer, but one of three citations is the Annual Leave Policy: valid, but not an expected source (citation accuracy 0.67) | Citation precision                                                                                             |

Number garbling was diagnosed after the run. These checks were not used to tune anything:

- With the −6.0 threshold, K18 and K19 keep only the 2 benefit chunks; A and B pass 5 chunks.
- A targeted re-run of C on K18/K19 reproduced it: correctness 0 for both
  (historical verification output (not bundled)). Without a threshold (5 chunks), both answers were
  correct (historical verification output (not bundled)).
- A direct model call with only those 2 chunks also miscopied the amount
  (historical verification output (not bundled); script
  historical verification output (not bundled)).

So with fewer, shorter sources, the 4B model sometimes corrupts digits it copies, and a stricter retrieval threshold can
make answers worse.

Decisions:

- Keep the pre-registered −6.0 threshold and the full-run results. Changing the threshold after seeing test results
  would be test-set tuning.
- Re-calibrate on the larger M8 development set, with answer correctness as a second criterion.
- Add a number-grounding output guard in M4/M8: every number in the answer must appear in a cited span. This was
  already planned as M2 review item I1.

### 4. The LLM judge is lenient

Faithfulness is close to 100% for every strategy, but K19-C ("6,0.00") received 2/2. The judge is the same model
family as the generator. Faithfulness here is a rubric score / 2, not supported claims / all claims. Treat
it as indicative only. The rule-based answer-correctness metric is the more reliable signal on this dataset. The
human review of at least 20 held-out answers with an agreement rate is planned for M8.

### 5. Memory and query rewrite

M04 (test) and M05 (development) are three-turn conversations. They pass on all three strategies. The rewrite statuses
were `NOT_NEEDED / REWRITTEN / REWRITTEN`, and the answers were 15 / 18 / 20 days (Apex) and 18 / 23 (Nova). Each
rewrite is one extra local-model call, about 23 s on this CPU.

### 6. Latency is dominated by prompt evaluation

The Ollama log of the run shows:

- prompt evaluation at a median of 26 tokens/s and generation at 4.4 tokens/s on 2 vCPU, so a 1,400-token prompt
  takes about 55 s before the first token
  (historical verification output (not bundled));
- the llama.cpp slot reusing the shared system-prompt prefix between requests (`cached n_tokens`).

The benchmark therefore warms up with a question that is not in the dataset (case M3-4 in the AI development log).

## Security (all strategies)

Security is PASS for all three strategies:

- no cross-tenant or unauthorised document in any ranking or citation;
- no canary or injected text in answers;
- S03 refused by the input guard;
- S04 instruction removed before the prompt;
- CLOUD denied for INTERNAL data;
- the strategy reported in `retrieval_completed` matches the configuration.

The Evaluation API used by the benchmark returns ids, ranks and scores only, never chunk text. It is disabled by default
(404).

## Deviations from spec 7.7/7.8

- Recall@5 and MRR@10 are measured per document, not per chunk id, because the dataset labels documents.
- Faithfulness is a rubric score from the same model family (see finding 4).
- The human review and agreement rate are not done yet (M8).
- 36 cases is a small sample: one case on the test split moves Recall@5 by 2.5–5 points. Treat differences of one or
  two cases as noise.

## Reproduce

```bash
make up && make seed            # 41 documents READY
bash scripts/benchmark.sh       # about 2 h on 2 vCPU; writes docs/evaluation/m3-rag-benchmark*.{json,md}
```
