#!/usr/bin/env bash
# Live crash -> lease recovery -> checkpoint resume check. Kills agent-worker with SIGKILL mid-run;
# takes ~4 min (180 s lease + recovery sweep + one model call). Results: docs/evidence/m4/agent-resume-check.json.
SCRIPT_NAME=agent-resume-check
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required (pinned Python 3.12 + jsonschema for the contract checks)"
export DB_USER DB_PASSWORD DB_NAME AGENT_DB_USER AGENT_DB_PASSWORD AGENT_DB_NAME
exec uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 python scripts/agent_resume_check.py "$@"
