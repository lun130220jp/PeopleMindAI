#!/usr/bin/env bash
# Creates .env from .env.example and replaces every `KEY=__GENERATE__` value with its own random
# secret (`KEY=__GENERATE_N8N_PASSWORD__` gets a value that meets the n8n password policy).
# Generates the RS256 JWT key pair and the demo login passwords under ./secrets.
# Idempotent: existing values are never overwritten. Keys added to .env.example later are appended to an
# existing .env (with fresh secrets where the template says __GENERATE__). Files are built in private temp
# files and moved into place only when complete, so an interrupted run leaves no partial file.
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."

# Prints a template line with any __GENERATE__ placeholder replaced by a fresh random secret.
render_line() {
  local line="$1"
  if [[ "$line" =~ ^([A-Z0-9_]+)=__GENERATE__$ ]]; then
    printf '%s=%s\n' "${BASH_REMATCH[1]}" "$(openssl rand -hex 32)"
  elif [[ "$line" =~ ^([A-Z0-9_]+)=__GENERATE_N8N_PASSWORD__$ ]]; then
    # n8n password policy: 8-64 chars, at least one digit and one uppercase letter.
    printf '%s=Pm%sA1\n' "${BASH_REMATCH[1]}" "$(openssl rand -hex 24)"
  else
    printf '%s\n' "$line"
  fi
}

if [[ ! -f .env ]]; then
  tmp="$(mktemp .env.tmp.XXXXXX)"
  trap 'rm -f "$tmp"' EXIT
  while IFS= read -r line || [[ -n "$line" ]]; do
    render_line "$line"
  done < .env.example > "$tmp"
  if grep -Eq '^[A-Z0-9_]+=__GENERATE' "$tmp"; then
    echo "[secrets] ERROR: unreplaced __GENERATE placeholder in generated .env" >&2
    exit 1
  fi
  chmod 600 "$tmp"
  mv "$tmp" .env
  trap - EXIT
  echo "[secrets] .env created with random secrets"
else
  echo "[secrets] .env already exists, keeping existing values"
  added=()
  declare -A seen=()
  while IFS= read -r line || [[ -n "$line" ]]; do
    if [[ "$line" =~ ^([A-Z0-9_]+)= ]]; then
      key="${BASH_REMATCH[1]}"
      if [[ -z "${seen[$key]:-}" ]] && ! grep -Eq "^${key}=" .env; then
        seen[$key]=1
        added+=("$(render_line "$line")")
      fi
    fi
  done < .env.example
  if (( ${#added[@]} > 0 )); then
    tmp="$(mktemp .env.tmp.XXXXXX)"
    trap 'rm -f "$tmp"' EXIT
    cat .env > "$tmp"
    printf '\n# --- added by generate-secrets.sh from a newer .env.example ---\n' >> "$tmp"
    printf '%s\n' "${added[@]}" >> "$tmp"
    chmod 600 "$tmp"
    mv "$tmp" .env
    trap - EXIT
    for kv in "${added[@]}"; do echo "[secrets] added missing key ${kv%%=*}"; done
  fi
  if grep -Eq '^[A-Z0-9_]+=__GENERATE' .env; then
    echo "[secrets] ERROR: .env still contains __GENERATE placeholders; fix or delete it and rerun" >&2
    exit 1
  fi
fi

mkdir -p secrets
chmod 700 secrets
if [[ ! -f secrets/jwt_private.pem || ! -f secrets/jwt_public.pem ]]; then
  rm -f secrets/jwt_private.pem secrets/jwt_public.pem
  openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out secrets/jwt_private.pem 2>/dev/null
  openssl rsa -in secrets/jwt_private.pem -pubout -out secrets/jwt_public.pem 2>/dev/null
  # The files are bind-mounted into non-root containers, so they must be world-readable;
  # host-side protection comes from the 0700 ./secrets directory.
  chmod 644 secrets/jwt_private.pem secrets/jwt_public.pem
  echo "[secrets] RS256 key pair generated in ./secrets"
else
  echo "[secrets] JWT key pair already exists, keeping it"
fi

# Demo login passwords: random per installation, never committed. Format: tenant,username,password
if [[ ! -f secrets/demo-credentials.txt ]]; then
  tmp="$(mktemp secrets/demo-credentials.tmp.XXXXXX)"
  trap 'rm -f "$tmp"' EXIT
  {
    echo "# PeopleMind AI demo accounts (generated locally by scripts/generate-secrets.sh; never commit)"
    echo "# tenant,username,password"
    for account in apex,alice apex,david apex,peter apex,mary apex,helen apex,sam apex,john \
                   nova,tom nova,jack nova,amy; do
      # 20 chars: letters and digits guaranteed (backend policy: >= 12 chars with a letter and a digit)
      printf '%s,Pm%s7\n' "$account" "$(openssl rand -hex 8)a"
    done
  } > "$tmp"
  # bind-mounted read-only into the non-root backend container; host protection is the 0700 directory
  chmod 644 "$tmp"
  mv "$tmp" secrets/demo-credentials.txt
  trap - EXIT
  echo "[secrets] demo account passwords generated in ./secrets/demo-credentials.txt"
else
  echo "[secrets] demo credentials already exist, keeping them"
fi
