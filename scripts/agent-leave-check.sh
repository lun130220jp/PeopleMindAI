#!/usr/bin/env bash
# Live HR leave-agent check (H02, H08) with the real local model; restarts agent-worker
# twice while jobs wait for a human. Results: docs/evidence/m5/agent-leave-check.json.
SCRIPT_NAME=agent-leave-check
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required (pinned Python 3.12 + jsonschema for the contract checks)"
export DB_USER DB_PASSWORD DB_NAME AGENT_DB_USER AGENT_DB_PASSWORD AGENT_DB_NAME
exec uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 python scripts/agent_leave_check.py "$@"
