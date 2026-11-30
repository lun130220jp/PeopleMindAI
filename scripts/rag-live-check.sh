#!/usr/bin/env bash
# live RAG check (make rag-check): K01-K10 and S01-S05 against the running stack with the
# real local models. Slow on CPU-only hardware (~1-3 min per answered question). Results: docs/evidence/m2/.
SCRIPT_NAME=rag-check
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required (pinned Python 3.12 + jsonschema for the SSE contract check)"
exec uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 python scripts/rag_live_check.py "$@"
