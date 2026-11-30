#!/usr/bin/env bash
# Live n8n notification-workflow check: real backend outbox dispatcher -> real n8n WF-01 /
# WF-02 -> real Notification API; n8n is stopped and started during the run. Results: docs/evidence/m7/.
SCRIPT_NAME=n8n-workflow-check
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required"
export DB_USER DB_PASSWORD DB_NAME N8N_WEBHOOK_SECRET N8N_DB_USER N8N_DB_PASSWORD N8N_DB_NAME
exec uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 --with pypdf==6.1.1 python scripts/n8n_workflow_check.py "$@"
