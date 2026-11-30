#!/usr/bin/env bash
# First-run setup: checks, secrets, build, start, models, n8n, seed, smoke test.
SCRIPT_NAME=bootstrap
source "$(dirname "$0")/lib.sh"

# 1. prerequisites
command -v docker >/dev/null || die "docker is required"
docker compose version >/dev/null 2>&1 || die "Docker Compose v2 is required"
command -v openssl >/dev/null || die "openssl is required (secret generation)"
command -v curl >/dev/null || die "curl is required"
free_gb="$(df -Pk . | awk 'NR==2 {printf "%d", $4/1024/1024}')"
(( free_gb >= 15 )) || warn "only ${free_gb} GB free disk; images + models need about 15 GB (reference: 30 GB available)"
if [[ -r /proc/meminfo ]]; then
  mem_gb="$(awk '/MemTotal/ {printf "%d", $2/1024/1024}' /proc/meminfo)"
  (( mem_gb >= 15 )) || warn "${mem_gb} GB RAM detected; the reference machine has 16 GB. Local LLM latency will be higher and the observability overlay may not fit."
fi

# 2. secrets (.env + RS256 key pair), never overwritten
bash scripts/generate-secrets.sh
load_env

# 3. build images
log "building images"
dc build

# 4-5. start databases first, then the stack (PostgreSQL init script creates the 3 databases and roles; the one-shot backend-migrate service runs Flyway before the backend starts)
log "starting infrastructure"
dc up -d postgres qdrant ollama
wait_healthy postgres 180; wait_healthy qdrant 180; wait_healthy ollama 300

# 6. models
bash scripts/init-models.sh

log "starting application services"
dc up -d
for s in backend n8n agent-service frontend; do wait_healthy "$s" 600; done

# 7. Qdrant collection is created by the backend at startup (from)
# 8. n8n owner, credentials, workflows
bash scripts/init-n8n.sh

# 9. synthetic data + knowledge index
if [[ -x scripts/seed-demo.sh ]]; then bash scripts/seed-demo.sh; else warn "seed-demo.sh not available yet (delivered in M1/M2)"; fi

# 10. smoke test
bash scripts/smoke-test.sh

# 11. access information
log "PeopleMind AI is running"
log "  Web UI:     http://localhost:${FRONTEND_PORT:-3000}"
log "  n8n editor: http://127.0.0.1:5678 (owner ${N8N_OWNER_EMAIL}; password in .env N8N_OWNER_PASSWORD)"
log "  Demo accounts: ./secrets/demo-credentials.txt (tenant,username,password; see README.md)"
