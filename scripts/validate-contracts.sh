#!/usr/bin/env bash
# Validates contracts/ (OpenAPI, JSON Schemas, MCP tool contract) with pinned tool versions.
set -euo pipefail
cd "$(dirname "$0")/../contracts"
# the backend serves / validates against a byte copy of every contract (audit review AR-1): it must not drift
for f in *.yaml *.json; do
  if ! cmp -s "$f" "../backend/src/main/resources/contracts/$f"; then
    echo "contract copy out of sync: backend/src/main/resources/contracts/$f differs from contracts/$f" >&2
    exit 1
  fi
done
uv run --no-project --python 3.12 \
  --with openapi-spec-validator==0.9.0 --with jsonschema==4.26.0 --with referencing==0.37.0 \
  --with pyyaml==6.0.4 --with rfc3339-validator==0.1.4 \
  python tests/validate_contracts.py
