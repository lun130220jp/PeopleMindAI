#!/usr/bin/env bash
# live agent check (make agent-check): HR agent end to end with the real local model, plus the MCP
# delegation-token exit criterion at protocol level. Slow on CPU-only hardware (~1-2 min per job).
# Results: docs/evidence/m4/agent-live-check.json. Passwords/tokens are never printed or written.
SCRIPT_NAME=agent-check
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required (pinned Python 3.12 + jsonschema for the contract checks)"
export DB_USER DB_PASSWORD DB_NAME
exec uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 python scripts/agent_live_check.py "$@"
