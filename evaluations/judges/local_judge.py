"""Local LLM judge used by the benchmark and the evaluation.

The implementation lives in scripts/rag_benchmark.py (it is shared with `make benchmark`); this module is the
evaluation-side entry point. The judge is the local chat model (LOCAL_CHAT_MODEL, qwen3:4b) called through
Ollama from a locked-down helper container on ai_net (read-only root filesystem, all capabilities dropped, no
secrets or environment passed, removed after the run) with a JSON schema for the output:

    {"score": 0|1|2, "unsupported_claims": [string]}     2 supported / 1 partly / 0 unsupported

It grades faithfulness only. It never overrides a rule-based, security, database or numeric check: a case passes
only if all of its rule checks pass (run_evaluation.finish). Invalid output is retried once and then reported as
JUDGE_INVALID_OUTPUT (rag.judgeInvalid), never scored. No cloud judge is used (no cloud key, and confidential data
stays on the local model); the human review sheet (human_review.py) measures the judge's agreement.
"""
from __future__ import annotations

import pathlib
import sys

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parents[2] / "scripts"))
from rag_benchmark import (
    JUDGE_MODEL,
    JUDGE_PROMPT,
    judge,
    start_judge_helper,
    stop_judge_helper,
)

__all__ = ["JUDGE_MODEL", "JUDGE_PROMPT", "judge", "start_judge_helper", "stop_judge_helper"]
