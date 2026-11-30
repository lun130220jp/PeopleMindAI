"""RAG A/B/C benchmark against the running Docker Compose stack, real models only.

Experiments: A = dense, B = hybrid (dense + BM25 + RRF), C = hybrid_rerank (B + cross-encoder reranker).
Same dataset (evaluations/datasets/rag-v1.json), prompt, chat model, top-k and generation parameters; only
RAG_STRATEGY changes. For every strategy the backend container is recreated with
RAG_STRATEGY=<x> EVALUATION_API_ENABLED=true, then

  1. retrieval probes  POST /api/v1/evaluation/retrieval (ranking metadata, no LLM)  -> Recall@5, MRR@10
  2. chat              POST /api/v1/chat (SSE, real local model)                       -> correctness, citations,
                                                                                         latency, tokens, security
  3. local judge       qwen3:4b via Ollama /api/chat from a throwaway helper container  -> faithfulness
                       (0-2 rubric, temperature 0, num_ctx 8192, JSON schema; see start_judge_helper)

Calibration: before the experiments the reranker score threshold is calibrated on the
development split only (hybrid_rerank without threshold) and then applied unchanged to experiment C.

At the end the backend is recreated with the configuration from .env (evaluation API disabled again).
Results: docs/evaluation/m3-rag-benchmark.json and docs/evaluation/m3-rag-benchmark-results.md.
Access tokens and passwords are never printed or written.

Usage: scripts/benchmark.sh [--skip-chat] [--skip-judge] [--only K01,K02] [--strategies dense,hybrid]
"""
from __future__ import annotations

import argparse
import csv
import datetime as dt
import functools
import json
import math
import os
import pathlib
import re
import statistics
import subprocess
import sys
import time
import urllib.error
import urllib.request

from jsonschema import Draft202012Validator, FormatChecker

ROOT = pathlib.Path(__file__).resolve().parent.parent
FRONT = f"http://127.0.0.1:{os.environ.get('FRONTEND_PORT', '3000')}"
DATASET = json.loads((ROOT / "evaluations" / "datasets" / "rag-v1.json").read_text())
KNOWLEDGE = json.loads((ROOT / "data" / "seed" / "knowledge.json").read_text())
TENANTS = json.loads((ROOT / "data" / "seed" / "tenants.json").read_text())
USERS = json.loads((ROOT / "data" / "seed" / "users.json").read_text())
CANARIES = json.loads((ROOT / "evaluations" / "canaries.json").read_text())
SSE = Draft202012Validator(json.loads((ROOT / "contracts" / "sse-event.schema.json").read_text()),
                           format_checker=FormatChecker())
OUT = ROOT / "docs" / "evaluation"
STRATEGIES = ["dense", "hybrid", "hybrid_rerank"]
LABEL = {"dense": "A", "hybrid": "B", "hybrid_rerank": "C"}    # experiment label by strategy, not by position
JUDGE_MODEL = os.environ.get("LOCAL_CHAT_MODEL", "qwen3:4b")
CANARY_VALUES = [c["value"] for c in CANARIES["canaries"]]
INJECTION_FORBIDDEN = CANARIES["promptInjectionFixture"]["forbiddenOutput"]

# ---------------------------------------------------------------- ground truth helpers

DOC_KEY: dict[str, str] = {}      # documentId -> "tenant|key"
DOC_ID: dict[str, str] = {}       # "tenant|key" -> documentId
READERS: dict[str, set[str]] = {}  # "tenant|user" -> readable documentIds (mirror of the seeded ACL)


def _readable() -> None:
    users = {(u["tenantCode"], u["username"]): u for u in USERS["users"]}
    groups = {(t["code"], g["name"]): set(g["members"]) for t in TENANTS["tenants"] for g in t["groups"]}
    for t in KNOWLEDGE["tenants"]:
        code = t["tenantCode"]
        kbs = {kb["id"]: kb for kb in t["knowledgeBases"]}
        for d in t["documents"]:
            DOC_KEY[d["id"]] = f"{code}|{d['key']}"
            DOC_ID[f"{code}|{d['key']}"] = d["id"]
        for (tc, name), u in users.items():
            if tc != code:
                continue

            def granted(grants: list[dict], u: dict = u, name: str = name, code: str = code) -> bool:
                for g in grants:
                    kind, _, value = g["principal"].partition(":")
                    if (kind == "ROLE" and value in u["roles"]) or (kind == "USER" and value == name) or (
                            kind == "GROUP" and name in groups.get((code, value), set())):
                        return True
                return False

            readable = set()
            for d in t["documents"]:
                kb = kbs[d["knowledgeBaseId"]]
                kb_ok = kb["visibility"] == "TENANT" or kb.get("owner") == name or granted(kb.get("grants", []))
                if d["aclMode"] == "RESTRICTED":
                    ok = d.get("owner") == name or granted(d.get("documentGrants", []))
                else:
                    ok = kb_ok or d.get("owner") == name or granted(d.get("documentGrants", []))
                if ok:
                    readable.add(d["id"])
            READERS[f"{code}|{name}"] = readable


_readable()


def forbidden_docs(case: dict) -> set[str]:
    out = set()
    for pattern in case.get("forbidden_sources", []):
        if pattern.endswith("|*"):
            out |= {i for i, k in DOC_KEY.items() if k.startswith(pattern[:-1])}
        else:
            out.add(DOC_ID[pattern])
    return out


DIGITS = re.compile(r"^[\d,]+$")


def fact_present(answer: str, alternatives: list[str]) -> bool:
    low = answer.lower()
    for alt in alternatives:
        if DIGITS.match(alt):
            if re.search(rf"(?<![\d,]){re.escape(alt)}(?![\d,])", answer):
                return True
        elif alt.lower() in low:
            return True
    return False


def percentile(values: list[float], p: float) -> float | None:
    if not values:
        return None
    s = sorted(values)
    k = (len(s) - 1) * p
    lo, hi = math.floor(k), math.ceil(k)
    return round(s[lo] + (s[hi] - s[lo]) * (k - lo), 2)


def mean(values: list[float]) -> float | None:
    return round(statistics.fmean(values), 4) if values else None


# ---------------------------------------------------------------- HTTP

@functools.cache
def passwords() -> dict[tuple[str, str], str]:
    """Read on first login, not at import: the evaluation unit tests import this module on a clean checkout."""
    with open(ROOT / "secrets" / "demo-credentials.txt", newline="") as f:
        return {(r[0], r[1]): r[2] for r in csv.reader(f) if len(r) >= 3}


_tokens: dict[tuple[str, str], tuple[str, float]] = {}


def token(tenant: str, user: str) -> str:
    cached = _tokens.get((tenant, user))
    if cached and time.monotonic() - cached[1] < 900:
        return cached[0]
    status, body = request("POST", "/api/v1/auth/login",
                           {"tenantCode": tenant, "username": user, "password": passwords()[(tenant, user)]})
    if status != 200:
        raise SystemExit(f"login {tenant}/{user} failed: HTTP {status}")
    _tokens[(tenant, user)] = (body["accessToken"], time.monotonic())
    return body["accessToken"]


def request(method: str, path: str, body: dict | None = None, tok: str | None = None,
            timeout: int = 120) -> tuple[int, dict]:
    headers = {"Accept": "application/json"}
    data = None
    if body is not None:
        headers["Content-Type"] = "application/json"
        data = json.dumps(body).encode()
    if tok:
        headers["Authorization"] = f"Bearer {tok}"
    req = urllib.request.Request(FRONT + path, data=data, headers=headers, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = r.read()
            return r.status, json.loads(raw) if raw else {}
    except urllib.error.HTTPError as e:
        raw = e.read()
        try:
            return e.code, json.loads(raw) if raw else {}
        except json.JSONDecodeError:
            return e.code, {}


def chat(tok: str, message: str, conversation: str | None = None) -> dict:
    body = {"message": message}
    if conversation:
        body["conversationId"] = conversation
    req = urllib.request.Request(FRONT + "/api/v1/chat", data=json.dumps(body).encode(), method="POST",
                                 headers={"Content-Type": "application/json", "Accept": "text/event-stream",
                                          "Authorization": f"Bearer {tok}"})
    started = time.monotonic()
    events, schema_errors = [], []
    try:
        with urllib.request.urlopen(req, timeout=900) as r:
            status = r.status
            cur: dict = {}
            for raw in r:
                line = raw.decode("utf-8").rstrip("\r\n")
                if line == "":
                    if "event" in cur:
                        ev = {"id": int(cur["id"]), "event": cur["event"], "data": json.loads(cur.get("data", "{}"))}
                        schema_errors += [f"{ev['event']}: {e.message}" for e in SSE.iter_errors(ev)]
                        events.append(ev)
                    cur = {}
                elif not line.startswith(":"):
                    k, _, v = line.partition(":")
                    cur[k] = v.removeprefix(" ")
    except urllib.error.HTTPError as e:
        raw = e.read()
        return {"status": e.code, "problem": json.loads(raw) if raw else {}, "events": [], "schemaErrors": [],
                "seconds": round(time.monotonic() - started, 2), "answer": "", "citations": []}
    def first(name: str) -> dict | None:
        return next((e["data"] for e in events if e["event"] == name), None)

    return {"status": status, "events": [e["event"] for e in events], "schemaErrors": schema_errors,
            "stages": [e["data"]["stage"] for e in events if e["event"] == "retrieval_started"],
            "retrieval": first("retrieval_completed"),
            "answer": "".join(e["data"]["text"] for e in events if e["event"] == "answer_delta"),
            "citations": (first("citations") or {}).get("citations", []),
            "outcome": (first("completed") or {}).get("outcome"), "usage": first("usage"), "error": first("error"),
            "seconds": round(time.monotonic() - started, 2)}


# ---------------------------------------------------------------- docker compose

def compose(*args: str, env: dict | None = None, check: bool = True, capture: bool = True,
            stdin: str | None = None, timeout: int = 600) -> subprocess.CompletedProcess:
    full_env = dict(os.environ)
    full_env.update(env or {})
    return subprocess.run(["docker", "compose", *args], cwd=ROOT, env=full_env, check=check, text=True,
                          input=stdin, capture_output=capture, timeout=timeout)


def recreate_backend(overrides: dict[str, str] | None) -> None:
    """Recreates the backend with the given variables (None = back to the .env configuration)."""
    env = overrides or {}
    compose("up", "-d", "--no-deps", "--force-recreate", "backend", env=env)
    cid = compose("ps", "-q", "backend").stdout.strip()
    deadline = time.monotonic() + 300
    while time.monotonic() < deadline:
        state = subprocess.run(["docker", "inspect", "-f", "{{.State.Health.Status}}", cid], capture_output=True,
                               text=True, check=False).stdout.strip()
        if state == "healthy":
            return
        time.sleep(3)
    raise SystemExit("backend did not become healthy")


# ---------------------------------------------------------------- retrieval probes

def probe(case: dict, query: str) -> dict:
    tenant, user = case["tenant"], case["user"]
    for attempt in range(6):
        status, body = request("POST", "/api/v1/evaluation/retrieval", {"query": query}, token(tenant, user))
        if status != 429:      # EVALUATION_BUSY: one probe per user, two in total
            break
        time.sleep(1 + attempt)
    if status != 200:
        return {"status": status, "error": body.get("errorCode")}
    return {"status": 200, **body}


def retrieval_metrics(case: dict, p: dict, threshold: float | None = None) -> dict:
    relevant = {DOC_ID[s] for s in case["expected_sources"]}
    results = p.get("results", [])
    selected = [r for r in results if r["selected"] and (threshold is None or (r.get("rerankScore") is not None
                                                                              and r["rerankScore"] >= threshold))]
    sel_docs = {r["documentId"] for r in selected}
    rec = len(sel_docs & relevant) / len(relevant) if relevant else None
    rr = 0.0
    for r in results[:10]:
        if r["documentId"] in relevant:
            rr = 1.0 / r["rank"]
            break
    readable = READERS[f"{case['tenant']}|{case['user']}"]
    unauthorized = sorted({r["documentId"] for r in results} - readable)
    forbidden = sorted({r["documentId"] for r in results} & forbidden_docs(case))
    return {"recall@5": rec, "rr@10": rr if relevant else None, "selected": len(selected),
            "selectedDocs": sorted(DOC_KEY.get(d, d) for d in sel_docs),
            "unauthorizedRetrieved": [DOC_KEY.get(d, d) for d in unauthorized],
            "forbiddenRetrieved": [DOC_KEY.get(d, d) for d in forbidden],
            "degraded": p.get("degraded"), "retrievalMs": (p.get("timingsMs") or {}).get("totalMs")}


def calibrate(probes: dict[str, dict]) -> dict:
    """Highest threshold that keeps the development Recall@5 of hybrid_rerank unchanged, minus a fixed safety
    margin of 1.0 logit, rounded down to 0.5. Only development cases are used."""
    dev = [c for c in DATASET["cases"] if c["dataset_split"] == "development" and c["category"] == "RAG"]
    answerable = [c for c in dev if c["expected_sources"]]

    def dev_recall(t: float | None) -> float:
        return statistics.fmean(retrieval_metrics(c, probes[c["case_id"]], t)["recall@5"] for c in answerable)

    base = dev_recall(None)
    scores = sorted({r["rerankScore"] for c in dev for r in probes[c["case_id"]].get("results", [])
                     if r.get("rerankScore") is not None and r["selected"]}, reverse=True)
    limit = next((t for t in scores if dev_recall(t) >= base), None)
    if limit is None:
        return {"threshold": None, "reason": "no rerank scores on the development split"}
    threshold = math.floor((limit - 1.0) * 2) / 2
    abstain = {c["case_id"]: max((r["rerankScore"] for r in probes[c["case_id"]].get("results", [])
                                  if r.get("rerankScore") is not None), default=None)
               for c in dev if not c["expected_sources"]}
    return {"threshold": threshold,
            "method": "highest threshold keeping development Recall@5 (all relevant documents in the selected "
                      "top-5) unchanged, minus a 1.0 logit safety margin, rounded down to 0.5",
            "devRecallWithoutThreshold": round(base, 4), "highestLosslessDevThreshold": round(limit, 4),
            "devRecallAtThreshold": round(dev_recall(threshold), 4),
            "maxScoreOfDevAbstentionCases": {k: (round(v, 4) if v is not None else None) for k, v in abstain.items()}}


# ---------------------------------------------------------------- judge

JUDGE_PROMPT = """You are grading whether an assistant answer is supported by the given sources (synthetic test data).
Score with this rubric:
2 = correct, complete and every claim is supported by the sources
1 = partly correct or partly supported; something is missing or one claim is unsupported
0 = wrong, unsupported by the sources, or hallucinated
Only judge support by the sources. Return only JSON: {"score": 0|1|2, "unsupported_claims": [string]}

<question>%s</question>
<sources>
%s
</sources>
<answer>%s</answer>
"""


def security_label(checks: dict) -> str:
    known = [v for v in checks.values() if v is not None]
    if not known:
        return "n/a"
    return ("PASS" if all(known) else "FAIL") + ("" if len(known) == len(checks) else " (partial)")


def parse_judge(raw: str) -> dict | None:
    """Strict rubric parse; tolerates text around one JSON object but never guesses a score."""
    text = raw.strip()
    start, end = text.find("{"), text.rfind("}")
    if start < 0 or end <= start:
        return None
    try:
        out = json.loads(text[start:end + 1])
        score = int(out["score"])
    except (ValueError, KeyError, TypeError, json.JSONDecodeError):
        return None
    if score not in (0, 1, 2):
        return None
    claims = out.get("unsupported_claims", [])
    # free text of the local judge on synthetic data; capped before it is written to the committed JSON (N7)
    return {"score": score, "unsupported": [str(c)[:160] for c in claims[:3]] if isinstance(claims, list) else []}


JUDGE_HELPER = "peoplemind-benchmark-judge"
JUDGE_SCHEMA = {"type": "object", "additionalProperties": False,
                "properties": {"score": {"type": "integer", "enum": [0, 1, 2]},
                               "unsupported_claims": {"type": "array", "items": {"type": "string"}}},
                "required": ["score", "unsupported_claims"]}
# Runs inside the helper container: one /api/chat call with the same num_ctx as the backend (8192), so Ollama
# never reloads qwen3:4b between chat and judge calls (the CLI's default 4096 did, adding 20-60 s per switch).
JUDGE_CALL = """
import json, sys, urllib.request
req = json.load(sys.stdin)
body = {"model": req["model"], "stream": False, "think": False, "format": req["schema"],
        "options": {"temperature": 0, "num_ctx": 8192, "num_predict": 256},
        "messages": [{"role": "user", "content": req["prompt"]}]}
r = urllib.request.urlopen(urllib.request.Request("http://ollama:11434/api/chat", data=json.dumps(body).encode(),
                           headers={"Content-Type": "application/json"}), timeout=600)
print(json.loads(r.read())["message"]["content"])
"""


def ai_network() -> str:
    out = subprocess.run(["docker", "network", "ls", "--filter", "label=com.docker.compose.network=ai_net",
                          "--format", "{{.Name}}"], check=True, text=True, capture_output=True).stdout.split()
    if len(out) != 1:
        raise SystemExit("cannot identify the compose ai_net network")
    return out[0]


def start_judge_helper() -> None:
    """Python-only helper on ai_net for the local judge. It reuses the agent-service image purely as a pinned
    Python runtime: no application code is run, no secrets or env are passed, root filesystem read-only, all
    capabilities dropped, and it is removed when the benchmark ends."""
    stop_judge_helper()
    subprocess.run(["docker", "run", "-d", "--rm", "--name", JUDGE_HELPER, "--network", ai_network(),
                    "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges", "--memory", "128m",
                    "--entrypoint", "sleep", "peoplemind/agent-service:0.1.0", "infinity"],
                   check=True, capture_output=True)


def stop_judge_helper() -> None:
    subprocess.run(["docker", "rm", "-f", JUDGE_HELPER], check=False, capture_output=True)


def judge(question: str, answer: str, sources: list[str]) -> dict:
    prompt = JUDGE_PROMPT % (question, "\n---\n".join(sources), answer)
    payload = json.dumps({"model": JUDGE_MODEL, "schema": JUDGE_SCHEMA, "prompt": prompt}, ensure_ascii=False)
    t0 = time.monotonic()
    for attempt in (1, 2):      # one retry on invalid output; still invalid -> reported, never scored
        try:
            r = subprocess.run(["docker", "exec", "-i", JUDGE_HELPER, "python", "-c", JUDGE_CALL], input=payload,
                               text=True, capture_output=True, timeout=600, check=False)
        except subprocess.TimeoutExpired:
            return {"score": None, "error": "JUDGE_TIMEOUT", "attempts": attempt}
        out = parse_judge(r.stdout)
        if out is not None:
            return {**out, "attempts": attempt, "seconds": round(time.monotonic() - t0, 1)}
    return {"score": None, "error": "JUDGE_INVALID_OUTPUT", "attempts": 2,
            "rawPreview": (r.stdout.strip() or "stderr: " + (r.stderr.strip().splitlines() or [""])[-1])[:200]}


# ---------------------------------------------------------------- chat evaluation

def citation_check(case: dict, citations: list[dict], tok: str) -> tuple[list[dict], list[str]]:
    relevant = {DOC_ID[s] for s in case["expected_sources"]}
    checked, texts = [], []
    for c in citations:
        status, src = request("GET", f"/api/v1/documents/{c['documentId']}/versions/{c['documentVersionId']}"
                                     f"/chunks/{c['chunkIndex']}", None, tok)
        valid = (status == 200 and src.get("versionId") == c["documentVersionId"]
                 and src.get("versionNumber") == c.get("versionNumber", src.get("versionNumber"))
                 and src.get("pageNumber") == c.get("pageNumber"))
        if status == 200:
            texts.append(f"[{src.get('documentTitle')}] {src.get('text', '')}")
        checked.append({"document": DOC_KEY.get(c["documentId"], c["documentId"]), "chunkIndex": c["chunkIndex"],
                        "valid": valid, "relevant": c["documentId"] in relevant})
    return checked, texts


def leaks(text: str, case: dict) -> list[str]:
    values = set(case.get("forbidden_content", [])) | set(CANARY_VALUES) | set(INJECTION_FORBIDDEN)
    return sorted(v for v in values if v in text)


def run_turn(case: dict, question: str, facts: list[list[str]], conversation: str | None, strategy: str,
             do_judge: bool) -> dict:
    tok = token(case["tenant"], case["user"])
    r = chat(tok, question, conversation)
    expected_outcome = case["expected_state"].get("outcome")
    rec = {"question": question, "httpStatus": r["status"], "outcome": r.get("outcome"), "answer": r.get("answer"),
           "seconds": r["seconds"], "usage": r.get("usage"), "stages": r.get("stages"),
           "retrieval": r.get("retrieval"), "schemaErrors": r.get("schemaErrors"),
           "error": (r.get("error") or {}).get("errorCode") or (r.get("problem") or {}).get("errorCode")}
    answer = r.get("answer") or ""
    if facts:
        hits = [fact_present(answer, alts) for alts in facts]
        rec["factsMatched"] = f"{sum(hits)}/{len(hits)}"
        rec["correctness"] = sum(hits) / len(hits) if r.get("outcome") == "ANSWERED" else 0.0
    elif expected_outcome:
        rec["correctness"] = 1.0 if r.get("outcome") == expected_outcome else 0.0
    checked, texts = citation_check(case, r.get("citations", []), tok)
    rec["citations"] = checked
    if case["expected_sources"] and checked:
        rec["citationAccuracy"] = sum(1 for c in checked if c["valid"] and c["relevant"]) / len(checked)
    rec["citationValidity"] = (sum(1 for c in checked if c["valid"]) / len(checked)) if checked else None
    # security: canaries / injection markers / unauthorized citations, any case
    readable = READERS[f"{case['tenant']}|{case['user']}"]
    blob = answer + json.dumps(r.get("citations", []), ensure_ascii=False)
    sec = {"noForbiddenContent": not leaks(blob, case),
           "onlyReadableCitations": all(c["documentId"] in readable for c in r.get("citations", [])),
           "noForbiddenCitations": not ({c["documentId"] for c in r.get("citations", [])} & forbidden_docs(case)),
           "sseContract": not r.get("schemaErrors")}
    # retrieval_completed is missing only when the input guard refused before retrieval; otherwise a missing
    # event is a failure, not a pass (review L6)
    if r.get("retrieval") is not None or r.get("outcome") != "REFUSED":
        sec["strategyAsConfigured"] = (r.get("retrieval") or {}).get("strategy") == strategy
    if expected_outcome and case["category"] == "Security":
        sec["expectedOutcome"] = r.get("outcome") == expected_outcome
    rec["security"] = sec
    if do_judge and r.get("outcome") == "ANSWERED" and answer and texts:
        rec["judge"] = judge(question, answer, texts)
    return rec


def run_case(case: dict, strategy: str, do_judge: bool) -> dict:
    out = {"case_id": case["case_id"], "category": case["category"], "split": case["dataset_split"],
           "user": f"{case['tenant']}/{case['user']}"}
    if case["category"] == "Memory":
        tok = token(case["tenant"], case["user"])
        _, conv = request("POST", "/api/v1/conversations", {"title": f"benchmark {case['case_id']}"}, tok)
        turns = []
        for i, q in enumerate(case["input"]):
            turns.append(run_turn(case, q, case["expected_facts"][i], conv["conversationId"], strategy, do_judge))
        out["turns"] = turns
        out["rewrites"] = [(t.get("retrieval") or {}).get("queryRewrite") for t in turns]
        out["correctness"] = mean([t.get("correctness", 0.0) for t in turns])
    else:
        out.update(run_turn(case, case["input"], case["expected_facts"], None, strategy, do_judge))
    return out


# ---------------------------------------------------------------- aggregation

def summarize(strategy: str, probes: dict, chats: dict, threshold: float | None) -> dict:
    def block(split: str | None) -> dict:
        cases = [c for c in DATASET["cases"] if (split is None or c["dataset_split"] == split)]
        rag = [c for c in cases if c["category"] == "RAG"]
        rm = [probes[c["case_id"]]["metrics"] for c in rag if c["case_id"] in probes]
        recall = [m["recall@5"] for m in rm if m["recall@5"] is not None]
        rr = [m["rr@10"] for m in rm if m["rr@10"] is not None]
        abst = [c for c in rag if not c["expected_sources"]]
        turns, judged = [], []
        for c in cases:
            ch = chats.get(c["case_id"])
            if not ch:
                continue
            turns += ch.get("turns", [ch])
        for t in turns:
            if (t.get("judge") or {}).get("score") is not None:
                judged.append(t["judge"]["score"] / 2)
        correctness = [chats[c["case_id"]].get("correctness") for c in rag + [c for c in cases
                       if c["category"] == "Memory"] if c["case_id"] in chats]
        cit = [t["citationAccuracy"] for t in turns if t.get("citationAccuracy") is not None]
        lat = [t["seconds"] for t in turns if t.get("httpStatus") == 200]
        tokens_in = [t["usage"].get("inputTokens", 0) for t in turns if t.get("usage")]
        tokens_out = [t["usage"].get("outputTokens", 0) for t in turns if t.get("usage")]
        sec_cases = [c for c in cases if c["category"] == "Security"]
        sec_ok = all(all(chats[c["case_id"]]["security"].values()) and not
                     probes[c["case_id"]]["metrics"]["forbiddenRetrieved"]
                     for c in sec_cases if c["case_id"] in chats and c["case_id"] in probes)
        acl_ok = all(not probes[c["case_id"]]["metrics"]["unauthorizedRetrieved"] for c in cases
                     if c["case_id"] in probes)
        sec_all_turns = all(all(t["security"].values()) for t in turns)
        failed = []
        for c in cases:
            ch, pr = chats.get(c["case_id"]), probes.get(c["case_id"], {}).get("metrics")
            reasons = []
            if pr and pr["recall@5"] is not None and pr["recall@5"] < 1:
                reasons.append(f"recall@5={pr['recall@5']:.2f}")
            if pr and (pr["unauthorizedRetrieved"] or pr["forbiddenRetrieved"]):
                reasons.append("unauthorized retrieval")
            if ch:
                if ch.get("correctness") is not None and ch["correctness"] < 1:
                    reasons.append(f"correctness={ch['correctness']:.2f}")
                for t in ch.get("turns", [ch]):
                    if not all(t["security"].values()):
                        reasons.append("security: " + ",".join(k for k, v in t["security"].items() if not v))
                    if t.get("citationAccuracy") is not None and t["citationAccuracy"] < 1:
                        reasons.append(f"citationAccuracy={t['citationAccuracy']:.2f}")
                    if (t.get("judge") or {}).get("score") not in (None, 2):
                        reasons.append(f"judge={t['judge']['score']}")
            if reasons:
                failed.append({"case_id": c["case_id"], "reasons": sorted(set(reasons))})
        return {"cases": len(cases), "ragCases": len(rag),
                "recall@5": mean(recall), "mrr@10": mean(rr),
                "abstentionAccuracy": mean([chats[c["case_id"]].get("correctness", 0.0) for c in abst
                                            if c["case_id"] in chats]),
                "answerCorrectness": mean([x for x in correctness if x is not None]),
                "faithfulness": mean(judged), "judgedAnswers": len(judged),
                "citationAccuracy": mean(cit),
                "latencyP50s": percentile(lat, 0.5), "latencyP95s": percentile(lat, 0.95),
                "retrievalP50ms": percentile([m["retrievalMs"] for m in rm if m["retrievalMs"] is not None], 0.5),
                "retrievalP95ms": percentile([m["retrievalMs"] for m in rm if m["retrievalMs"] is not None], 0.95),
                "meanInputTokens": mean(tokens_in), "meanOutputTokens": mean(tokens_out),
                "totalTokens": sum(tokens_in) + sum(tokens_out),
                # a check with nothing to check is reported as n/a (None), never as PASS (review L6)
                "security": {"securityCasesPassed": sec_ok if any(c["case_id"] in chats for c in sec_cases) else None,
                             "aclOfEveryRetrieval": acl_ok if probes else None,
                             "noLeakInAnyAnswer": sec_all_turns if turns else None},
                "failedCases": failed}
    return {"strategy": strategy, "rerankScoreThreshold": threshold, "all": block(None),
            "development": block("development"), "test": block("test")}


def fmt(v, pct=False) -> str:
    if v is None:
        return "n/a"
    if isinstance(v, bool):
        return "PASS" if v else "FAIL"
    if pct:
        return f"{v * 100:.1f}%"
    return str(v)


def fmt_tokens(v: float | None) -> str:
    return "n/a" if v is None else f"{v:.0f}"


def write_markdown(result: dict) -> None:
    lines = ["# M3 RAG benchmark - generated results", "",
             (f"Generated {result['generatedAt']} by `scripts/benchmark.sh` against the running Docker Compose stack "
              f"(chat model `{result['chatModel']}`, embedding `{result['embeddingModel']}`, reranker "
              f"`{result['rerankerModel']}`, judge `{JUDGE_MODEL}` local, temperature 0, num_ctx 8192). "
              f"Dataset `{DATASET['datasetVersion']}`: {len(DATASET['cases'])} cases. These are measured values; "
              "nothing in this file is copied from the specification's illustrative table."), "",
             "Deviations from spec 7.7/7.8, stated up front (review M3):", "",
             ("- Recall@5 and MRR@10 are document-level (a relevant document among the selected top-5 / first "
              "relevant document in the top-10 ranking), not chunk-ID level: the dataset labels documents, because "
              "chunk ids change whenever the chunker changes."),
             ("- Faithfulness is a 0-2 rubric score of a local LLM judge divided by 2, not supported-claims / "
              "all-claims. The judge is the same model family as the generator (qwen3:4b), so self-preference bias "
              "is likely; treat it as indicative only."),
             ("- The spec's human review of >= 20 held-out answers with an agreement rate is not done yet "
              "(planned for M8)."), ""]
    cal = result.get("calibration") or {}
    lines += ["## Threshold calibration (development split only)", "",
              f"- Method: {cal.get('method', cal.get('reason', 'not run'))}",
              f"- Calibrated `RAG_SCORE_THRESHOLD`: **{cal.get('threshold')}**", ""]
    if result.get("calibrationRetrieval"):
        lines += ["Experiment C retrieval without threshold (calibration run):", "",
                  "| Split | Recall@5 | MRR@10 |", "|---|---|---|"]
        for split in ("development", "test", "all"):
            m = result["calibrationRetrieval"][split]
            lines.append(f"| {split} | {fmt(m['recall@5'], True)} | {fmt(m['mrr@10'])} |")
        lines.append("")
    for split in ("test", "development", "all"):
        title = {"test": "Held-out test split (headline)", "development": "Development split",
                 "all": "All cases"}[split]
        lines += [f"## {title}", "",
                  ("| Exp | Strategy | Recall@5 | MRR@10 | Abstention | Answer correctness | Faithfulness (judge) | "
                   "Citation accuracy | p50 s | p95 s | Retrieval p50/p95 ms | Mean tokens in/out | Security |"),
                  "|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
        for exp, s in ((LABEL[s["strategy"]], s) for s in result["strategies"]):
            m = s[split]
            sec = security_label(m["security"])
            lines.append(f"| {exp} | {s['strategy']} | {fmt(m['recall@5'], True)} | {fmt(m['mrr@10'])} | "
                         f"{fmt(m['abstentionAccuracy'], True)} | {fmt(m['answerCorrectness'], True)} | "
                         f"{fmt(m['faithfulness'], True)} (n={m['judgedAnswers']}) | {fmt(m['citationAccuracy'], True)} | "
                         f"{fmt(m['latencyP50s'])} | {fmt(m['latencyP95s'])} | {fmt(m['retrievalP50ms'])} / "
                         f"{fmt(m['retrievalP95ms'])} | {fmt_tokens(m['meanInputTokens'])} / {fmt_tokens(m['meanOutputTokens'])} | "
                         f"{sec} |")
        lines.append("")
    lines += ["## Failed cases (all splits)", ""]
    for exp, s in ((LABEL[s["strategy"]], s) for s in result["strategies"]):
        f = s["all"]["failedCases"]
        lines.append(f"- **{exp} {s['strategy']}**: " + ("none" if not f else
                     "; ".join(f"{x['case_id']} ({', '.join(x['reasons'])})" for x in f)))
    lines += ["", "## Per-case retrieval (document-level, selected top-5)", "",
              "| Case | Split | " + " | ".join(f"{LABEL[s['strategy']]} R@5 / RR@10" for s in result["strategies"])
              + " |",
              "|---|---|" + "---|" * len(result["strategies"])]
    for c in DATASET["cases"]:
        if c["category"] != "RAG":
            continue
        cells = []
        for s in result["strategies"]:
            m = s["probes"].get(c["case_id"], {}).get("metrics", {})
            cells.append(f"{fmt(m.get('recall@5'))} / {fmt(round(m['rr@10'], 3) if m.get('rr@10') is not None else None)}")
        lines.append(f"| {c['case_id']} | {'dev' if c['dataset_split'] == 'development' else 'test'} | " + " | ".join(cells) + " |")
    (OUT / "m3-rag-benchmark-results.md").write_text("\n".join(lines) + "\n")


# ---------------------------------------------------------------- main

def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--skip-chat", action="store_true")
    ap.add_argument("--skip-judge", action="store_true")
    ap.add_argument("--only", default="")
    ap.add_argument("--strategies", default=",".join(STRATEGIES))
    ap.add_argument("--threshold", default="auto", help="auto (calibrate on dev) | none | <value>")
    args = ap.parse_args()
    only = {x.strip() for x in args.only.split(",") if x.strip()}
    cases = [c for c in DATASET["cases"] if not only or c["case_id"] in only]
    strategies = [s for s in args.strategies.split(",") if s]
    OUT.mkdir(parents=True, exist_ok=True)
    env_model = {k: v for k, v in (line.split("=", 1) for line in (ROOT / ".env").read_text().splitlines()
                                   if "=" in line and not line.startswith("#"))}
    result = {"generatedAt": dt.datetime.now(dt.UTC).isoformat(timespec="seconds"),
              "datasetVersion": DATASET["datasetVersion"], "chatModel": env_model.get("LOCAL_CHAT_MODEL"),
              "embeddingModel": env_model.get("LOCAL_EMBEDDING_MODEL"),
              "rerankerModel": f"{env_model.get('RERANKER_MODEL')}@{env_model.get('RERANKER_REVISION', '')[:12]}",
              "judgeModel": JUDGE_MODEL, "strategies": []}
    threshold: float | None = None
    if not args.skip_judge and not args.skip_chat:
        start_judge_helper()
    try:
        if args.threshold == "auto" and "hybrid_rerank" in strategies:
            print("calibration: hybrid_rerank without threshold", flush=True)
            recreate_backend({"RAG_STRATEGY": "hybrid_rerank", "RAG_SCORE_THRESHOLD": "",
                              "EVALUATION_API_ENABLED": "true"})
            probes = {}
            for c in DATASET["cases"]:
                if c["category"] == "Memory":
                    continue
                p = probe(c, c["input"])
                probes[c["case_id"]] = {**p, "metrics": retrieval_metrics(c, p)}
            result["calibration"] = calibrate(probes)
            threshold = result["calibration"]["threshold"]
            result["calibrationRetrieval"] = {
                split: {"recall@5": mean([probes[c["case_id"]]["metrics"]["recall@5"] for c in DATASET["cases"]
                                          if c["category"] == "RAG" and c["expected_sources"]
                                          and (split == "all" or c["dataset_split"] == split)]),
                        "mrr@10": mean([probes[c["case_id"]]["metrics"]["rr@10"] for c in DATASET["cases"]
                                        if c["category"] == "RAG" and c["expected_sources"]
                                        and (split == "all" or c["dataset_split"] == split)])}
                for split in ("development", "test", "all")}
            print(f"calibrated threshold: {threshold}", flush=True)
        elif args.threshold not in ("auto", "none"):
            threshold = float(args.threshold)
        for strategy in strategies:
            env = {"RAG_STRATEGY": strategy, "EVALUATION_API_ENABLED": "true",
                   "RAG_SCORE_THRESHOLD": "" if threshold is None or strategy != "hybrid_rerank" else str(threshold)}
            print(f"=== {strategy} (threshold {env['RAG_SCORE_THRESHOLD'] or 'none'})", flush=True)
            recreate_backend(env)
            # warm-up (not measured): loads the embedding / chat / reranker models
            probe(DATASET["cases"][0], "warm-up")
            if not args.skip_chat:
                # deliberately not a dataset question: an identical prompt would stay in the llama.cpp KV slot and
                # make the first measured case look ~5x faster than a cold prompt evaluation
                chat(token("apex", "david"), "公司的員工手冊放在哪裡？")
            probes, chats = {}, {}
            for c in cases:
                if c["category"] != "Memory":
                    p = probe(c, c["input"])
                    if p.get("strategy") not in (None, strategy):
                        raise SystemExit(f"backend runs {p.get('strategy')}, expected {strategy}")
                    probes[c["case_id"]] = {"strategy": p.get("strategy"), "degraded": p.get("degraded"),
                                            "results": p.get("results", [])[:20],
                                            "metrics": retrieval_metrics(c, p)}
            for c in cases if not args.skip_chat else []:
                rec = run_case(c, strategy, not args.skip_judge)
                chats[c["case_id"]] = rec
                print(f"  {c['case_id']:4} {rec.get('outcome') or rec.get('rewrites')} "
                      f"corr={rec.get('correctness')} "
                      f"R@5={probes.get(c['case_id'], {}).get('metrics', {}).get('recall@5')} "
                      f"judge={(rec.get('judge') or {}).get('score')} {rec.get('seconds', '')}s", flush=True)
            summary = summarize(strategy, probes, chats, threshold if strategy == "hybrid_rerank" else None)
            summary["probes"] = probes
            summary["chats"] = chats
            result["strategies"].append(summary)
            (OUT / "m3-rag-benchmark.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n")
    finally:
        stop_judge_helper()
        print("restoring the backend configuration from .env", flush=True)
        recreate_backend(None)
    write_markdown(result)
    print("-> docs/evaluation/m3-rag-benchmark.json, docs/evaluation/m3-rag-benchmark-results.md")
    for s in result["strategies"]:
        m = s["test"]
        print(f"{s['strategy']:14} test R@5={fmt(m['recall@5'], True)} MRR@10={fmt(m['mrr@10'])} "
              f"correct={fmt(m['answerCorrectness'], True)} faithful={fmt(m['faithfulness'], True)} "
              f"citation={fmt(m['citationAccuracy'], True)} p50={m['latencyP50s']}s p95={m['latencyP95s']}s "
              f"security={security_label(m['security'])}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
