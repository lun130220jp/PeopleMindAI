#!/usr/bin/env bash
# non-model latency targets (AUD-F5): non-AI API p95, permission check p95, SSE first progress event,
# approval state update - measured through the public edge on the running stack (make up).
# Results: docs/audit/evidence/fixes/latency-benchmark.json. Passwords / tokens are never printed or written.
SCRIPT_NAME=latency-benchmark
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required"
export DB_USER DB_PASSWORD DB_NAME AGENT_DB_USER AGENT_DB_PASSWORD AGENT_DB_NAME N8N_WEBHOOK_SECRET \
  N8N_DB_USER N8N_DB_PASSWORD N8N_DB_NAME
exec uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 --with pypdf==6.1.1 python scripts/latency_benchmark.py "$@"
