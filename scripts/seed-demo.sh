#!/usr/bin/env bash
# Verifies that the synthetic demo dataset was loaded. The backend loads data/ on its first start
# (DEMO_SEED_ENABLED=true, sha256-verified manifest, skipped when the tenants already exist). This script
# checks the dataset files, then logs in as the demo admin through the public edge to prove the seed works.
# Demo passwords are random per installation: ./secrets/demo-credentials.txt (never committed).
SCRIPT_NAME=seed-demo
source "$(dirname "$0")/lib.sh"
load_env
command -v python3 >/dev/null && python3 data/generator/generate.py --check
creds=secrets/demo-credentials.txt
[[ -f "$creds" ]] || die "$creds missing - run scripts/generate-secrets.sh"
# Windows editors may save CRLF; the carriage return is not part of the password.
password="$(awk -F, '$1=="apex" && $2=="alice" {sub(/\r$/, "", $3); print $3}' "$creds")"
[[ -n "$password" ]] || die "alice not found in $creds"
# PM_FRONT_URL: the Kind demo publishes the edge on 127.0.0.1:3080 (scripts/k8s-demo.sh)
FRONT="${PM_FRONT_URL:-http://127.0.0.1:${FRONTEND_PORT:-3000}}"
body="$(python3 -c 'import json,sys; print(json.dumps({"tenantCode":"apex","username":"alice","password":sys.argv[1]}))' "$password")"
status="$(curl -s -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' --data-binary @- "$FRONT/api/v1/auth/login" <<<"$body")"
[[ "$status" == "200" ]] || die "demo login failed (HTTP $status) - check the backend logs for DEMO_SEED errors"
log "demo data loaded; demo login works (apex/alice)"

# the knowledge corpus is ingested asynchronously (parse -> chunk -> local embedding -> Qdrant). Wait until
# every seeded document of both tenants is READY, as seen by each tenant's HR manager (owner of all KBs).
expected="$(python3 - <<'PY'
import json
k = json.load(open("data/seed/knowledge.json"))
print(" ".join("%s:%d" % (t["tenantCode"], len(t["documents"])) for t in k["tenants"]))
PY
)"
declare -A manager=([apex]=helen [nova]=amy)
for pair in $expected; do
  tenant="${pair%%:*}"; want="${pair##*:}"; user="${manager[$tenant]}"
  pw="$(awk -F, -v t="$tenant" -v u="$user" '$1==t && $2==u {sub(/\r$/, "", $3); print $3}' "$creds")"
  lbody="$(python3 -c 'import json,sys; print(json.dumps({"tenantCode":sys.argv[1],"username":sys.argv[2],"password":sys.argv[3]}))' "$tenant" "$user" "$pw")"
  token="$(curl -s -H 'Content-Type: application/json' --data-binary @- "$FRONT/api/v1/auth/login" <<<"$lbody" \
    | python3 -c 'import json,sys; print(json.load(sys.stdin).get("accessToken",""))')"
  [[ -n "$token" ]] || die "login $tenant/$user failed"
  waited=0; timeout="${SEED_INGEST_TIMEOUT_SECONDS:-1800}"
  while :; do
    counts="$(TOKEN="$token" FRONT="$FRONT" python3 - <<'PY'
import json, os, urllib.request
def get(p):
    r = urllib.request.Request(os.environ["FRONT"] + p, headers={"Authorization": "Bearer " + os.environ["TOKEN"]})
    return json.load(urllib.request.urlopen(r, timeout=30))
st = {}
for kb in get("/api/v1/knowledge-bases?size=100")["items"]:
    for d in get(f"/api/v1/knowledge-bases/{kb['id']}/documents?size=100")["items"]:
        st[d["status"]] = st.get(d["status"], 0) + 1
print(" ".join(f"{k}={v}" for k, v in sorted(st.items())))
PY
)"
    ready="$(sed -n 's/.*READY=\([0-9]*\).*/\1/p' <<<"$counts")"
    [[ "${ready:-0}" -ge "$want" ]] && { log "knowledge $tenant: $want/$want documents READY"; break; }
    grep -qE 'FAILED|OCR_REQUIRED' <<<"$counts" && die "knowledge $tenant ingestion failed: $counts (see the backend logs)"
    (( waited >= timeout )) && die "knowledge $tenant not READY after ${timeout}s: $counts"
    log "knowledge $tenant: waiting for ingestion ($counts, want READY=$want)"
    sleep 15; waited=$((waited + 15))
  done
done
log "demo account passwords: $creds (tenant,username,password)"
