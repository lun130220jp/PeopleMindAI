# CPU-only Ollama image (ADR-005 / docs/dependency-versions.md).
# The official ollama/ollama image bundles CUDA libraries (~3.4 GB compressed).
# The Reference Machine has no GPU, so only the CPU runtime is kept.
# ubuntu:noble-20261110.1 is the tag ubuntu:24.04 resolved to when this image was built and verified (M0)
FROM ubuntu:noble-20261110.1 AS fetch
ARG OLLAMA_VERSION=0.40.17
ARG OLLAMA_SHA256_AMD64=1df9d6228bac5a22e420b242708c0d10e5b886db97bab99d446a41760f4e79af
ARG OLLAMA_SHA256_ARM64=0ec632480057cef6300459d1fa7dbbb3fc188b9a7d56cd0b0a72d05927d90ecc
ARG TARGETARCH
COPY --from=certs . /usr/local/share/ca-certificates/extra/
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl zstd \
 && update-ca-certificates && rm -rf /var/lib/apt/lists/*
RUN set -eux; \
    case "${TARGETARCH}" in amd64) SHA="${OLLAMA_SHA256_AMD64}" ;; arm64) SHA="${OLLAMA_SHA256_ARM64}" ;; *) exit 1 ;; esac; \
    curl -fsSL -o /tmp/ollama.tar.zst "https://github.com/ollama/ollama/releases/download/v${OLLAMA_VERSION}/ollama-linux-${TARGETARCH}.tar.zst"; \
    echo "${SHA}  /tmp/ollama.tar.zst" | sha256sum -c -; \
    mkdir -p /out; \
    tar --zstd -xf /tmp/ollama.tar.zst -C /out; \
    rm /tmp/ollama.tar.zst; \
    find /out/lib/ollama -mindepth 1 -maxdepth 1 -type d \( -iname '*cuda*' -o -iname '*rocm*' -o -iname '*vulkan*' -o -iname '*mlx*' -o -iname '*jetpack*' \) -exec rm -rf {} +; \
    du -sh /out

FROM ubuntu:noble-20261110.1
COPY --from=certs . /usr/local/share/ca-certificates/extra/
RUN apt-get update && apt-get install -y --no-install-recommends ca-certificates curl \
 && update-ca-certificates && rm -rf /var/lib/apt/lists/* \
 && useradd --system --create-home --home-dir /home/ollama ollama
COPY --from=fetch /out/ /usr/
ENV OLLAMA_HOST=0.0.0.0:11434 \
    OLLAMA_MODELS=/home/ollama/.ollama/models \
    OLLAMA_MAX_LOADED_MODELS=2 \
    OLLAMA_NUM_PARALLEL=1
USER ollama
RUN mkdir -p /home/ollama/.ollama/models
EXPOSE 11434
HEALTHCHECK --interval=15s --timeout=5s --retries=20 CMD curl -fsS http://localhost:11434/api/version || exit 1
ENTRYPOINT ["/usr/bin/ollama"]
CMD ["serve"]
