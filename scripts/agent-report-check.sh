#!/usr/bin/env bash
# Live Report Agent check (R01, R06, S08) with the real local model, real PDF export and
# the real n8n monthly workflow. Run scripts/init-n8n.sh once before (imports and publishes WF-03).
# Results: docs/evidence/m6/agent-report-check.json (+ the exported PDF and its extracted text).
SCRIPT_NAME=agent-report-check
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required (pinned Python 3.12 + jsonschema / pypdf for the checks)"
export DB_USER DB_PASSWORD DB_NAME N8N_SERVICE_SECRET
exec uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 --with pypdf==6.1.1 python scripts/agent_report_check.py "$@"
