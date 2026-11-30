#!/usr/bin/env bash
# pod recovery check on the Kind demo (make k8s-recovery-check, ~15 min):
# K1 lease recovery after a container SIGKILL, K3 10x checkpoint resume across pod deletion / container SIGKILL.
# Results: docs/evidence/m9/k8s-recovery-check.json. Passwords / tokens are never printed or written.
SCRIPT_NAME=k8s-recovery-check
source "$(dirname "$0")/lib.sh"
source "$ROOT/scripts/k8s-tools.sh"
load_env
k8s_tools_install
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
command -v uv >/dev/null || die "uv is required"
export PM_RUNTIME=k8s PM_FRONT_URL="${PM_FRONT_URL:-http://127.0.0.1:3080}" PM_K8S_NAMESPACE="${PM_K8S_NAMESPACE:-peoplemind}"
export N8N_WEBHOOK_SECRET
exec uv run --no-project --python 3.12 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with rfc3339-validator==0.1.4 --with pypdf==6.1.1 python scripts/k8s_recovery_check.py "$@"
