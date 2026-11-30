"""Contract validation (acceptance: 'Contract Validation Passed').

Run: scripts/validate-contracts.sh
Checks: OpenAPI 3.1 validity, JSON Schema 2020-12 metaschema validity, cross-file $ref
resolution of every $ref (with a self-test), valid examples pass, invalid examples fail, MCP tool inputs carry no identity fields.
"""

import json
import re
import pathlib
import sys

import yaml
from jsonschema import Draft202012Validator, FormatChecker
from jsonschema.exceptions import ValidationError
from openapi_spec_validator import validate
from referencing import Registry, Resource
from referencing.jsonschema import DRAFT202012

ROOT = pathlib.Path(__file__).resolve().parents[1]
BASE = "https://peoplemind.local/contracts/"
failures: list[str] = []


def check(cond: bool, msg: str) -> None:
    print(("PASS " if cond else "FAIL ") + msg)
    if not cond:
        failures.append(msg)


schemas = {p.name: json.loads(p.read_text()) for p in ROOT.glob("*.schema.json")}
registry = Registry().with_resources((BASE + n, Resource.from_contents(s)) for n, s in schemas.items())


def validator(schema: dict) -> Draft202012Validator:
    return Draft202012Validator(schema, registry=registry, format_checker=FormatChecker())


def is_valid(schema: dict, instance) -> bool:
    try:
        validator(schema).validate(instance)
        return True
    except ValidationError as e:
        print("      ->", e.message[:160])
        return False


# 1. OpenAPI
spec = yaml.safe_load((ROOT / "openapi.yaml").read_text())
try:
    validate(spec, base_uri=(ROOT / "openapi.yaml").as_uri())
    check(True, "openapi.yaml is valid OpenAPI 3.1")
except Exception as e:  # noqa: BLE001
    check(False, f"openapi.yaml invalid: {e}")
check(not any(p.startswith("/internal") for p in spec["paths"]), "no /internal paths in public contract")
check(spec["paths"]["/auth/login"]["post"].get("security") == [], "only /auth/login is anonymous")
anon = [p for p, ops in spec["paths"].items() for o in ops.values() if o.get("security") == []]
check(anon == ["/auth/login"], f"anonymous operations = {anon}")

# 2. Metaschema + refs
for name, s in schemas.items():
    Draft202012Validator.check_schema(s)
    check(True, f"{name} conforms to JSON Schema 2020-12")

# 3. Examples
cases = [
    ("chat-balance-selection.schema.json", "chat-balance-selection.json"),
    ("chat-decision.schema.json", "chat-decision.json"),
    ("sse-event.schema.json", "sse-answer-delta.json"),
    ("sse-event.schema.json", "sse-retrieval-completed.json"),
    ("agent-job.schema.json", "agent-job-claim.json"),
    ("leave-draft.schema.json", "leave-draft.json"),
    ("outbox-event.schema.json", "outbox-leave-submitted.json"),
    ("agent-result.schema.json", "agent-result-leave-balance.json"),
    ("agent-result.schema.json", "agent-result-leave-draft.json"),
    ("agent-result.schema.json", "agent-result-leave-validation.json"),
    ("agent-result.schema.json", "agent-result-report-waiting.json"),
    ("agent-result.schema.json", "agent-result-report-published.json"),
    ("report.schema.json", "report-waiting-approval.json"),
    ("report.schema.json", "report-published.json"),
]
for sname, ex in cases:
    check(is_valid(schemas[sname], json.loads((ROOT / "examples" / ex).read_text())), f"{ex} valid against {sname}")

for bad_selection in [
    {"name": "approve_leave", "arguments": {"year": 2026}, "aboutAnotherPerson": False},
    {"name": "get_leave_balance", "arguments": {"year": 2026, "tenantId": "other"}, "aboutAnotherPerson": False},
    {"name": "get_leave_balance", "arguments": {"year": "2026"}, "aboutAnotherPerson": False},
]:
    check(not is_valid(schemas["chat-balance-selection.schema.json"], bad_selection),
          "synchronous balance selection rejects unsafe or malformed tool calls")

# 4. Negative examples (must be rejected)
claim = json.loads((ROOT / "examples/agent-job-claim.json").read_text())
check(not is_valid(schemas["agent-job.schema.json"], {**claim, "openaiApiKey": "sk-x"}),
      "agent job claim rejects extra credential fields")
draft = json.loads((ROOT / "examples/leave-draft.json").read_text())
check(not is_valid(schemas["leave-draft.schema.json"], {**draft, "validatedDays": 11}), "leave draft rejects >10 days")
check(not is_valid(schemas["leave-draft.schema.json"], {**draft, "requiredConfirmation": False}),
      "leave draft always requires confirmation")
check(not is_valid(schemas["sse-event.schema.json"], {"id": 1, "event": "error",
      "data": {"errorCode": "X", "safeMessage": "m", "stackTrace": "..."}}), "SSE error rejects stack traces")
rc = json.loads((ROOT / "examples/sse-retrieval-completed.json").read_text())
check(not is_valid(schemas["sse-event.schema.json"], {**rc, "data": {"authorizedResultCount": 5}}),
      "SSE retrieval_completed requires strategy, degraded flags and query-rewrite status (M3)")
check(not is_valid(schemas["sse-event.schema.json"], {**rc, "data": {**rc["data"], "rewrittenQuery": "x"}}),
      "SSE retrieval_completed never carries the rewritten query text")
check(not is_valid(schemas["sse-event.schema.json"], {**rc, "data": {**rc["data"], "strategy": "elastic"}}),
      "SSE retrieval_completed rejects unknown strategies")
check(is_valid(schemas["sse-event.schema.json"], {"id": 3, "event": "retrieval_started",
      "data": {"stage": "QUERY_REWRITE"}}), "SSE retrieval_started accepts the M3 QUERY_REWRITE stage")
outbox = json.loads((ROOT / "examples/outbox-leave-submitted.json").read_text())
check(not is_valid(schemas["outbox-event.schema.json"], {**outbox, "payload": {**outbox["payload"], "employeeSalary": 1}}),
      "outbox payload rejects personal data fields")

# 4a. agent result: the worker's output contract; the backend re-checks facts on top.
ar = json.loads((ROOT / "examples/agent-result-leave-balance.json").read_text())
ars = schemas["agent-result.schema.json"]
check(not is_valid(ars, {**ar, "approved": True}), "agent result rejects extra top-level fields")
check(not is_valid(ars, {**ar, "data": {**ar["data"], "employeeId": "x"}}), "agent result data rejects identity fields")
check(not is_valid(ars, {**ar, "data": {**ar["data"], "availableDays": "12"}}), "agent result numbers must be numbers")
check(not is_valid(ars, {**ar, "intent": "APPROVE_LEAVE"}), "agent result rejects unknown intents")
check(not is_valid(ars, {**ar, "message": "x" * 2001}), "agent result message is bounded")
check(not is_valid(ars, {k: v for k, v in ar.items() if k != "requiresApproval"}), "agent result requires requiresApproval")
check(not is_valid(schemas["agent-job.schema.json"], {**claim, "attempt": 4}), "agent job claim attempt is at most 3")
check(not is_valid(schemas["agent-job.schema.json"], {k: v for k, v in claim.items() if k != "scopes"}),
      "agent job claim carries its delegated scopes")

# 4a''. leave application results (ADR-017): only a HITL pause may set requiresApproval.
ad = json.loads((ROOT / "examples/agent-result-leave-draft.json").read_text())
av = json.loads((ROOT / "examples/agent-result-leave-validation.json").read_text())
check(not is_valid(ars, {**ar, "requiresApproval": True}), "a COMPLETED result can never require approval")
check(not is_valid(ars, {**ad, "requiresApproval": False}), "a WAITING result always requires approval")
check(not is_valid(ars, {**ad, "data": ar["data"]}), "WAITING_USER_CONFIRMATION carries a LEAVE_DRAFT")
check(not is_valid(ars, {**ad, "intent": "LEAVE_BALANCE"}), "only a leave application can wait for confirmation")
check(not is_valid(ars, {**ad, "data": {**ad["data"], "workingDays": 11}}), "a draft is at most 10 working days")
check(not is_valid(ars, {**ad, "data": {**ad["data"], "approvedBy": "john"}}), "draft data rejects extra fields")
st = {"kind": "LEAVE_STATUS", "requestId": ad["data"]["draftId"], "status": "APPROVED", "startDate": "2026-11-30",
      "endDate": "2026-12-02", "requestedDays": 3}
check(not is_valid(ars, {**ad, "status": "WAITING_APPROVAL", "data": st}),
      "WAITING_APPROVAL only for a request that is still PENDING_APPROVAL")
check(is_valid(ars, {**ad, "status": "WAITING_APPROVAL", "data": {**st, "status": "PENDING_APPROVAL"}}),
      "WAITING_APPROVAL with a pending leave status is valid")
check(not is_valid(ars, {**av, "data": {**av["data"], "violations": []}}), "a validation failure names a violation")
check(not is_valid(ars, {**av, "data": {**av["data"], "violations": ["MANAGER_SAYS_NO"]}}),
      "validation violations are the Java LeaveRules codes")
check(not is_valid(ars, {**av, "data": ad["data"]}), "VALIDATION_FAILED carries LEAVE_VALIDATION data")
check(not is_valid(ars, {**ar, "schemaVersion": "2.0"}), "unknown result schema versions are rejected")
check(is_valid(ars, {**ar, "schemaVersion": "1.0"}), "M4 1.0 results stay valid")
check(not is_valid(schemas["agent-job.schema.json"], {**claim, "resume": {"kind": "LLM_DECISION",
      "approvalId": ad["data"]["draftId"], "decision": "APPROVED"}}), "a resume can only carry a human decision kind")
fin = schemas["agent-job.schema.json"]["$defs"]["finalizeLeaveResponse"]
fin_ok = {"requestId": ad["data"]["draftId"], "status": "PENDING_APPROVAL", "approvalId": None, "workingDays": 3,
          "replayed": False, "violations": []}
check(is_valid(fin, fin_ok), "finalize response: a first submission is PENDING_APPROVAL")
check(is_valid(fin, {**fin_ok, "status": "APPROVED", "replayed": True}),
      "finalize response: a replay reports the decided state (review M5-L3)")
check(not is_valid(fin, {**fin_ok, "status": "DRAFT"}), "finalize response never reports an unsubmitted draft")

# 4a'''. report results and the report view (ADR-018).
rw = json.loads((ROOT / "examples/agent-result-report-waiting.json").read_text())
rp = json.loads((ROOT / "examples/agent-result-report-published.json").read_text())
rv = json.loads((ROOT / "examples/report-waiting-approval.json").read_text())
rs = schemas["report.schema.json"]
check(not is_valid(ars, {**rw, "requiresApproval": False}), "a waiting report always requires approval")
check(not is_valid(ars, {**rp, "requiresApproval": True}), "a published report result never requires approval")
check(not is_valid(ars, {**rw, "data": {**rw["data"], "status": "APPROVED_BY_AI"}}), "report status is a closed set")
check(not is_valid(ars, {**rw, "data": {**rw["data"], "headcount": 125}}), "report result data carries no free figures")
check(not is_valid(rs, {k: v for k, v in rv.items() if k != "reportId"}), "report view requires reportId")
check(not is_valid(rs, {**rv, "summary": {**rv["summary"], "approved": True}}), "report summary rejects extra fields")
check(not is_valid(rs, {**rv, "summary": {**rv["summary"], "sourceRefs": [{"documentId": "x"}] * 4}}),
      "report summary has at most three well-formed source references")

# 4a'. The backend serves classpath copies of the contracts; they must be byte-identical.
COPY = ROOT.parent / "backend" / "src" / "main" / "resources" / "contracts"
for copy in sorted(COPY.glob("*.json")):
    check(copy.read_bytes() == (ROOT / copy.name).read_bytes(), f"backend copy of {copy.name} is identical")

# 4b. Every $ref in every schema (and in the MCP tool contract) must resolve.
def iter_refs(node, path=""):
    if isinstance(node, dict):
        for k, v in node.items():
            if k == "$ref" and isinstance(v, str):
                yield path, v
            else:
                yield from iter_refs(v, f"{path}/{k}")
    elif isinstance(node, list):
        for i, v in enumerate(node):
            yield from iter_refs(v, f"{path}/{i}")


def unresolved_refs(doc: dict, base_uri: str) -> tuple[int, list[str]]:
    resolver = registry.with_resource(base_uri, Resource.from_contents(doc, default_specification=DRAFT202012)).resolver(base_uri=base_uri)
    refs = list(iter_refs(doc))
    unresolved = []
    for where, ref in refs:
        try:
            resolver.lookup(ref)
        except Exception as e:  # noqa: BLE001
            unresolved.append(f"{where}: {ref} ({type(e).__name__})")
    return len(refs), unresolved


def resolve_all(doc: dict, base_uri: str, label: str) -> None:
    count, unresolved = unresolved_refs(doc, base_uri)
    check(not unresolved, f"{label}: all {count} $ref resolve" + (f" - unresolved {unresolved}" if unresolved else ""))


check(unresolved_refs({"properties": {"a": {"$ref": "missing.schema.json"}}}, BASE + "probe.json")[1] != [],
      "$ref resolver self-test: a missing reference is detected")


for name, s in schemas.items():
    resolve_all(s, BASE + name, name)

# 5. MCP tools
mcp = json.loads((ROOT / "mcp-tools.json").read_text())
names = {t["name"] for t in mcp["tools"]}
check(names.isdisjoint(mcp["forbiddenTools"]), "no forbidden (approve/submit/finalize) MCP tools")
resolve_all(mcp, BASE + "mcp-tools.json", "mcp-tools.json")


def norm(field: str) -> str:
    return field.lower().replace("_", "").replace("-", "")


FORBIDDEN = {norm(f) for f in mcp["forbiddenInputFields"]}


def property_names(schema, path="") -> list[tuple[str, str]]:
    """All property names at any depth (nested objects, arrays, combinators)."""
    found = []
    if isinstance(schema, dict):
        for k, v in (schema.get("properties") or {}).items():
            found.append((f"{path}/{k}", k))
            found += property_names(v, f"{path}/{k}")
        for key in ("items", "additionalProperties", "not"):
            if isinstance(schema.get(key), dict):
                found += property_names(schema[key], f"{path}/{key}")
        for key in ("allOf", "anyOf", "oneOf", "prefixItems"):
            for i, sub in enumerate(schema.get(key) or []):
                found += property_names(sub, f"{path}/{key}/{i}")
    return found


# self-test of the identity-field detector, so a broken detector cannot silently pass every tool
probe = {"type": "object", "properties": {"filter": {"type": "object", "properties": {"Tenant_ID": {}}}}}
check([p for p, n in property_names(probe) if norm(n) in FORBIDDEN] == ["/filter/Tenant_ID"],
      "identity-field detector finds nested, differently-cased fields")

for t in mcp["tools"]:
    Draft202012Validator.check_schema(t["inputSchema"])
    Draft202012Validator.check_schema(t["outputSchema"])
    bad = [p for p, n in property_names(t["inputSchema"]) if norm(n) in FORBIDDEN]
    check(not bad and t["inputSchema"].get("additionalProperties") is False,
          f"MCP {t['name']}: closed input schema without identity fields (any depth/case)" + (f" - found {bad}" if bad else ""))
    # resolve output refs relative to contracts base
    validator({"$id": BASE + "mcp-tools.json", **t["outputSchema"]})
SCOPES = set(mcp["scopes"])
for t in mcp["tools"]:
    check(t.get("requiredScope") in SCOPES and t.get("availableFrom") in {"M4", "M5", "M6"},
          f"MCP {t['name']}: declares requiredScope ({t.get('requiredScope')}) and availableFrom ({t.get('availableFrom')})")
check(all(t["requiredScope"] != "hr:write" for t in mcp["tools"] if t["availableFrom"] == "M4"),
      "M4 MCP tools are read-only (no write scope)")
check(not is_valid({"$id": BASE + "x", **next(t for t in mcp["tools"] if t["name"] == "get_leave_balance")["inputSchema"]},
      {"year": 2026, "employeeId": "x"}), "get_leave_balance rejects employeeId override")

# ---: n8n workflows route each outbox event to the audience the backend expects -----------------------------
REPO = ROOT.parent
java = (REPO / "backend/src/main/java/com/peoplemind/ai/notification/NotificationService.java").read_text()
block = re.search(r"AUDIENCES = Map\.of\((.*?)\);", java, re.S)
backend_audiences = dict(re.findall(r'"([A-Z_]+)", Audience\.([A-Z_]+)', block.group(1))) if block else {}
check(len(backend_audiences) >= 9, f"NotificationService.AUDIENCES parsed ({len(backend_audiences)} event types)")
outbox_types = set(schemas["outbox-event.schema.json"]["properties"]["eventType"]["enum"])
check(set(backend_audiences) <= outbox_types, "every notified event type is an outbox-event.schema.json eventType")
wf_dir = REPO / "n8n/workflows"
wf1 = json.loads((wf_dir / "leave-submitted.json").read_text())
wf2 = json.loads((wf_dir / "business-notification.json").read_text())


def http_body(wf: dict) -> str:
    return next(n["parameters"]["jsonBody"] for n in wf["nodes"] if n["type"] == "n8n-nodes-base.httpRequest")


wf1_audience = re.search(r"audience: '([A-Z_]+)'", http_body(wf1))
check(bool(wf1_audience) and wf1_audience.group(1) == backend_audiences.get("LEAVE_SUBMITTED"),
      "WF-01 sends LEAVE_SUBMITTED to the backend's audience")
wf2_map = dict(re.findall(r"([A-Z_]+): '([A-Z_]+)'", http_body(wf2)))
expected_wf2 = {k: v for k, v in backend_audiences.items() if k != "LEAVE_SUBMITTED"}
check(wf2_map == expected_wf2, f"WF-02 audience map equals NotificationService.AUDIENCES (diff: "
      f"{sorted(set(wf2_map.items()) ^ set(expected_wf2.items()))})")
check("'UNMAPPED'" in http_body(wf2), "WF-02 sends an unknown event type as UNMAPPED (backend rejects it)")
for wf in (wf1, wf2):
    hooks = [n for n in wf["nodes"] if n["type"] == "n8n-nodes-base.webhook"]
    creds = json.dumps(wf.get("nodes"))
    check(len(hooks) == 1 and hooks[0]["parameters"].get("authentication") == "headerAuth"
          and hooks[0]["parameters"].get("responseMode") == "lastNode",
          f"{wf['name']}: one header-authenticated webhook that answers after the API call")
    http_nodes = [n for n in wf["nodes"] if n["type"] == "n8n-nodes-base.httpRequest"]
    check(all("traceparent" in n["parameters"].get("jsonHeaders", "") for n in http_nodes),
          f"{wf['name']}: the callback forwards the W3C traceparent (M8 trace continuity)")
    check("pmWebhookAuth001" in creds and "pmBackendSvc0001" in creds and not re.search(r'"(value|password|token|secret)"', creds, re.I),
          f"{wf['name']}: credentials referenced by id only (no secret values)")

print(f"\n{'ALL CONTRACT CHECKS PASSED' if not failures else f'{len(failures)} FAILURE(S)'}")
sys.exit(1 if failures else 0)
