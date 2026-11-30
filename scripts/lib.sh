# Shared helpers for PeopleMind scripts (sourced, not executed).
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
log()  { printf '\033[1;34m[%s]\033[0m %s\n' "${SCRIPT_NAME:-peoplemind}" "$*"; }
warn() { printf '\033[1;33m[%s] WARN:\033[0m %s\n' "${SCRIPT_NAME:-peoplemind}" "$*" >&2; }
die()  { printf '\033[1;31m[%s] ERROR:\033[0m %s\n' "${SCRIPT_NAME:-peoplemind}" "$*" >&2; exit 1; }
load_env() { [[ -f .env ]] || die ".env not found - run 'make bootstrap' first"; set -a; . ./.env; set +a; }
dc() { docker compose "$@"; }
wait_healthy() { # wait_healthy <service> [timeout_seconds]
  local svc="$1" timeout="${2:-300}" waited=0 cid status
  while :; do
    cid="$(dc ps -q "$svc" 2>/dev/null || true)"
    status="$( [[ -n "$cid" ]] && docker inspect -f '{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$cid" 2>/dev/null || echo missing)"
    [[ "$status" == healthy ]] && return 0
    (( waited >= timeout )) && die "service '$svc' not healthy after ${timeout}s (status: $status)"
    sleep 5; waited=$((waited + 5))
  done
}
