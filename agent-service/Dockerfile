# PeopleMind AI agent worker (Python 3.12, LangGraph, MCP client, CPU reranker).
# Single stage on purpose: the CPU torch wheel is large, and a builder stage + COPY
# would double the disk needed during the build.
FROM python:3.12.16-slim-bookworm
RUN groupadd --system app && useradd --system --gid app --create-home --home-dir /home/app app \
 && mkdir -p /models && chown app:app /models
WORKDIR /app
# No bytecode pre-compilation: keeps the image ~15% smaller (the reference disk budget is tight).
ENV UV_NO_CACHE=1 UV_PYTHON_DOWNLOADS=never UV_PROJECT_ENVIRONMENT=/app/.venv
COPY pyproject.toml uv.lock ./
# Use Astral's Docker Hub image to avoid a separate GHCR connection during bootstrap.
# uv and the optional extra proxy CAs are bind-mounted for this step only, so neither ends up in any image layer.
RUN --mount=from=docker.io/astral/uv:0.13.4,source=/uv,target=/bin/uv \
    --mount=type=bind,from=certs,target=/tmp/extra-certs \
    set -e; \
    cat /etc/ssl/certs/ca-certificates.crt /tmp/extra-certs/*.crt > /tmp/build-ca.pem 2>/dev/null \
      || cp /etc/ssl/certs/ca-certificates.crt /tmp/build-ca.pem; \
    SSL_CERT_FILE=/tmp/build-ca.pem uv sync --frozen --no-dev --extra reranker --no-install-project; \
    rm -f /tmp/build-ca.pem; \
    # test suites and C headers of torch are not needed at runtime
    rm -rf /app/.venv/lib/python3.12/site-packages/torch/test /app/.venv/lib/python3.12/site-packages/torch/include
# The project itself is not installed as a wheel (that would need the build backend from the network);
# it runs from /app. Code and venv stay root-owned and read-only for the runtime user.
COPY app/ app/
ENV PATH="/app/.venv/bin:${PATH}" PYTHONPATH=/app PYTHONUNBUFFERED=1 PYTHONDONTWRITEBYTECODE=1 \
    HF_HOME=/models/hf HF_HUB_DISABLE_TELEMETRY=1
USER app
EXPOSE 8000
HEALTHCHECK --interval=10s --timeout=5s --start-period=30s --retries=20 \
  CMD python -c "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8000/health', timeout=3).status == 200 else 1)"
# --no-proxy-headers: the client address used by the /metrics loopback rule is always the socket peer (AUD-B5)
CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000", "--no-access-log", "--no-proxy-headers"]
