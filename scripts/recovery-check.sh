#!/usr/bin/env bash
# live recovery check (make recovery-check, needs `make observe` for the Prometheus assertions):
# R1 lease recovery after SIGKILL, R2 outbox retry after an n8n outage, R3 10x checkpoint resume (M03).
# Results: docs/evidence/m8/recovery-check.json. Passwords / tokens are never printed or written.
SCRIPT_NAME=recovery-check
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required"
export DB_USER DB_PASSWORD DB_NAME AGENT_DB_USER AGENT_DB_PASSWORD AGENT_DB_NAME N8N_WEBHOOK_SECRET \
  N8N_DB_USER N8N_DB_PASSWORD N8N_DB_NAME
exec uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 --with pypdf==6.1.1 python scripts/recovery_check.py "$@"
