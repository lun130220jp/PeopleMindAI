#!/usr/bin/env bash
# make k8s-demo: the full PeopleMind stack on a local Kind cluster.
#   1. prerequisites, secrets (.env + RS256 keys, never overwritten), images (docker compose build)
#   2. Kind cluster "peoplemind" (pinned node image), local images loaded into the node
#   3. Ollama as a container on the "kind" Docker network, outside the cluster (CPU-heavy, shares the compose
#      model volume so the ~3 GB models are downloaded once); a selector-less Service + EndpointSlice points to it
#   4. per-component Secrets, two-phase apply (data + jobs, then the applications), rollout waits
#   5. n8n owner / credentials / workflows, demo data check, Kind smoke test (incl. NetworkPolicy checks)
# Re-runnable: every step is idempotent. Do not run it while the full Compose stack is running (
# the reference machine cannot hold both) - stop that first with `make down`.
# Options (environment): K8S_SKIP_BUILD=1 (images already built), K8S_SKIP_SMOKE=1
SCRIPT_NAME=k8s-demo
source "$(dirname "$0")/lib.sh"
source "$ROOT/scripts/k8s-tools.sh"

CLUSTER=peoplemind
NS=peoplemind
NODE="$CLUSTER-control-plane"
OLLAMA_CTR=peoplemind-k8s-ollama
OVERLAY=infrastructure/kubernetes/overlays/local
RENDERED="$OVERLAY/.generated/peoplemind.yaml"
LOCAL_IMAGES=(peoplemind/backend:0.1.0 peoplemind/agent-service:0.1.0 peoplemind/frontend:0.1.0)
PUBLIC_IMAGES=(postgres:17.12-alpine qdrant/qdrant:v1.20.2 n8nio/n8n:2.49.5)

# 1. prerequisites
for c in docker openssl curl python3; do command -v "$c" >/dev/null || die "$c is required"; done
docker compose version >/dev/null 2>&1 || die "Docker Compose v2 is required (image builds)"
if [[ -n "$(docker compose ps -q 2>/dev/null)" && "${K8S_ALLOW_WITH_COMPOSE:-0}" != 1 ]]; then
  die "the Docker Compose stack is running - stop it first ('make down'); Compose and Kind together do not fit the reference machine"
fi
k8s_tools_install
bash scripts/generate-secrets.sh
load_env

if [[ "${K8S_SKIP_BUILD:-0}" != 1 ]]; then
  log "building images"
  dc build backend agent-service frontend ollama
fi
for img in "${LOCAL_IMAGES[@]}" peoplemind/ollama-cpu:0.40.17; do
  docker image inspect "$img" >/dev/null 2>&1 || die "image $img missing (run without K8S_SKIP_BUILD)"
done

# 2. cluster
if ! kind get clusters 2>/dev/null | grep -qx "$CLUSTER"; then
  log "creating Kind cluster $CLUSTER"
  kind create cluster --config "$OVERLAY/kind-config.yaml" --wait 180s
fi
kubectl config use-context "kind-$CLUSTER" >/dev/null
for img in "${LOCAL_IMAGES[@]}"; do
  log "loading $img into the Kind node"
  kind load docker-image --name "$CLUSTER" "$img"
done
for img in "${PUBLIC_IMAGES[@]}"; do   # saves a second download when compose already pulled them
  if docker image inspect "$img" >/dev/null 2>&1; then kind load docker-image --name "$CLUSTER" "$img"; fi
done

# 3. Ollama outside the cluster (same settings as the compose service)
if ! docker container inspect "$OLLAMA_CTR" >/dev/null 2>&1; then
  log "starting $OLLAMA_CTR on the kind network"
  docker run -d --name "$OLLAMA_CTR" --network kind --restart unless-stopped \
    --security-opt no-new-privileges:true --memory 5g \
    -e OLLAMA_MAX_LOADED_MODELS=2 -e OLLAMA_NUM_PARALLEL=1 -e OLLAMA_KEEP_ALIVE=30m -e LLAMA_ARG_CACHE_RAM=0 \
    -v "${COMPOSE_PROJECT_NAME:-peoplemind}_ollama_models:/home/ollama/.ollama/models" \
    peoplemind/ollama-cpu:0.40.17 >/dev/null
else
  docker start "$OLLAMA_CTR" >/dev/null
fi
for _ in $(seq 1 60); do docker exec "$OLLAMA_CTR" ollama list >/dev/null 2>&1 && break; sleep 3; done
docker exec "$OLLAMA_CTR" ollama list >/dev/null 2>&1 || die "$OLLAMA_CTR did not become ready"
declare -A EXPECTED_ID=( ["qwen3:4b"]="359d7dd4bcda" ["qwen3-embedding:0.6b"]="ac6da0dfba84" )   # init-models.sh
for model in "$LOCAL_CHAT_MODEL" "$LOCAL_EMBEDDING_MODEL"; do
  if ! docker exec "$OLLAMA_CTR" ollama list | awk 'NR>1 {print $1}' | grep -qx "$model"; then
    log "pulling ollama model $model (this can take several minutes)"
    docker exec "$OLLAMA_CTR" ollama pull "$model" >/dev/null
  fi
  actual="$(docker exec "$OLLAMA_CTR" ollama list | awk -v m="$model" 'NR>1 && $1==m {print $2}')"
  [[ -z "${EXPECTED_ID[$model]:-}" || "$actual" == "${EXPECTED_ID[$model]}" ]] \
    || warn "model $model has id $actual, verified id is ${EXPECTED_ID[$model]} - results may differ from the recorded evaluation"
  log "model $model id $actual"
done
OLLAMA_IP="$(docker container inspect -f '{{with index .NetworkSettings.Networks "kind"}}{{.IPAddress}}{{end}}' "$OLLAMA_CTR")"
[[ -n "$OLLAMA_IP" ]] || die "cannot determine the IP of $OLLAMA_CTR on the kind network"
log "ollama reachable for the cluster at $OLLAMA_IP:11434"

# 4. manifests, secrets, apply
bash scripts/k8s-render.sh --ollama-ip "$OLLAMA_IP"
kubectl apply --server-side --force-conflicts --field-manager=peoplemind-k8s-demo -f "$RENDERED" -l peoplemind.ai/phase=namespace >/dev/null   # the Namespace first
kubectl get namespace "$NS" >/dev/null || die "namespace $NS was not created"
bash scripts/k8s-secrets.sh
# Jobs are immutable; both are idempotent (Flyway / model marker), so a re-run replaces them
kubectl -n "$NS" delete job backend-migrate reranker-model-download --ignore-not-found --wait=true >/dev/null
log "phase 1: databases, configuration, network policies, n8n, one-shot jobs"
kubectl apply --server-side --force-conflicts --field-manager=peoplemind-k8s-demo -f "$RENDERED" -l peoplemind.ai/phase=data
kubectl -n "$NS" rollout status statefulset/postgres --timeout=300s
kubectl -n "$NS" rollout status statefulset/qdrant --timeout=300s
kubectl -n "$NS" wait --for=condition=Complete job/backend-migrate --timeout=600s
kubectl -n "$NS" wait --for=condition=Complete job/reranker-model-download --timeout=1200s
log "phase 2: applications"
kubectl apply --server-side --force-conflicts --field-manager=peoplemind-k8s-demo -f "$RENDERED"
for d in backend agent-service agent-worker n8n frontend; do
  kubectl -n "$NS" rollout status "deployment/$d" --timeout=900s
done

# 5. n8n, demo data, smoke
PM_RUNTIME=k8s PM_K8S_NAMESPACE="$NS" bash scripts/init-n8n.sh
PM_FRONT_URL=http://127.0.0.1:3080 bash scripts/seed-demo.sh
if [[ "${K8S_SKIP_SMOKE:-0}" != 1 ]]; then
  PM_FRONT_URL=http://127.0.0.1:3080 PM_K8S_NAMESPACE="$NS" bash scripts/k8s-smoke.sh
fi
log "PeopleMind AI is running on Kind"
log "  Web UI:        http://localhost:3080"
log "  Demo accounts: ./secrets/demo-credentials.txt"
log "  Status:        .tools/bin/kubectl -n $NS get pods"
log "  Remove:        .tools/bin/kind delete cluster --name $CLUSTER && docker rm -f $OLLAMA_CTR"
