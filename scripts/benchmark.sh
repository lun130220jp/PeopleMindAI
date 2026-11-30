#!/usr/bin/env bash
# RAG A/B/C benchmark (make benchmark): calibrates the reranker threshold on the development split,
# then runs dense / hybrid / hybrid_rerank on the same dataset, prompt and model against the running stack with
# the real local models. The backend is recreated per strategy (RAG_STRATEGY, EVALUATION_API_ENABLED=true) and
# restored from .env at the end. n8n is paused during the run to leave RAM for the models (restarted on exit).
# CPU-only hardware: roughly 1.5-3 hours for the full run. Results: docs/evaluation/m3-rag-benchmark*.{json,md}.
SCRIPT_NAME=benchmark
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required (pinned Python 3.12 + jsonschema for the SSE contract check)"
docker compose stop n8n >/dev/null 2>&1 || true
# also removes the judge helper container if the run is interrupted (SIGINT / SIGTERM / SIGHUP; recheck N6)
trap 'docker rm -f peoplemind-benchmark-judge >/dev/null 2>&1; docker compose start n8n >/dev/null 2>&1 || true' EXIT
trap 'exit 130' INT TERM HUP
uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 python scripts/rag_benchmark.py "$@"
