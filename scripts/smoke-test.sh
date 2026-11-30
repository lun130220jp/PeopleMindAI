#!/usr/bin/env bash
# Quick check of all core services and of the network / secret boundaries (make smoke).
# Runs every check, prints PASS/FAIL per check and exits non-zero if any check failed.
SCRIPT_NAME=smoke
source "$(dirname "$0")/lib.sh"
load_env
fail=0
FRONT="http://127.0.0.1:${FRONTEND_PORT:-3000}"
check() { local name="$1"; shift; if "$@" >/dev/null 2>&1; then log "PASS $name"; else warn "FAIL $name"; fail=1; fi; }
expect_code() { local want="$1"; shift; [[ "$(curl -s -o /dev/null -w '%{http_code}' "$@")" == "$want" ]]; }
# can_connect <service> <host> <port>: TCP connect from inside a container (python or node, whichever exists)
py_connect() { dc exec -T "$1" python -c "import socket,sys; socket.create_connection(('$2',$3),timeout=3)"; }
node_connect() {
  dc exec -T "$1" node -e "const s=require('net').connect({host:'$2',port:$3,timeout:3000});s.on('connect',()=>process.exit(0));s.on('error',()=>process.exit(1));s.on('timeout',()=>process.exit(1));"
}
not() { ! "$@"; }
has_model() { dc exec -T ollama ollama list | awk 'NR>1 {print $1}' | grep -qxF "$1"; }
internal_status() {   # HTTP status of POST backend:8080<path> sent from the agent container with an optional header
  dc exec -T agent-service python -c "import sys,urllib.request,urllib.error
r=urllib.request.Request('http://backend:8080$1', method='POST', data=b'{}', headers={'Content-Type':'application/json'})
try: print(urllib.request.urlopen(r, timeout=5).status)
except urllib.error.HTTPError as e: print(e.code)"
}
expect_internal() { [[ "$(internal_status "$2")" == "$1" ]]; }

for s in postgres qdrant ollama backend agent-service agent-worker n8n frontend; do
  check "container $s healthy" bash -c "[[ \"\$(docker inspect -f '{{.State.Health.Status}}' \$(docker compose ps -q $s))\" == healthy ]]"
done

# --- edge (nginx) ---
check "frontend serves UI"                         expect_code 200 "$FRONT/"
check "frontend blocks /internal/mcp"              expect_code 404 -X POST "$FRONT/internal/mcp"
check "frontend blocks /actuator"                  expect_code 404 "$FRONT/actuator/health"
# nginx normalises the path first: /api/../internal/... resolves to /internal/... and is blocked there
check "frontend: /api/../internal is blocked"       expect_code 404 --path-as-is "$FRONT/api/../internal/mcp"
check "frontend: /api/%2e%2e/internal is blocked"   expect_code 404 --path-as-is "$FRONT/api/%2e%2e/internal/mcp"
# paths that stay under /api but carry encoded dots/slashes or ';' are rejected before proxying
check "frontend rejects encoded dots inside /api"  expect_code 400 --path-as-is "$FRONT/api/v1/%2e%2e/x"
check "frontend rejects encoded slash inside /api" expect_code 400 "$FRONT/api/v1/a%2Fb"
check "frontend rejects ';' inside /api"           expect_code 400 "$FRONT/api/v1/a;b"
check "frontend allows encoded chars in query"     expect_code 401 "$FRONT/api/v1/x?q=a%2Fb"
check "frontend proxies /api to backend (unauthenticated 401)" expect_code 401 "$FRONT/api/v1/anything"

# --- backend ---
check "backend readiness"                          dc exec -T backend wget -q -O /dev/null http://127.0.0.1:8080/actuator/health/readiness
check "backend exposes Prometheus metrics"         bash -c "docker compose exec -T backend wget -q -O - http://127.0.0.1:8080/actuator/prometheus | grep -q '^jvm_memory_used_bytes'"
check "backend /internal/v1 rejects no credential (401)" expect_internal 401 /internal/v1/jobs/claim

# ---: login and HR through the public edge (demo passwords ./secrets/demo-credentials.txt) ---
demo_password() { awk -F, -v t="$1" -v u="$2" '$1==t && $2==u {sub(/\r$/, "", $3); print $3}' secrets/demo-credentials.txt 2>/dev/null; }
login_json() { python3 -c 'import json,sys; print(json.dumps({"tenantCode":sys.argv[1],"username":sys.argv[2],"password":sys.argv[3]}))' "$@"; }
login_token() {
  curl -s -H 'Content-Type: application/json' --data-binary @- "$FRONT/api/v1/auth/login" <<<"$(login_json "$1" "$2" "$3")" \
    | python3 -c 'import json,sys; print(json.load(sys.stdin).get("accessToken",""))' 2>/dev/null
}
DAVID_TOKEN="$(login_token apex david "$(demo_password apex david)")"
check "demo login apex/david returns a token"       test -n "$DAVID_TOKEN"
wrong_password_401() { [[ "$(curl -s -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' --data-binary @- "$FRONT/api/v1/auth/login" <<<"$(login_json apex david not-the-password-1)")" == 401 ]]; }
check "wrong password is rejected (401)"           wrong_password_401
check "GET /auth/me with the token"                expect_code 200 -H "Authorization: Bearer $DAVID_TOKEN" "$FRONT/api/v1/auth/me"
own_balance() { curl -s -H "Authorization: Bearer $DAVID_TOKEN" "$FRONT/api/v1/hr/leave-balances/me?year=2026" | grep -q availableDays; }
check "GET own leave balance"                      own_balance
check "employee cannot list users (403)"           expect_code 403 -H "Authorization: Bearer $DAVID_TOKEN" "$FRONT/api/v1/users"
check "tampered token is rejected (401)"           expect_code 401 -H "Authorization: Bearer ${DAVID_TOKEN}x" "$FRONT/api/v1/auth/me"

# ---: knowledge and chat guards (fast checks only; the answers themselves: make rag-check) ---
JACK_TOKEN="$(login_token nova jack "$(demo_password nova jack)")"
APEX_POLICY="$(python3 -c 'import json; k=json.load(open("data/seed/knowledge.json")); print(next(d["id"] for d in k["tenants"][0]["documents"] if d["key"]=="annual-leave-policy"))')"
kb_count() { curl -s -H "Authorization: Bearer $1" "$FRONT/api/v1/knowledge-bases" | python3 -c 'import json,sys; print(json.load(sys.stdin)["totalElements"])'; }
has_kbs() { [[ "$(kb_count "$DAVID_TOKEN")" -ge 1 ]]; }
policy_ready() { curl -s -H "Authorization: Bearer $DAVID_TOKEN" "$FRONT/api/v1/documents/$APEX_POLICY" | grep -q '"status":"READY"'; }
check "employee lists authorized knowledge bases"   has_kbs
check "own-tenant policy document is READY"          policy_ready
check "cross-tenant document is 404 (nova/jack -> apex)" expect_code 404 -H "Authorization: Bearer $JACK_TOKEN" "$FRONT/api/v1/documents/$APEX_POLICY"
check "cross-tenant download is 404"                 expect_code 404 -H "Authorization: Bearer $JACK_TOKEN" "$FRONT/api/v1/documents/$APEX_POLICY/download"
check "chat rejects a blank question (400)"          expect_code 400 -H "Authorization: Bearer $DAVID_TOKEN" -H 'Content-Type: application/json' -d '{"message":"   "}' "$FRONT/api/v1/chat"
check "chat: CLOUD on internal data is denied (403)" expect_code 403 -H "Authorization: Bearer $DAVID_TOKEN" -H 'Content-Type: application/json' -d '{"message":"leave?","modelPreference":"CLOUD"}' "$FRONT/api/v1/chat"
check "chat requires authentication (401)"           expect_code 401 -H 'Content-Type: application/json' -d '{"message":"leave?"}' "$FRONT/api/v1/chat"

# ---: business DB roles: runtime role is DML-only, audit log append-only ---
app_sql() { PGPASSWORD="$DB_PASSWORD" dc exec -T -e PGPASSWORD postgres psql -v ON_ERROR_STOP=1 -h 127.0.0.1 -U "$DB_USER" -d "$DB_NAME" -tAc "$1"; }
seeded_tenants() { [[ "$(app_sql "select count(*) from tenants")" == 2 ]]; }
check "runtime role reads the 2 seeded tenants"   seeded_tenants
check "runtime role cannot UPDATE audit_logs"       not app_sql "update audit_logs set action = 'X'"
check "runtime role cannot DELETE audit_logs"       not app_sql "delete from audit_logs"
check "runtime role cannot CREATE TABLE"            not app_sql "create table smoke_evil (id int)"
check "backend/agent/n8n do not hold the DB migration secret" bash -c "! docker compose exec -T backend env | grep -q ^DB_MIGRATION_ && ! docker compose exec -T agent-service env | grep -q ^DB_MIGRATION_ && ! docker compose exec -T n8n env | grep -q ^DB_MIGRATION_"
check "backend-migrate ran once and exited 0"        bash -c "[[ \"\$(docker inspect -f '{{.State.Status}} {{.State.ExitCode}}' \$(docker compose ps -a -q backend-migrate))\" == 'exited 0' ]]"

# --- models ---
check "ollama has chat model ${LOCAL_CHAT_MODEL}"           has_model "$LOCAL_CHAT_MODEL"
check "ollama has embedding model ${LOCAL_EMBEDDING_MODEL}" has_model "$LOCAL_EMBEDDING_MODEL"

# --- Qdrant API key ---
check "qdrant rejects requests without API key"   not dc exec -T backend wget -q -O /dev/null http://qdrant:6333/collections
check "qdrant accepts the configured API key"     dc exec -T backend sh -c 'wget -q -O /dev/null --header="api-key: $QDRANT_API_KEY" http://qdrant:6333/collections'

# --- database role isolation (password passed via inherited env, never on the command line) ---
agent_db_can_open() { PGPASSWORD="$AGENT_DB_PASSWORD" dc exec -T -e PGPASSWORD postgres psql -h 127.0.0.1 -U "$AGENT_DB_USER" -d "$1" -tAc 'select 1' | grep -qx 1; }
check "agent DB role opens the agent DB"           agent_db_can_open "$AGENT_DB_NAME"
check "agent DB role cannot open the business DB"  not agent_db_can_open "$DB_NAME"
check "agent DB role cannot open the postgres DB"  not agent_db_can_open postgres

# --- network segmentation (ADR-010) ---
check "agent-service reaches backend"             py_connect agent-service backend 8080
check "agent-service cannot reach qdrant"         not py_connect agent-service qdrant 6333
check "agent-service cannot reach ollama"         not py_connect agent-service ollama 11434
check "agent-service has no internet route"       not py_connect agent-service 1.1.1.1 443
check "n8n reaches backend"                       node_connect n8n backend 8080
check "n8n cannot reach qdrant"                   not node_connect n8n qdrant 6333
check "n8n cannot reach ollama"                   not node_connect n8n ollama 11434

# --- secrets ---
check "agent has no business DB / Qdrant / OpenAI secrets" bash -c "! docker compose exec -T agent-service env | grep -qE '^(DB_PASSWORD|DB_USER|QDRANT_API_KEY|OPENAI_API_KEY|N8N_ENCRYPTION_KEY)='"
check "n8n has no Qdrant / OpenAI / agent secrets"         bash -c "! docker compose exec -T n8n env | grep -qE '^(QDRANT_API_KEY|OPENAI_API_KEY|AGENT_SERVICE_SECRET|DB_PASSWORD)='"
check "n8n editor only on localhost"              bash -c "docker compose port n8n 5678 | grep -q '^127.0.0.1:'"

# --- reranker endpoint (ADR-006): internal only, shared secret, fail closed ---
rerank_status() {   # HTTP status of POST agent-service:8000/internal/v1/rerank with an optional Authorization value
  dc exec -T agent-service python -c "import sys,urllib.request,urllib.error
h={'Content-Type':'application/json'}
if len(sys.argv)>1: h['Authorization']=sys.argv[1]
r=urllib.request.Request('http://127.0.0.1:8000/internal/v1/rerank', method='POST', data=b'{\"query\":\"q\",\"passages\":[]}', headers=h)
try: print(urllib.request.urlopen(r, timeout=5).status)
except urllib.error.HTTPError as e: print(e.code)" "$@"
}
expect_rerank() { [[ "$(rerank_status "${@:2}")" == "$1" ]]; }
check "reranker rejects a request without the secret"  expect_rerank 401
check "reranker rejects a wrong secret"                 expect_rerank 401 "Service wrong-secret-wrong-secret-wrong-secret-x"
check "reranker port not published on the host"        bash -c 'id=$(docker compose ps -q agent-service) && [[ -n "$id" ]] && [[ -z "$(docker port "$id")" ]]'
check "n8n has no reranker secret"                      bash -c "! docker compose exec -T n8n env | grep -q '^RERANKER_API_SECRET='"

# --- agent runtime: worker isolation, service credential, delegation token, MCP fail closed ---
worker_status() {   # HTTP status of POST backend:8080<path> from the agent-worker container: <path> [authorization]
  dc exec -T agent-worker python -c "import sys,urllib.request,urllib.error
h={'Content-Type':'application/json','Accept':'application/json, text/event-stream'}
import os
if len(sys.argv)>2: h['Authorization']=sys.argv[2].replace('@service', 'Service '+os.environ['AGENT_SERVICE_SECRET'])
r=urllib.request.Request('http://backend:8080'+sys.argv[1], method='POST', data=b'{}', headers=h)
try: print(urllib.request.urlopen(r, timeout=5).status)
except urllib.error.HTTPError as e: print(e.code)" "$@"
}
expect_worker() { [[ "$(worker_status "${@:2}")" == "$1" ]]; }
check "agent-worker has no business DB / Qdrant / OpenAI / n8n secrets" bash -c "! docker compose exec -T agent-worker env | grep -qE '^(DB_PASSWORD|DB_USER|DB_NAME|QDRANT_[A-Z_]*|OPENAI_[A-Z_]*|N8N_[A-Z_]*|RERANKER_API_SECRET|JWT_[A-Z_]*)='"
check "agent-worker reaches backend"              py_connect agent-worker backend 8080
check "agent-worker cannot reach qdrant"          not py_connect agent-worker qdrant 6333
check "agent-worker cannot reach ollama"          not py_connect agent-worker ollama 11434
check "agent-worker has no internet route"        not py_connect agent-worker 1.1.1.1 443
check "agent-worker port not published on the host" bash -c 'id=$(docker compose ps -q agent-worker) && [[ -n "$id" ]] && [[ -z "$(docker port "$id")" ]]'
check "job claim without service credential -> 401"       expect_worker 401 /internal/v1/jobs/claim
check "job claim with a wrong service secret -> 401"      expect_worker 401 /internal/v1/jobs/claim "Service wrong-secret-wrong-secret-wrong-secret-x"
check "model gateway without service credential -> 401"   expect_worker 401 /internal/v1/model/generate
check "MCP without delegation token -> 401"               expect_worker 401 /internal/mcp
check "MCP with the service secret instead of a token -> 401" expect_worker 401 /internal/mcp @service
check "MCP with a user access token -> 401"               expect_worker 401 /internal/mcp "Bearer $DAVID_TOKEN"
check "user access token cannot claim jobs -> 401"        expect_worker 401 /internal/v1/jobs/claim "Bearer $DAVID_TOKEN"
check "frontend blocks /internal/v1/jobs/claim"    expect_code 404 -X POST "$FRONT/internal/v1/jobs/claim"
check "frontend blocks /internal/v1/model/generate" expect_code 404 -X POST "$FRONT/internal/v1/model/generate"

# --- HR leave agent (ADR-017): pause / finalize endpoints are worker-only, confirmation is owner-only ---
RANDOM_JOB="$(cat /proc/sys/kernel/random/uuid)"
check "job suspend without service credential -> 401"     expect_worker 401 "/internal/v1/jobs/$RANDOM_JOB/suspend"
check "leave finalize without service credential -> 401"  expect_worker 401 "/internal/v1/jobs/$RANDOM_JOB/finalize/leave"
check "user access token cannot finalize a leave -> 401"  expect_worker 401 "/internal/v1/jobs/$RANDOM_JOB/finalize/leave" "Bearer $DAVID_TOKEN"
check "frontend blocks /internal/v1/jobs/{id}/suspend"    expect_code 404 -X POST "$FRONT/internal/v1/jobs/$RANDOM_JOB/suspend"
check "frontend blocks /internal/v1/jobs/{id}/finalize/leave" expect_code 404 -X POST "$FRONT/internal/v1/jobs/$RANDOM_JOB/finalize/leave"
confirm_unknown_404() { [[ "$(curl -s -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $DAVID_TOKEN" -H 'Content-Type: application/json' \
  --data-binary "{\"version\":0,\"idempotencyKey\":\"$(cat /proc/sys/kernel/random/uuid)\"}" "$FRONT/api/v1/hr/leave-drafts/$RANDOM_JOB/confirm")" == 404 ]]; }
check "confirming a draft that is not yours / unknown -> 404" confirm_unknown_404

(( fail == 0 )) || die "smoke test failed"
log "all smoke checks passed"
