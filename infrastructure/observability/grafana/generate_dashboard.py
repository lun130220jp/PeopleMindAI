"""Generates grafana/dashboards/peoplemind-ai.json. Run: python3 generate_dashboard.py

Kept as code so every panel's PromQL is reviewable and the JSON is reproducible; the output is committed.
Only the spec label set (model, operation, status, error_code) is used in queries. Counters that only move on
incidents (denials, recoveries, delivery failures) use `or vector(0)`, so "no incident" shows a real 0 rather
than "No data".
"""

import json
from pathlib import Path

DS = {"type": "prometheus", "uid": "prometheus"}
panels: list[dict] = []
_y = 0


def _panel(kind: str, title: str, exprs: list[tuple[str, str]], w: int, h: int, x: int, unit: str = "short",
           description: str = "") -> dict:
    p = {
        "id": len(panels) + 1, "type": kind, "title": title, "description": description, "datasource": DS,
        "gridPos": {"x": x, "y": _y, "w": w, "h": h},
        "targets": [{"refId": chr(65 + i), "datasource": DS, "expr": e, "legendFormat": legend,
                     "instant": kind in ("stat", "table", "bargauge"), "range": kind == "timeseries"}
                    for i, (e, legend) in enumerate(exprs)],
        "fieldConfig": {"defaults": {"unit": unit}, "overrides": []},
        "options": {},
    }
    if kind == "stat":
        p["options"] = {"reduceOptions": {"calcs": ["lastNotNull"], "fields": "", "values": False},
                        "colorMode": "value", "graphMode": "none", "textMode": "value_and_name"}
    if kind == "timeseries":
        p["options"] = {"legend": {"displayMode": "table", "placement": "bottom", "calcs": ["lastNotNull", "max"]}}
    panels.append(p)
    return p


def row(title: str) -> None:
    global _y
    panels.append({"id": len(panels) + 1, "type": "row", "title": title, "collapsed": False,
                   "gridPos": {"x": 0, "y": _y, "w": 24, "h": 1}, "panels": []})
    _y += 1


def line(*specs: tuple) -> None:
    """One row of panels; each spec = (kind, title, exprs, width, unit[, description])."""
    global _y
    x, height = 0, 8
    for spec in specs:
        kind, title, exprs, w, unit = spec[:5]
        _panel(kind, title, exprs, w, 5 if kind == "stat" else height, x, unit, spec[5] if len(spec) > 5 else "")
        x += w
    _y += max(5 if s[0] == "stat" else height for s in specs)


def p95(metric: str, by: str) -> str:
    return f"histogram_quantile(0.95, sum by (le, {by}) (rate({metric}_bucket[$__rate_interval])))"


def mean(metric: str, by: str) -> str:
    """Mean since process start; rate()-based quantiles stay empty until a series has two samples in the window."""
    return f"sum by ({by}) ({metric}_sum) / sum by ({by}) ({metric}_count)"


row("Overview (counters since backend start)")
line(("stat", "AI requests", [("sum(ai_requests_total) or vector(0)", "total")], 4, "short"),
     ("stat", "AI request errors", [('sum(ai_requests_total{error_code!="NONE"}) or vector(0)', "errors")], 4, "short"),
     ("stat", "LLM input tokens", [("sum(llm_input_tokens_total) or vector(0)", "input")], 4, "short"),
     ("stat", "LLM output tokens", [("sum(llm_output_tokens_total) or vector(0)", "output")], 4, "short"),
     ("stat", "Estimated API cost", [("sum(llm_estimated_cost_usd_total) or vector(0)", "USD")], 4, "currencyUSD",
      "Cloud calls x versioned price table (model-prices.json). Local model API cost is 0; hardware cost is NOT_MEASURED."),
     ("stat", "Guardrail denials", [("sum(guardrail_denials_total) or vector(0)", "denied")], 4, "short"))

row("Requests and latency")
line(("timeseries", "AI requests / s by operation and status",
      [("sum by (operation, status) (rate(ai_requests_total[$__rate_interval]))", "{{operation}} {{status}}")], 12, "reqps"),
     ("timeseries", "AI request latency p95 (synchronous operations)",
      [(p95("ai_request_duration_seconds", "operation"), "p95 {{operation}}"),
       (mean("ai_request_duration_seconds", "operation"), "mean {{operation}}")], 12, "s",
      "Agent jobs are excluded: their wall-clock time includes human confirmation waits (see agent run duration)."))
line(("timeseries", "LLM call latency p95 by model",
      [(p95("llm_call_duration_seconds", "model, operation"), "p95 {{model}} {{operation}}"),
       (mean("llm_call_duration_seconds", "model, operation"), "mean {{model}} {{operation}}")], 12, "s"),
     ("timeseries", "LLM tokens / s by model",
      [("sum by (model) (rate(llm_input_tokens_total[$__rate_interval]))", "in {{model}}"),
       ("sum by (model) (rate(llm_output_tokens_total[$__rate_interval]))", "out {{model}}")], 12, "short"))

row("RAG")
line(("timeseries", "Retrieval latency p95",
      [(p95("rag_retrieval_duration_seconds", "operation"), "p95 {{operation}}"),
       (mean("rag_retrieval_duration_seconds", "operation"), "mean {{operation}}")], 8, "s"),
     ("timeseries", "Rerank latency p95",
      [(p95("rag_rerank_duration_seconds", "model, status"), "p95 {{model}} {{status}}"),
       (mean("rag_rerank_duration_seconds", "model, status"), "mean {{model}} {{status}}")], 8, "s"),
     ("table", "Errors by error_code",
      [('sum by (operation, error_code) (ai_requests_total{error_code!="NONE"}) or on() vector(0)', "")], 8, "short"))

row("Agents, tools and guardrails")
line(("table", "Agent jobs by type and outcome",
      [("sum by (operation, status, error_code) (agent_jobs_total)", "")], 8, "short"),
     ("timeseries", "Agent run duration p95 (worker claim -> run end)",
      [(p95("agent_job_duration_seconds", "operation, status"), "p95 {{operation}} {{status}}"),
       (mean("agent_job_duration_seconds", "operation, status"), "mean {{operation}} {{status}}")], 8, "s"),
     ("table", "MCP tool calls by tool and outcome",
      [("sum by (operation, status, error_code) (agent_tool_calls_total)", "")], 8, "short"))
line(("table", "Guardrail denials by operation and error_code",
      [("sum by (operation, error_code) (guardrail_denials_total) or on() vector(0)", "")], 8, "short"),
     ("table", "Job recovery (expired leases)",
      [("sum by (operation, status, error_code) (job_recovery_total) or on() vector(0)", "")], 8, "short"),
     ("table", "Workflow (n8n) delivery failures",
      [("sum by (operation, status, error_code) (workflow_delivery_failures_total) or on() vector(0)", "")], 8, "short"))

dashboard = {
    "uid": "peoplemind-ai", "title": "PeopleMind AI", "tags": ["peoplemind", "m8"], "timezone": "browser",
    "schemaVersion": 41, "version": 1, "editable": False, "refresh": "30s",
    "time": {"from": "now-6h", "to": "now"}, "panels": panels, "templating": {"list": []}, "annotations": {"list": []},
}
out = Path(__file__).parent / "dashboards" / "peoplemind-ai.json"
out.write_text(json.dumps(dashboard, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
print(f"wrote {out} with {sum(1 for p in panels if p['type'] != 'row')} panels")
