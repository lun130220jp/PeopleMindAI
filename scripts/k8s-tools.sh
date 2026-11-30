#!/usr/bin/env bash
# Installs the pinned Kind and kubectl binaries into ./.tools/bin (sha256-verified, never `latest`).
# Sourced by the k8s scripts; prints nothing when the binaries are already present.
# Versions verified 2026-11-26 (docs/dependency-versions.md):
#   kind v0.33.0 (default node image kindest/node:v1.37.0), kubectl v1.37.3 (stable-1.37)
KIND_VERSION=v0.33.0
KUBECTL_VERSION=v1.37.3
declare -A KIND_SHA256=(
  [linux-amd64]=aee6151561422756b764a4ae28e7f44cda5af5a9eead3cc9985112b1de8d8e0d
  [linux-arm64]=20022bee6cfcd5086cb7234d218e3454e6090022f2a8f55d1fa7fcf42c3867a2
  [darwin-amd64]=5a99f26f57246dc9319dd294803313197a0f34d33c525b3ea8b655db5916ece0
  [darwin-arm64]=0c8c7dbe5e23594a198b786c4bc13dacc101fa6196b0cb0b23a1ca44e61f4b4f
)
declare -A KUBECTL_SHA256=(
  [linux-amd64]=9a1b55af2795b25dd288dbef62387db9b5530087ab918d28c6ad067f2e3cb07c
  [linux-arm64]=da160b41491cc5c5e575d78bb665810fb900f70fad666d834094b24ec56d304f
  [darwin-amd64]=82db1bc2b466e9f46ed36d609d8c10523a425664e6e648a666df252b9502fe9e
  [darwin-arm64]=7ac1234e7731e902e5ab2153e2ed29bbe7abddd7b0be5ffd94afb7df47da8f27
)

k8s_tools_install() {
  local os arch platform bin="$ROOT/.tools/bin"
  os="$(uname -s | tr '[:upper:]' '[:lower:]')"
  case "$(uname -m)" in x86_64|amd64) arch=amd64 ;; aarch64|arm64) arch=arm64 ;; *) die "unsupported CPU $(uname -m)" ;; esac
  platform="$os-$arch"
  [[ -n "${KIND_SHA256[$platform]:-}" ]] || die "unsupported platform $platform (Windows: use WSL2)"
  mkdir -p "$bin"
  if ! "$bin/kind" version 2>/dev/null | grep -q "kind $KIND_VERSION "; then
    log "installing kind $KIND_VERSION ($platform)"
    _k8s_fetch "https://github.com/kubernetes-sigs/kind/releases/download/$KIND_VERSION/kind-$platform" \
      "${KIND_SHA256[$platform]}" "$bin/kind"
  fi
  if ! "$bin/kubectl" version --client 2>/dev/null | grep -q "Client Version: $KUBECTL_VERSION$"; then
    log "installing kubectl $KUBECTL_VERSION ($platform)"
    _k8s_fetch "https://dl.k8s.io/release/$KUBECTL_VERSION/bin/$os/$arch/kubectl" \
      "${KUBECTL_SHA256[$platform]}" "$bin/kubectl"
  fi
  export PATH="$bin:$PATH"
}

_k8s_fetch() { # _k8s_fetch <url> <sha256> <target>
  local tmp
  tmp="$(mktemp "$3.XXXXXX")"
  curl -fsSL --retry 3 -o "$tmp" "$1" || { rm -f "$tmp"; die "download failed: $1"; }
  if ! echo "$2  $tmp" | sha256sum -c - >/dev/null 2>&1 && ! echo "$2  $tmp" | shasum -a 256 -c - >/dev/null 2>&1; then
    rm -f "$tmp"; die "sha256 mismatch for $1"
  fi
  chmod 755 "$tmp"
  mv "$tmp" "$3"
}
