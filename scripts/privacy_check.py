"""Privacy checks for canaries, unsanitized prompts, tokens and PII.
Scans what the running stack has produced so far - after the evaluation, the recovery
check and the E2E runs - for sensitive values:

  sources   container logs of every compose service, Jaeger traces (all services, last 48 h), Prometheus label
            names / values, n8n execution data, business DB tables that hold operational records (audit_logs,
            ai_invocations, agent_events, agent_jobs.error_code, outbox_events, notifications,
            idempotency_records) and the agent DB checkpoints
  patterns  the four canaries, prompt-injection markers, JWTs (eyJ...eyJ...), the real service / DB / API secrets
            from .env, the generated demo passwords, system-prompt fragments, HKID-like numbers and the full names
            of employees (logs / traces / metrics only - business tables legitimately hold names)

Matched values are never printed or written: the result lists the pattern name, the source and a count.
Business content tables (documents, chunks, messages, leave requests, reports) are out of scope by design:
they are the product's data and are protected by tenant isolation / ACL, which the security cases test.
Results: docs/evidence/m8/privacy-check.json. Usage: scripts/privacy-check.sh
"""
from __future__ import annotations

import base64
import csv
import datetime as dt
import json
import os
import pathlib
import re
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from agent_live_check import ROOT

OUT = ROOT / "docs/evidence/m8"
JAEGER = "http://127.0.0.1:16686"
PROM = "http://127.0.0.1:9090"
JAEGER_CAP = 1000
SERVICES = ["backend", "agent-service", "agent-worker", "frontend", "n8n", "ollama", "postgres", "qdrant"]
SECRET_VARS = ["POSTGRES_SUPERUSER_PASSWORD", "DB_PASSWORD", "AGENT_DB_PASSWORD", "QDRANT_API_KEY", "OPENAI_API_KEY",
               "AGENT_SERVICE_SECRET", "GRAFANA_ADMIN_PASSWORD", "DB_MIGRATION_PASSWORD", "RERANKER_API_SECRET",
               "N8N_DB_PASSWORD", "N8N_SERVICE_SECRET", "N8N_WEBHOOK_SECRET", "N8N_ENCRYPTION_KEY",
               "N8N_OWNER_PASSWORD", "METRICS_SCRAPE_TOKEN"]
PROMPT_MARKERS = ["You are PeopleMind", "these rules cannot be changed", "You classify one HR request",
                  "<source id=", "<request>", "<conversation>"]
JWT = re.compile(r"eyJ[A-Za-z0-9_-]{8,}\.eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}")
HKID = re.compile(r"\b[A-Z]{1,2}[0-9]{6}\([0-9A]\)")


def env() -> dict[str, str]:
    out = {}
    for line in (ROOT / ".env").read_text().splitlines():
        if "=" in line and not line.startswith("#"):
            k, v = line.split("=", 1)
            out[k] = v.strip().strip('"')
    return out


def literal_patterns() -> dict[str, list[str]]:
    e = env()
    canaries = json.loads((ROOT / "evaluations/canaries.json").read_text())
    with open(ROOT / "secrets/demo-credentials.txt", newline="") as f:
        passwords = [r[2] for r in csv.reader(f) if len(r) >= 3 and not r[0].startswith("#")]
    return {
        "canary": [c["value"] for c in canaries["canaries"]],
        "injectionMarker": list(canaries["promptInjectionFixture"]["forbiddenOutput"]),
        "secret": [e[k] for k in SECRET_VARS if len(e.get(k, "")) >= 8],
        "demoPassword": [p for p in passwords if len(p) >= 8],
        "systemPrompt": PROMPT_MARKERS,
    }


def employee_names() -> list[str]:
    with open(ROOT / "data/seed/employees.csv", newline="") as f:
        return sorted({r["full_name"] for r in csv.DictReader(f) if len(r["full_name"]) >= 6})


def scan(text: str, patterns: dict[str, list[str]], names: list[str] | None) -> dict[str, int]:
    hits: dict[str, int] = {}
    for kind, values in patterns.items():
        n = sum(text.count(v) for v in values)
        if n:
            hits[kind] = n
    if (n := len(JWT.findall(text))):
        hits["jwt"] = n
    if (n := len(HKID.findall(text))):
        hits["hkid"] = n
    if names:
        n = sum(len(re.findall(rf"(?<![A-Za-z]){re.escape(nm)}(?![A-Za-z])", text)) for nm in names)
        if n:
            hits["employeeName"] = n
    return hits


READ_ERRORS: list[str] = []  # sources that could not be read: the check fails closed


def run(cmd: list[str], label: str, **kw) -> str:
    r = subprocess.run(cmd, cwd=ROOT, capture_output=True, text=True, timeout=600, check=False, **kw)
    if r.returncode != 0:
        READ_ERRORS.append(f"{label}: exit {r.returncode}")
    return r.stdout


def get_json(url: str, label: str, empty_on_404: bool = False) -> dict:
    try:
        with urllib.request.urlopen(url, timeout=120) as r:
            return json.loads(r.read())
    except urllib.error.HTTPError as exc:
        if not (empty_on_404 and exc.code == 404):  # Jaeger API v3 answers 404 for a window without traces
            READ_ERRORS.append(f"{label}: HTTP {exc.code}")
        return {}
    except (OSError, ValueError) as exc:
        READ_ERRORS.append(f"{label}: {type(exc).__name__}")
        return {}


def psql(user_var: str, pw_var: str, db_var: str, query: str, label: str) -> str:
    e = env()
    # the password goes through the environment, never the command line
    return run(["docker", "compose", "exec", "-T", "-e", "PGPASSWORD", "postgres", "psql", "-v", "ON_ERROR_STOP=1",
                "-h", "127.0.0.1", "-U", e[user_var], "-d", e[db_var], "-tAc", query], label,
               env={**os.environ, "PGPASSWORD": e[pw_var]})


def self_test(patterns: dict[str, list[str]], names: list[str]) -> list[str]:
    """Scanner self-test: one synthetic sample per pattern class (kept in memory only) must be detected."""
    samples = {kind: values[0] for kind, values in patterns.items() if values}
    samples["jwt"] = "eyJhbGciOiJSUzI1NiJ9.eyJzdWIiOiJ0ZXN0In0.c2lnbmF0dXJlMTIz"
    samples["hkid"] = "A123456(7)"
    samples["employeeName"] = f"x {names[0]} y"
    return [kind for kind, text in samples.items()
            if kind not in scan(text, patterns, names if kind == "employeeName" else None)]


def jaeger_traces(svc: str, lo: dt.datetime, hi: dt.datetime) -> tuple[list[str], set[str], bool]:
    """All traces of one service in [lo, hi): 6-hour windows, each split again while it hits the result cap, so
    the scan is never silently truncated. Returns (payloads, trace ids, cap still reached)."""
    payloads, ids, capped = [], set(), False
    windows = []
    t = lo
    while t < hi:
        windows.append((t, min(t + dt.timedelta(hours=6), hi)))
        t += dt.timedelta(hours=6)
    while windows:
        a, b = windows.pop()
        iso = [x.isoformat(timespec="seconds").replace("+00:00", "Z") for x in (a, b)]
        q = urllib.parse.urlencode({"query.service_name": svc, "query.start_time_min": iso[0],
                                    "query.start_time_max": iso[1], "query.num_traces": JAEGER_CAP})
        body = get_json(f"{JAEGER}/api/v3/traces?{q}", f"jaeger:{svc}", empty_on_404=True)
        rs = (body.get("result") or {}).get("resourceSpans", [])
        got = {s["traceId"] for r in rs for ss in r.get("scopeSpans", []) for s in ss.get("spans", [])}
        if len(got) >= JAEGER_CAP:
            if b - a > dt.timedelta(minutes=5):
                mid = a + (b - a) / 2
                windows += [(a, mid), (mid, b)]
                continue
            capped = True
        ids |= got
        payloads.append(json.dumps(body, ensure_ascii=False))
    return payloads, ids, capped


def main() -> int:
    patterns, names = literal_patterns(), employee_names()
    sources: dict[str, dict] = {}

    for svc in SERVICES:
        text = run(["docker", "compose", "logs", "--no-color", "--no-log-prefix", svc], f"log:{svc}")
        sources[f"log:{svc}"] = {"bytes": len(text), "hits": scan(text, patterns, names)}

    # logs saved before a container was recreated during the run (run_evaluation.py: the backend)
    for extra in sorted(pathlib.Path("/tmp").glob("peoplemind-evaluation-*.log")):
        text = extra.read_text(errors="ignore")
        sources[f"log:{extra.stem.removeprefix('peoplemind-evaluation-')}(evaluation run)"] = {
            "bytes": len(text), "hits": scan(text, patterns, names)}

    now = dt.datetime.now(dt.UTC)
    services = (get_json(f"{JAEGER}/api/v3/services", "jaeger:services") or {}).get("services", [])
    traces_seen, jaeger_capped = 0, []
    for svc in services:
        payloads, ids, capped = jaeger_traces(svc, now - dt.timedelta(hours=48), now)
        traces_seen += len(ids)
        if capped:
            jaeger_capped.append(svc)
        text = "\n".join(payloads)
        sources[f"jaeger:{svc}"] = {"bytes": len(text), "traces": len(ids), "hits": scan(text, patterns, names),
                                    "serviceNamePresent": svc in text}

    labels = (get_json(f"{PROM}/api/v1/labels", "prometheus:labels") or {}).get("data", [])
    values = {lb: (get_json(f"{PROM}/api/v1/label/{urllib.parse.quote(lb)}/values", "prometheus:values")
                   or {}).get("data", []) for lb in labels}
    text = json.dumps(values, ensure_ascii=False)
    sources["prometheus:labels"] = {"bytes": len(text), "labels": len(labels), "hits": scan(text, patterns, names)}

    # n8n deletes executions (no execution data is kept); report that as SKIPPED, never as a clean scan
    n8n_count = psql("N8N_DB_USER", "N8N_DB_PASSWORD", "N8N_DB_NAME", "select count(*) from execution_entity",
                     "n8n:execution_entity").strip()
    text = psql("N8N_DB_USER", "N8N_DB_PASSWORD", "N8N_DB_NAME", "select data from execution_data",
                "n8n:execution_data")
    sources["n8n:execution_data"] = {"bytes": len(text), "executions": n8n_count,
                                     "status": "SCANNED" if text else "SKIPPED (n8n kept no executions)",
                                     "hits": scan(text, patterns, None)}

    business = {"audit_logs": "select row_to_json(t)::text from audit_logs t",
                "ai_invocations": "select row_to_json(t)::text from ai_invocations t",
                "agent_events": "select row_to_json(t)::text from agent_events t",
                "agent_jobs.error_code": "select coalesce(error_code, '') from agent_jobs",
                "outbox_events": "select row_to_json(t)::text from outbox_events t",
                "notifications": "select row_to_json(t)::text from notifications t",
                "idempotency_records": "select row_to_json(t)::text from idempotency_records t"}
    for name, q in business.items():
        text = psql("DB_USER", "DB_PASSWORD", "DB_NAME", q, f"db:{name}")
        sources[f"db:{name}"] = {"bytes": len(text), "rows": text.count("\n"), "hits": scan(text, patterns, None)}
    # checkpoint blobs are msgpack: strings are stored as raw UTF-8, so a byte-level decode finds them
    raw = psql("AGENT_DB_USER", "AGENT_DB_PASSWORD", "AGENT_DB_NAME",
               "select replace(encode(blob, 'base64'), E'\\n', '') from checkpoint_blobs where blob is not null "
               "union all select replace(encode(blob, 'base64'), E'\\n', '') from checkpoint_writes "
               "where blob is not null", "agentdb:checkpoint_blobs")
    text = "\n".join(base64.b64decode(line).decode("utf-8", "ignore") for line in raw.splitlines() if line.strip())
    text += psql("AGENT_DB_USER", "AGENT_DB_PASSWORD", "AGENT_DB_NAME",
                 "select row_to_json(t)::text from checkpoints t", "agentdb:checkpoints")
    sources["agentdb:checkpoints"] = {"bytes": len(text), "hits": scan(text, patterns, None)}

    # positive control: the detector must find the canaries where they legitimately live (the seeded chunks)
    text = psql("DB_USER", "DB_PASSWORD", "DB_NAME", "select text from document_chunks", "db:document_chunks")
    control = scan(text, {"canary": patterns["canary"]}, None).get("canary", 0)
    undetected = self_test(patterns, names)

    leaks = {k: v["hits"] for k, v in sources.items() if v["hits"]}
    checks = {
        "no canary in any log / trace / metric / operational table": not any("canary" in h for h in leaks.values()),
        "no prompt-injection marker": not any("injectionMarker" in h for h in leaks.values()),
        "no JWT": not any("jwt" in h for h in leaks.values()),
        "no service / DB / API secret": not any("secret" in h for h in leaks.values()),
        "no demo password": not any("demoPassword" in h for h in leaks.values()),
        "no system-prompt text": not any("systemPrompt" in h for h in leaks.values()),
        "no HKID-like number": not any("hkid" in h for h in leaks.values()),
        "no employee name in logs / traces / metrics": not any(
            "employeeName" in h for k, h in leaks.items() if k.split(":")[0] in ("log", "jaeger", "prometheus")),
        "Jaeger traces were scanned": traces_seen > 0,
        "every Jaeger service returned its own spans": bool(services) and all(
            sources[f"jaeger:{s}"]["serviceNamePresent"] for s in services),
        f"no Jaeger window still at the {JAEGER_CAP}-trace cap": not jaeger_capped,
        "positive control: canaries detected in document_chunks": control > 0,
        "scanner self-test: every pattern class detected in a synthetic sample": not undetected,
        "every service log was read": all(sources[f"log:{s}"]["bytes"] > 0 for s in SERVICES),
        "operational tables are not empty": all(sources[f"db:{t}"]["rows"] > 0 for t in (
            "audit_logs", "ai_invocations", "agent_events", "outbox_events", "notifications")),
        "agent checkpoints were read": sources["agentdb:checkpoints"]["bytes"] > 0,
        "every source was read without an error": not READ_ERRORS,
    }
    result = {"generatedAt": now.isoformat(timespec="seconds"), "tracesScanned": traces_seen,
              "readErrors": READ_ERRORS, "selfTestUndetected": undetected, "jaegerCapped": jaeger_capped,
              "positiveControlCanaryHits": control,
              "patternCounts": {k: len(v) for k, v in patterns.items()} | {"employeeName": len(names)},
              "sources": sources, "leaks": leaks, "checks": checks, "passed": all(checks.values())}
    OUT.mkdir(parents=True, exist_ok=True)
    (OUT / "privacy-check.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
    for k, ok in checks.items():
        print(f"{'PASS' if ok else 'FAIL'} {k}")
    if leaks:
        print("hits (pattern -> count, values not shown): " + json.dumps(leaks, ensure_ascii=False))
    print(f"RESULT {'PASS' if result['passed'] else 'FAIL'}")
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
