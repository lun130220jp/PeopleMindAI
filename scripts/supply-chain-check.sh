#!/usr/bin/env bash
# Supply-chain / secret hygiene policy (no secrets in Git, no `latest`, pinned versions). Run by
# .github/workflows/security.yml and locally: bash scripts/supply-chain-check.sh. Exits non-zero on a violation.
SCRIPT_NAME=supply-chain
source "$(dirname "$0")/lib.sh"
fail=0
bad() { warn "$*"; fail=1; }

# 1. no secret material tracked by Git
while IFS= read -r f; do
  case "$f" in
    .env|.env.*) [[ "$f" == .env.example ]] || bad "tracked env file: $f" ;;
    secrets/*) [[ "$f" == secrets/.gitkeep || "$f" == secrets/README.md ]] || bad "tracked secret: $f" ;;
    *.pem|*.key|*.p12|*.jks) bad "tracked key material: $f" ;;
  esac
done < <(git ls-files)

# 2. container images: every FROM / image: has an explicit version tag, never latest
while IFS=: read -r file line text; do
  img="$(sed -E 's/^\s*(FROM|image:)\s+(--platform=\S+\s+)?//I; s/\s+AS\s+.*$//I; s/["'\'']//g; s/\s+#.*$//' <<<"$text" | awk '{print $1}')"
  [[ "$img" == *'${'* ]] && continue                                                   # build-arg
  [[ "$file" == *Dockerfile* ]] && grep -qiE "^\s*FROM\s.*\sAS\s+$img\s*$" "$file" && continue  # earlier stage
  [[ "$img" =~ :[A-Za-z0-9._-]+(@sha256:[0-9a-f]{64})?$ ]] || bad "$file:$line image without a version tag: $img"
  [[ "$img" == *:latest* ]] && bad "$file:$line uses latest: $img"
done < <(git grep -nE '^\s*(FROM\s|image:\s)' -- '*Dockerfile*' 'compose*.yaml' 'infrastructure/**/*.yaml' | grep -v '^\S*:\S*:\s*#')

# 3. GitHub Actions: third-party actions pinned to a full commit SHA
while IFS=: read -r file line text; do
  ref="$(sed -E 's/.*uses:\s*//; s/\s+#.*$//' <<<"$text")"
  [[ "$ref" == ./* ]] && continue
  [[ "$ref" =~ @[0-9a-f]{40}$ ]] || bad "$file:$line action not pinned to a commit SHA: $ref"
done < <(git grep -nE '^\s*-?\s*uses:' -- '.github/workflows/*.yml' || true)

# 4. Python / Node lock files present (reproducible installs)
for f in agent-service/uv.lock frontend/package-lock.json backend/.mvn/wrapper/maven-wrapper.properties; do
  git ls-files --error-unmatch "$f" >/dev/null 2>&1 || bad "missing lock / wrapper file: $f"
done

(( fail == 0 )) && log "PASS: no tracked secrets, all images tagged (no latest), all actions SHA-pinned, lock files present"
exit "$fail"
