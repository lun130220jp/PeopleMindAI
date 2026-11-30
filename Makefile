# PeopleMind AI — operator entry points. Managed dev modes can use host processes.
SHELL := /bin/bash
COMPOSE := docker compose
NODE ?= node
OBS := $(COMPOSE) -f compose.yaml -f compose.observability.yaml

.PHONY: help bootstrap up down dev dev-status test-dev observe test data-check seed test-backend test-agent test-frontend contracts eval rag-check agent-check agent-resume-check agent-leave-check agent-report-check n8n-workflow-check frontend-e2e evaluate evaluation-history security-check privacy-check recovery-check latency-benchmark observability-check benchmark smoke demo-reset k8s-demo k8s-smoke k8s-recovery-check k8s-down logs ps

help:
	@grep -E '^[a-z0-9-]+:.*?## ' $(MAKEFILE_LIST) | awk -F':.*?## ' '{printf "  %-16s %s\n", $$1, $$2}'

bootstrap: ## First run: secrets, build, start, models, n8n, seed, smoke test
	@bash scripts/bootstrap.sh

up: ## Start an already initialized environment
	@$(NODE) scripts/dev.mjs docker $(if $(filter 1,$(BUILD)),--build,)

dev: ## Prepare mixed execution: LOCAL=backend,frontend,ollama (choose host services; start them separately)
	@$(NODE) scripts/dev.mjs local --local "$(LOCAL)" $(if $(filter 1,$(BUILD)),--build,)

dev-status: ## Show selected execution mode and live Docker state
	@$(NODE) scripts/dev.mjs status

test-dev: ## Verify mode switching and document conflict protection without changing Docker
	@$(NODE) --test scripts/tests/dev.test.mjs scripts/tests/dev-n8n.test.mjs

down: ## Stop services, keep volumes
	@$(NODE) scripts/dev.mjs down

observe: ## Start with Jaeger, Prometheus and Grafana
	@$(OBS) up -d

test: contracts data-check test-backend test-agent test-frontend ## Run the regular (non live-AI) test suites

data-check: ## Verify the committed synthetic dataset is reproducible from the generator (seed 42)
	@python3 data/generator/generate.py --check

seed: ## Check that the demo dataset is loaded and the demo login works
	@bash scripts/seed-demo.sh

contracts: ## Validate OpenAPI, MCP tool contract and JSON Schemas
	@bash scripts/validate-contracts.sh

test-backend: ## Java unit + integration tests (Testcontainers)
	@cd backend && ./mvnw -B verify

test-agent: ## Python agent unit tests
	@cd agent-service && uv run --frozen pytest --cov=app --cov-report=term --cov-fail-under=75

test-frontend: ## Frontend typecheck, lint, unit tests, build (Node 24 container)
	@docker run --rm -v "$(CURDIR)/frontend:/app" -w /app -u "$$(id -u):$$(id -g)" -e HOME=/tmp node:24.22.3-alpine \
	  sh -c "npm ci --no-audit --no-fund && npm run typecheck && npm run lint && npm test && npm run build"

eval: ## Real AI evaluation (M3: same as `make benchmark`; recreates backend, pauses n8n, 1.5-3 h)
	@echo "make eval runs the M3 RAG benchmark: it recreates the backend container, stops n8n until it ends and"
	@echo "takes 1.5-3 h on CPU. Press Ctrl-C within 10 s to cancel."; sleep 10
	@bash scripts/benchmark.sh

benchmark: ## M3 RAG A/B/C benchmark: dense vs hybrid vs hybrid_rerank, real local models (1.5-3 h on CPU)
	@bash scripts/benchmark.sh $(ARGS)

rag-check: ## Live M2 RAG cases K01-K10 / S01-S05 with the real local models (slow on CPU)
	@bash scripts/rag-live-check.sh

agent-check: ## Live M4 HR agent + MCP delegation-token checks with the real local model (slow on CPU)
	@bash scripts/agent-live-check.sh

agent-resume-check: ## Live M4 crash -> lease recovery -> checkpoint resume check (kills agent-worker, ~4 min)
	@bash scripts/agent-resume-check.sh

agent-leave-check: ## Live M5 leave application: draft -> confirm -> manager decision, worker restarts (H02-H08)
	@bash scripts/agent-leave-check.sh

agent-report-check: ## Live M6 report: SQL metrics -> writer -> HITL approval -> PDF, n8n schedule (R01-R06)
	@bash scripts/agent-report-check.sh

n8n-workflow-check: ## Live M7 notifications: outbox -> n8n WF-01/WF-02 -> inbox, retry / DEAD_LETTER (N01-N11)
	@bash scripts/n8n-workflow-check.sh

frontend-e2e: ## Live M7 browser E2E (Playwright) against the running stack
	@bash scripts/frontend-e2e.sh

evaluate: ## M8 100-case evaluation (real local models) + docs/evaluation-report.md (recreates backend, 2-4 h)
	@bash scripts/evaluation.sh $(ARGS)

evaluation-history: ## Load an evaluation results file into GET /evaluation-runs history (default: the M8 run)
	@bash scripts/evaluation-history.sh $(ARGS)

security-check: ## M8 the 20 security cases S01-S20 (part of the evaluation set, ~25 min incl. two live scenarios)
	@bash scripts/evaluation.sh --only S01,S02,S03,S04,S05,S06,S07,S08,S09,S10,S11,S12,S13,S14,S15,S16,S17,S18,S19,S20 \
	  --out docs/evidence/m8/security-check.json

privacy-check: ## M8 scan logs / traces / metrics / operational tables for canaries, tokens, secrets, PII
	@bash scripts/privacy-check.sh

latency-benchmark: ## non-model latency targets (non-AI API, permission check, SSE, approval; ~2 min)
	@bash scripts/latency-benchmark.sh $(ARGS)

recovery-check: ## M8 lease recovery, outbox retry and 10x checkpoint resume (needs `make observe`, ~25 min)
	@bash scripts/recovery-check.sh $(ARGS)

observability-check: ## M8 traces Java/Python/MCP in Jaeger, Prometheus metrics, Grafana panels (needs `make observe`)
	@bash scripts/observability-check.sh

smoke: ## Quick check of all core services
	@bash scripts/smoke-test.sh

demo-reset: ## Delete demo data after explicit confirmation
	@bash scripts/reset-demo.sh

k8s-demo: ## M9 full stack on a local Kind cluster (stop compose first; http://localhost:3080)
	@bash scripts/k8s-demo.sh

k8s-smoke: ## M9 Kind readiness, edge, login and NetworkPolicy checks
	@bash scripts/k8s-smoke.sh

k8s-recovery-check: ## M9 pod recovery: lease recovery + 10x checkpoint resume (pod delete / SIGKILL, ~15 min)
	@bash scripts/k8s-recovery-check.sh $(ARGS)

k8s-down: ## Delete the Kind cluster and the external Ollama container (compose volumes are kept)
	@bash -c 'source scripts/lib.sh; source scripts/k8s-tools.sh; k8s_tools_install; kind delete cluster --name peoplemind; docker rm -f peoplemind-k8s-ollama >/dev/null 2>&1 || true'

logs: ## Follow service logs
	@$(COMPOSE) logs -f --tail=100

ps: ## Service status
	@$(COMPOSE) ps
