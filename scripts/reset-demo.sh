#!/usr/bin/env bash
# Destroys ALL PeopleMind data volumes (database, vectors, documents, n8n, models stay unless --all).
# Requires explicit confirmation (make demo-reset).
SCRIPT_NAME=reset-demo
source "$(dirname "$0")/lib.sh"
read -r -p "This deletes all PeopleMind business data, vectors, documents and n8n data. Type 'reset' to continue: " answer
[[ "$answer" == "reset" ]] || die "aborted"
dc down
for v in postgres_data qdrant_data document_storage n8n_data; do docker volume rm -f "peoplemind_${v}" >/dev/null && log "removed volume $v"; done
[[ "${1:-}" == "--all" ]] && for v in ollama_models reranker_models; do docker volume rm -f "peoplemind_${v}" >/dev/null && log "removed volume $v"; done
log "done - run 'make bootstrap' to recreate the demo"
