#!/usr/bin/env bash
# Development helper: export .env plus host-reachable container addresses so the backend /
# agent can run on the host against compose services (compose publishes no host ports).
# Usage: source scripts/dev-host-env.sh
set -a
# shellcheck disable=SC1091
source "$(dirname "${BASH_SOURCE[0]}")/../.env"
set +a
# first address of the container (services may be attached to several networks)
_ip() { docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}} {{end}}' "peoplemind-$1-1" 2>/dev/null | awk '{print $1}'; }
export DB_HOST="$(_ip postgres)" QDRANT_HOST="$(_ip qdrant)" OLLAMA_BASE_URL="http://$(_ip ollama):11434"
export JWT_PRIVATE_KEY_PATH="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/secrets/jwt_private.pem"
export JWT_PUBLIC_KEY_PATH="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)/secrets/jwt_public.pem"
