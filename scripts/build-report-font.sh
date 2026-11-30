#!/usr/bin/env bash
# Reproduces backend/src/main/resources/fonts/NotoSansTC-Regular.ttf (static wght=400 instance of Noto Sans TC).
# Requires python3 + network; installs fontTools 4.60.1 into a throw-away virtualenv.
set -euo pipefail
COMMIT=3be1884c48c3e45b52ecc725676a08f87776373e
URL="https://github.com/google/fonts/raw/${COMMIT}/ofl/notosanstc/NotoSansTC%5Bwght%5D.ttf"
UPSTREAM_SHA=864727d210d54f2537bbe23b3a839436c3992af72de9322af5270897246bd44f
OUT="$(cd "$(dirname "$0")/.." && pwd)/backend/src/main/resources/fonts/NotoSansTC-Regular.ttf"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
curl -fsSL "$URL" -o "$WORK/NotoSansTC-VF.ttf"
echo "${UPSTREAM_SHA}  $WORK/NotoSansTC-VF.ttf" | sha256sum -c -
python3 -m venv "$WORK/venv"
"$WORK/venv/bin/pip" install -q fonttools==4.60.1
"$WORK/venv/bin/fonttools" varLib.instancer "$WORK/NotoSansTC-VF.ttf" wght=400 -o "$OUT"
sha256sum "$OUT"
