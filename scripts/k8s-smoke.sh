#!/usr/bin/env bash
# Smoke test of the Kind demo (make k8s-demo / docs/deployment-guide.md): workload readiness, the public edge on
# 127.0.0.1:3080, demo login, and the NetworkPolicy boundaries (compose network isolation).
# Every NetworkPolicy assertion is a real TCP connect from inside a running pod; each "blocked" check has an
# "allowed" positive control from the same pod, so a broken probe cannot pass as "blocked".
# Writes docs/evidence/m9/k8s-smoke.json (no tokens / passwords). Exits non-zero if any check fails.
SCRIPT_NAME=k8s-smoke
source "$(dirname "$0")/lib.sh"
source "$ROOT/scripts/k8s-tools.sh"
k8s_tools_install
NS="${PM_K8S_NAMESPACE:-peoplemind}"
FRONT="${PM_FRONT_URL:-http://127.0.0.1:3080}"
OUT="${K8S_SMOKE_OUT:-docs/evidence/m9/k8s-smoke.json}"
mkdir -p "$(dirname "$OUT")"
results=()
fail=0
check() {
  local name="$1"; shift
  if "$@" >/dev/null 2>&1; then log "PASS $name"; results+=("PASS|$name"); else warn "FAIL $name"; results+=("FAIL|$name"); fail=1; fi
}
k() { kubectl -n "$NS" "$@"; }
expect_code() { local want="$1"; shift; [[ "$(curl -s -o /dev/null -w '%{http_code}' "$@")" == "$want" ]]; }
# py_connect <deployment> <container> <host> <port>: TCP connect (3 s) from a python container
py_connect() { k exec "deploy/$1" -c "$2" -- python -c "import socket; socket.create_connection(('$3', $4), timeout=3)"; }
nc_connect() { k exec "deploy/$1" -c "$2" -- nc -z -w 3 "$3" "$4"; }
not() { ! "$@"; }

# --- workloads ---
for d in backend agent-service agent-worker frontend n8n; do
  check "deployment $d available" k wait --for=condition=Available "deployment/$d" --timeout=10s
done
for s in postgres qdrant; do
  check "statefulset $s ready" bash -c "[[ \"\$(kubectl -n $NS get sts $s -o jsonpath='{.status.readyReplicas}')\" == 1 ]]"
done
for j in backend-migrate reranker-model-download; do
  check "job $j complete" k wait --for=condition=Complete "job/$j" --timeout=10s
done
check "no pod runs with a service-account token" bash -c \
  "[[ -z \"\$(kubectl -n $NS get pods -o jsonpath='{range .items[*]}{.spec.automountServiceAccountToken}{\"\\n\"}{end}' | grep -v '^false$')\" ]]"

# --- edge (nginx in the frontend pod) ---
check "frontend serves UI"                         expect_code 200 "$FRONT/"
check "frontend blocks /internal/mcp"              expect_code 404 -X POST "$FRONT/internal/mcp"
check "frontend blocks /actuator"                  expect_code 404 "$FRONT/actuator/health"
check "frontend: /api/%2e%2e/internal is blocked"  expect_code 404 --path-as-is "$FRONT/api/%2e%2e/internal/mcp"
check "frontend rejects encoded slash inside /api" expect_code 400 "$FRONT/api/v1/a%2Fb"
check "frontend proxies /api to backend (unauthenticated 401)" expect_code 401 "$FRONT/api/v1/anything"

# --- login through the edge ---
# python reads the password from ./secrets/demo-credentials.txt itself and the JSON body goes to curl on stdin;
# the token reaches curl through a config on stdin (-K -). Neither ever appears on a command line.
login_body() {
  python3 -c '
import csv, json, sys
t, u = sys.argv[1], sys.argv[2]
with open("secrets/demo-credentials.txt", newline="") as f:
    pw = next((r[2] for r in csv.reader(f) if len(r) >= 3 and r[0] == t and r[1] == u), "")
print(json.dumps({"tenantCode": t, "username": u, "password": pw}))' "$1" "$2"
}
login_token() {
  login_body "$1" "$2" | curl -s -H 'Content-Type: application/json' --data-binary @- "$FRONT/api/v1/auth/login" \
    | python3 -c 'import json,sys; print(json.load(sys.stdin).get("accessToken",""))' 2>/dev/null
}
# authed <curl args...>: curl with david's bearer token passed as a config file on stdin
authed() { curl -K - "$@" <<<"header = \"Authorization: Bearer $DAVID_TOKEN\""; }
DAVID_TOKEN="$(login_token apex david)"
check "demo login apex/david returns a token"      test -n "$DAVID_TOKEN"
me_ok() { [[ "$(authed -s -o /dev/null -w '%{http_code}' "$FRONT/api/v1/auth/me")" == 200 ]]; }
check "GET /auth/me with the token"                me_ok
has_kbs() { (( $(authed -s "$FRONT/api/v1/knowledge-bases" | python3 -c 'import json,sys; print(json.load(sys.stdin)["totalElements"])') > 0 )); }
check "employee lists authorized knowledge bases"  has_kbs
unset DAVID_TOKEN

# --- NetworkPolicies (compose: edge_net / app_net / data_net / ai_net / automation_net / agent_net) ---
OLLAMA_IP="$(kubectl -n "$NS" get endpointslice ollama-host -o jsonpath='{.endpoints[0].addresses[0]}')"
check "agent-worker -> backend:8080 allowed (control)"   py_connect agent-worker agent-worker backend 8080
check "agent-worker -> postgres:5432 allowed (checkpoints)" py_connect agent-worker agent-worker postgres 5432
# agent role vs the business database (REVOKE CONNECT, ADR-021 §6): same pod, same credentials; the control
# database must accept the login and the business database must refuse it with "permission denied"
# (a network error or any other failure does not count as "refused")
agent_db_login() {
  k exec -i deploy/agent-worker -c agent-worker -- python - "$1" <<'PY'
import os, sys
import psycopg
try:
    psycopg.connect(host=os.environ["DB_HOST"], port=os.environ.get("DB_PORT", "5432"), dbname=sys.argv[1],
                    user=os.environ["AGENT_DB_USER"], password=os.environ["AGENT_DB_PASSWORD"],
                    connect_timeout=5).close()
    print("connected")
except psycopg.OperationalError as e:
    print("denied" if "permission denied for database" in str(e) else "error " + type(e).__name__)
PY
}
agent_db_is() { [[ "$(agent_db_login "$1" 2>/dev/null)" == "$2" ]]; }
check "agent role -> agent database login allowed (control)" agent_db_is peoplemind_agent connected
check "agent role -> business database login refused"        agent_db_is peoplemind denied
check "agent-worker -> qdrant:6333 blocked"               not py_connect agent-worker agent-worker qdrant 6333
check "agent-worker -> ollama blocked"                    not py_connect agent-worker agent-worker "$OLLAMA_IP" 11434
check "agent-worker -> n8n:5678 blocked"                  not py_connect agent-worker agent-worker n8n 5678
check "agent-worker -> internet 1.1.1.1:443 blocked"      not py_connect agent-worker agent-worker 1.1.1.1 443
check "agent-service -> postgres:5432 allowed (control)"  py_connect agent-service agent-service postgres 5432
check "agent-service -> qdrant:6333 blocked"              not py_connect agent-service agent-service qdrant 6333
check "agent-service -> ollama blocked"                   not py_connect agent-service agent-service "$OLLAMA_IP" 11434
check "frontend -> backend:8080 allowed (control)"        nc_connect frontend frontend backend 8080
check "frontend -> postgres:5432 blocked"                 not nc_connect frontend frontend postgres 5432
check "frontend -> qdrant:6333 blocked"                   not nc_connect frontend frontend qdrant 6333
check "frontend -> agent-service:8000 blocked"            not nc_connect frontend frontend agent-service 8000
check "n8n -> backend:8080 allowed (control)"             nc_connect n8n n8n backend 8080
check "n8n -> qdrant:6333 blocked"                        not nc_connect n8n n8n qdrant 6333
check "n8n -> agent-service:8000 blocked"                 not nc_connect n8n n8n agent-service 8000
check "backend -> ollama allowed (control)"               k exec deploy/backend -c backend -- wget -q -T 5 -O /dev/null "http://ollama:11434/api/version"
check "backend -> qdrant allowed (control)"               k exec deploy/backend -c backend -- wget -q -T 5 -O /dev/null "http://qdrant:6333/readyz"

printf '%s\n' "${results[@]}" | python3 -c '
import datetime, json, sys
rows = [line.rstrip("\n").split("|", 1) for line in sys.stdin if line.strip()]
checks = {name: status == "PASS" for status, name in rows}
print(json.dumps({"at": datetime.datetime.now(datetime.UTC).isoformat(timespec="seconds"), "runtime": "kind",
                  "passed": all(checks.values()), "passedChecks": sum(checks.values()), "totalChecks": len(checks),
                  "checks": checks}, indent=2))' > "$OUT"
log "$(grep -c PASS <<<"$(printf '%s\n' "${results[@]}")")/${#results[@]} checks passed -> $OUT"
exit "$fail"
