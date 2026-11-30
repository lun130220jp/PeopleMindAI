#!/usr/bin/env bash
# Downloads the local models: Ollama chat + embedding models into the
# ollama_models volume, and the CPU reranker into the reranker_models volume.
SCRIPT_NAME=init-models
source "$(dirname "$0")/lib.sh"
load_env

wait_healthy ollama 300
# Ollama model IDs verified in (docs/dependency-versions.md). Tags in the Ollama library can be re-pointed,
# so a different ID is reported loudly: re-run the evaluation before accepting a changed model.
declare -A EXPECTED_ID=( ["qwen3:4b"]="359d7dd4bcda" ["qwen3-embedding:0.6b"]="ac6da0dfba84" )
for model in "$LOCAL_CHAT_MODEL" "$LOCAL_EMBEDDING_MODEL"; do
  if dc exec -T ollama ollama list | awk 'NR>1 {print $1}' | grep -qx "$model"; then
    log "ollama model $model already present"
  else
    log "pulling ollama model $model (this can take several minutes)"
    dc exec -T ollama ollama pull "$model"
  fi
  actual="$(dc exec -T ollama ollama list | awk -v m="$model" 'NR>1 && $1==m {print $2}')"
  if [[ -n "${EXPECTED_ID[$model]:-}" && "$actual" != "${EXPECTED_ID[$model]}" ]]; then
    warn "model $model has id $actual, verified id is ${EXPECTED_ID[$model]} - results may differ from the recorded evaluation"
  else
    log "model $model id ${actual}"
  fi
done

if [[ "${RERANKER_ENABLED:-true}" == "true" ]]; then
  log "ensuring reranker model $RERANKER_MODEL in volume reranker_models"
  # Optional extra CA certificates (corporate proxy) are mounted read-only for the download only.
  # agent-service has no internet route (internal networks only), so the one-time download runs in a
  # throw-away container of the same image on the default bridge network, writing into the shared volume.
  dc create --no-recreate agent-service >/dev/null   # makes sure the reranker_models volume exists
  docker run --rm -i \
    -e HF_HUB_OFFLINE=0 -e HF_HOME=/models/hf -e RERANKER_MODEL="$RERANKER_MODEL" -e RERANKER_REVISION="${RERANKER_REVISION:-}" \
    -v "${COMPOSE_PROJECT_NAME:-peoplemind}_reranker_models:/models" \
    -v "$ROOT/infrastructure/certs:/extra-certs:ro" \
    --entrypoint sh peoplemind/agent-service:0.1.0 -c '
      set -e
      if ls /extra-certs/*.crt >/dev/null 2>&1; then
        cat /etc/ssl/certs/ca-certificates.crt /extra-certs/*.crt > /tmp/ca.pem
        export SSL_CERT_FILE=/tmp/ca.pem REQUESTS_CA_BUNDLE=/tmp/ca.pem
      fi
      python -c "import os; from sentence_transformers import CrossEncoder; m=CrossEncoder(os.environ[\"RERANKER_MODEL\"], device=\"cpu\", revision=os.environ.get(\"RERANKER_REVISION\") or None); print(\"reranker ready:\", m.predict([(\"leave\", \"annual leave policy\")]).shape)"
    '
fi
log "models ready"
