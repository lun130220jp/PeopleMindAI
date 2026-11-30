#!/usr/bin/env bash
# evaluation (make evaluate): the 100-case set against the running stack with the real
# local models, then docs/evaluation-report.md. Recreates the backend with the evaluation API for the run and
# restores it from .env at the end. 2-4 h on CPU. Passwords / tokens are never printed or written.
# Usage: scripts/evaluation.sh [--split development|heldout|all] [--only K01,H02] [--skip-judge] [--resume]
# [--out docs/evidence/m8/other-results.json]
SCRIPT_NAME=evaluation
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required"
export DB_USER DB_PASSWORD DB_NAME AGENT_DB_USER AGENT_DB_PASSWORD AGENT_DB_NAME N8N_WEBHOOK_SECRET \
  N8N_DB_USER N8N_DB_PASSWORD N8N_DB_NAME
# keep the observability overlay when the stack runs with it (`make observe`), so recreated services keep tracing
if [[ -n "$(docker compose -f compose.yaml -f compose.observability.yaml ps -q jaeger 2>/dev/null)" ]]; then
  export COMPOSE_FILE=compose.yaml:compose.observability.yaml
fi
PY=(uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0
    --with rfc3339-validator==0.1.4 --with pypdf==6.1.1 python)
"${PY[@]}" evaluations/runners/run_evaluation.py "$@" || exit $?
# the report is generated from the default results file only (a --out run, e.g. make security-check, keeps it)
[[ " $* " == *" --out "* ]] || exec "${PY[@]}" evaluations/runners/write_report.py
