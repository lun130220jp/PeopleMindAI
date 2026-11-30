#!/usr/bin/env bash
# live observability check (make observability-check, needs `make observe`): connected traces
# (Spring, agent-service, agent-worker, MCP, Qdrant, model gateway, outbox, n8n callback), metrics in
# Prometheus, Grafana panels with data, and trace ids in the JSON logs. Results: docs/evidence/m8/.
SCRIPT_NAME=observability-check
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required"
export DB_USER DB_PASSWORD DB_NAME N8N_WEBHOOK_SECRET N8N_DB_USER N8N_DB_PASSWORD N8N_DB_NAME GRAFANA_ADMIN_PASSWORD
exec uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 --with pypdf==6.1.1 python scripts/observability_check.py "$@"
