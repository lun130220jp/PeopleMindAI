#!/usr/bin/env bash
# privacy review (make privacy-check, run after `make evaluate` on the observability stack): scans
# logs, Jaeger traces, Prometheus labels, n8n executions, operational DB tables and agent checkpoints for
# canaries, tokens, secrets, passwords, prompt text and PII. Matched values are never printed.
# Results: docs/evidence/m8/privacy-check.json.
SCRIPT_NAME=privacy-check
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required"
exec uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 python scripts/privacy_check.py "$@"
