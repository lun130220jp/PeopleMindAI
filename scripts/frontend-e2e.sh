#!/usr/bin/env bash
# Browser E2E suite (Playwright, frontend/e2e) against the running Docker Compose stack: real Nginx + backend +
# agent worker + local model + n8n. Results: docs/evidence/m7/frontend-e2e.{json,log}. Usage: scripts/frontend-e2e.sh [args]
SCRIPT_NAME=frontend-e2e
source "$(dirname "$0")/lib.sh"
load_env
[[ -f secrets/demo-credentials.txt ]] || die "secrets/demo-credentials.txt missing - run scripts/generate-secrets.sh"
[[ -d frontend/node_modules/@playwright/test ]] || die "frontend dependencies missing - run npm ci in frontend/"
command -v node >/dev/null || die "node is required"
export DB_USER DB_PASSWORD DB_NAME
export E2E_JSON_REPORT="$ROOT/docs/evidence/m7/frontend-e2e.json"
# use a Chromium already in the Playwright cache when the exact revision of this Playwright release is missing
if [[ -z "${E2E_CHROMIUM_PATH:-}" ]]; then
  want="$(node -p "require('./frontend/node_modules/playwright-core/browsers.json').browsers.find(b => b.name === 'chromium-headless-shell').revision")"
  cache="${PLAYWRIGHT_BROWSERS_PATH:-$HOME/.cache/ms-playwright}"
  if [[ ! -d "$cache/chromium_headless_shell-$want" ]]; then
    found="$(ls -d "$cache"/chromium_headless_shell-*/chrome-headless-shell-linux64/chrome-headless-shell 2>/dev/null | tail -1 || true)"
    [[ -n "$found" ]] && export E2E_CHROMIUM_PATH="$found" && warn "using cached $found (wanted revision $want)"
  fi
fi
cd frontend
exec node node_modules/@playwright/test/cli.js test "$@"
