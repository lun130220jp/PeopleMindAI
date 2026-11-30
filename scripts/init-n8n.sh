#!/usr/bin/env bash
# Initializes n8n 2.49.5, using only commands verified:
#  1. owner account via the one-time REST endpoint POST /rest/owner/setup (no CLI exists in 2.49.5)
#  2. credentials via `n8n import:credentials` (n8n encrypts them with N8N_ENCRYPTION_KEY)
#  3. workflows via `n8n import:workflow` + `n8n publish:workflow --id=<id>`
# Secrets are written to a 0600 temp file inside the container and deleted immediately.
SCRIPT_NAME=init-n8n
source "$(dirname "$0")/lib.sh"
load_env
# PM_RUNTIME=k8s (scripts/k8s-demo.sh): the same steps run in the n8n Deployment of the Kind demo via kubectl exec.
if [[ "${PM_RUNTIME:-compose}" == "k8s" ]]; then
  n8n_exec() { kubectl -n "${PM_K8S_NAMESPACE:-peoplemind}" exec -i deploy/n8n -c n8n -- "$@"; }
  kubectl -n "${PM_K8S_NAMESPACE:-peoplemind}" rollout status deploy/n8n --timeout=300s >/dev/null || die "n8n not ready"
else
  n8n_exec() { dc exec -T n8n "$@"; }
  wait_healthy n8n 300
fi

# run_in_n8n <description> <cmd...>: runs a command in the n8n container; output is shown only on failure.
run_in_n8n() {
  local what="$1"; shift
  local out
  if ! out="$("$@" 2>&1)"; then
    printf '%s\n' "$out" | tail -n 20 >&2
    die "$what failed"
  fi
}

# Owner setup runs inside the container (node fetch against 127.0.0.1:5678). Values are passed on stdin
# (never argv) and the JSON body is built with JSON.stringify, so special characters cannot break it.
# The one-time endpoint is only called while /rest/settings reports showSetupOnFirstLoad=true; after the
# REST start-up wait, any non-200 answer is an error (no "400 means already initialised" guessing).
owner_js='
const lines = require("fs").readFileSync(0, "utf8").split("\n");
const [email, password] = lines;
(async () => {
  // /healthz answers before n8n has mounted its REST routes, so /rest/settings can return 404 for a while after
  // the container is "ready" (M9 Kind run 45791187017), and during start-up a 200 with a body that is not the
  // settings JSON was also seen (run 45793093130). Wait up to 180 s for a 200 whose body is JSON with
  // data.userManagement; only 404 / 503 / connection errors / such a body are retried, any other status fails at
  // once, and a timeout is still an error. The settings endpoint is public, so its content type may be logged.
  let um, last = "no answer";
  for (let i = 0; i < 90 && um === undefined; i++) {
    try {
      const s = await fetch("http://127.0.0.1:5678/rest/settings");
      const body = await s.text();
      last = "HTTP " + s.status + " " + (s.headers.get("content-type") || "-") + " (" + body.length + " bytes)";
      if (s.status === 200) {
        try {
          const parsed = (JSON.parse(body).data || {}).userManagement;
          if (parsed && typeof parsed === "object") um = parsed;
        } catch (e) { /* not the settings JSON yet */ }
      } else if (s.status !== 404 && s.status !== 503) {
        break;
      }
    } catch (e) { last = String(e); }
    if (um === undefined) await new Promise(r => setTimeout(r, 2000));
  }
  if (um === undefined) { console.error("settings not available: " + last); process.exit(2); }
  if (um.showSetupOnFirstLoad !== true) { console.log("already-initialized"); return; }
  const r = await fetch("http://127.0.0.1:5678/rest/owner/setup", {
    method: "POST", headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ email, firstName: "PeopleMind", lastName: "Admin", password }) });
  if (r.status !== 200) { console.error("owner setup HTTP " + r.status); process.exit(3); }
  console.log("created");
})().catch(e => { console.error(String(e)); process.exit(4); });'
result="$(printf '%s\n%s\n' "$N8N_OWNER_EMAIL" "$N8N_OWNER_PASSWORD" | n8n_exec node -e "$owner_js")" \
  || die "n8n owner setup failed"
case "$result" in
  created) log "n8n owner created (${N8N_OWNER_EMAIL})" ;;
  already-initialized) log "n8n owner already initialized (setup screen disabled), keeping it" ;;
  *) die "unexpected owner setup result: $result" ;;
esac

# Credentials JSON is also built with JSON.stringify from stdin, written 0600 and deleted right after import.
cred_js='
const [webhook, service] = require("fs").readFileSync(0, "utf8").split("\n");
process.stdout.write(JSON.stringify([
  { id: "pmWebhookAuth001", name: "PeopleMind Webhook Secret", type: "httpHeaderAuth",
    data: { name: "X-PeopleMind-Webhook-Secret", value: webhook } },
  { id: "pmBackendSvc0001", name: "PeopleMind Backend Service Credential", type: "httpHeaderAuth",
    data: { name: "Authorization", value: "Service " + service } } ]));'
import_credentials() {
  printf '%s\n%s\n' "$N8N_WEBHOOK_SECRET" "$N8N_SERVICE_SECRET" | n8n_exec sh -c \
    'umask 077; node -e "$1" > /tmp/pm-cred.json && n8n import:credentials --input=/tmp/pm-cred.json; rc=$?; rm -f /tmp/pm-cred.json; exit $rc' \
    sh "$cred_js"
}
run_in_n8n "credential import" import_credentials
log "n8n credentials imported (encrypted at rest by n8n)"

shopt -s nullglob
files=(n8n/workflows/*.json)
if (( ${#files[@]} == 0 )); then
  warn "no workflow files in n8n/workflows yet (WF-01/02/03 are delivered in M7)"
  exit 0
fi
for f in "${files[@]}"; do
  name="$(basename "$f")"
  id="$(n8n_exec node -e "process.stdout.write(require('/opt/peoplemind/workflows/${name}').id)")"
  [[ -n "$id" ]] || die "workflow $name has no id"
  run_in_n8n "import of $name" n8n_exec n8n import:workflow --input="/opt/peoplemind/workflows/${name}"
  run_in_n8n "publish of $name" n8n_exec n8n publish:workflow --id="$id"
  log "workflow $name imported and published (id $id)"
done
log "n8n ready; editor (localhost only): http://127.0.0.1:5678"
