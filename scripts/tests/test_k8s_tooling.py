"""Unit tests for the Kubernetes tooling (no cluster needed).

  - manifest policy of the rendered Kind overlay (scripts/k8s-render.sh output): pinned images, no Secrets in the
    manifests, no service-account tokens / service links, resource limits, probes, default-deny NetworkPolicies
  - scripts/pm_runtime.py: psql in k8s mode keeps passwords and the query off the shell string
  - scripts/k8s_recovery_check.py: pod parsing and the SIGKILL guard

Run: uv run --no-project --python 3.12 --with pytest==9.2.0 --with pyyaml==6.0.4 --with jsonschema==4.26.0 \
       --with referencing==0.37.0 --with rfc3339-validator==0.1.4 --with pypdf==6.1.1 python -m pytest scripts/tests
The manifest tests need the rendered file: `bash scripts/k8s-render.sh --ollama-ip 192.0.2.10` (RFC 5737
documentation address, validation only). They FAIL (not skip) when it is missing, so CI cannot pass silently.
"""
from __future__ import annotations

import importlib
import json
import pathlib
import re
import sys

import pytest
import yaml

ROOT = pathlib.Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "scripts"))
RENDERED = ROOT / "infrastructure/kubernetes/overlays/local/.generated/peoplemind.yaml"
WORKLOADS = {"Deployment", "StatefulSet", "Job"}


@pytest.fixture(scope="module")
def docs() -> list[dict]:
    assert RENDERED.exists(), "render first: bash scripts/k8s-render.sh --ollama-ip 192.0.2.10"
    return [d for d in yaml.safe_load_all(RENDERED.read_text()) if d]


def pod_specs(docs: list[dict]):
    for d in docs:
        if d["kind"] in WORKLOADS:
            yield d["metadata"]["name"], d["spec"]["template"]["spec"]


def test_everything_is_namespaced_in_peoplemind(docs):
    for d in docs:
        if d["kind"] != "Namespace":
            assert d["metadata"].get("namespace") == "peoplemind", d["metadata"]["name"]
    ns = next(d for d in docs if d["kind"] == "Namespace")
    assert ns["metadata"]["labels"]["pod-security.kubernetes.io/enforce"] == "baseline"


def test_no_secret_objects_and_no_inline_secret_values(docs):
    assert not [d for d in docs if d["kind"] == "Secret"], "Secrets come from scripts/k8s-secrets.sh only"
    for name, spec in pod_specs(docs):
        for c in spec.get("initContainers", []) + spec["containers"]:
            for e in c.get("env", []):
                if re.search(r"PASSWORD|SECRET|API_KEY|ENCRYPTION_KEY", e["name"]):
                    assert "value" not in e, f"{name}/{c['name']}: {e['name']} must come from a secretKeyRef"
    for d in docs:
        if d["kind"] == "ConfigMap":
            assert not any(re.search(r"PASSWORD|SECRET|API_KEY", k) for k in d.get("data", {})), d["metadata"]["name"]


def test_images_are_pinned_never_latest(docs):
    for name, spec in pod_specs(docs):
        for c in spec.get("initContainers", []) + spec["containers"]:
            image = c["image"]
            assert re.fullmatch(r"[a-z0-9./-]+:[A-Za-z0-9._-]+(@sha256:[0-9a-f]{64})?", image), image
            assert not image.endswith(":latest"), image
            assert c.get("imagePullPolicy", "IfNotPresent") != "Always", f"{name}: local images must not be pulled"


def test_pods_have_no_service_account_token_or_service_links(docs):
    for name, spec in pod_specs(docs):
        assert spec.get("automountServiceAccountToken") is False, name
        assert spec.get("enableServiceLinks") is False, name


def test_containers_have_limits_and_no_privilege_escalation(docs):
    for name, spec in pod_specs(docs):
        for c in spec.get("initContainers", []) + spec["containers"]:
            assert c.get("resources", {}).get("limits", {}).get("memory"), f"{name}/{c['name']} memory limit"
            sc = c.get("securityContext", {})
            assert sc.get("allowPrivilegeEscalation") is False, f"{name}/{c['name']}"
            assert sc.get("privileged") in (None, False)


def test_pg_isready_names_a_user(docs):
    """Regression: the wait-for-postgres init containers inherit the pod uid
    (999 / 1000), which has no passwd entry in the postgres image, so pg_isready without -U answered "no attempt"
    forever and backend-migrate timed out."""
    seen = 0
    for name, spec in pod_specs(docs):
        for c in spec.get("initContainers", []) + spec["containers"]:
            text = " ".join(c.get("command", []) + c.get("args", []))
            for call in re.findall(r"pg_isready[^;)]*", text):
                seen += 1
                assert re.search(r"\s-U\s+\S+", call), f"{name}/{c['name']}: {call}"
    assert seen >= 2


def test_n8n_is_ready_only_after_its_migrations(docs):
    """Regression: /healthz answers during migrations, before the REST API exists; readiness must use
    /healthz/readiness so `kubectl rollout status` (and init-n8n after it) waits for a migrated n8n."""
    n8n = next(d for d in docs if d["kind"] == "Deployment" and d["metadata"]["name"] == "n8n")
    c = n8n["spec"]["template"]["spec"]["containers"][0]
    assert c["startupProbe"]["httpGet"]["path"] == "/healthz/readiness"
    assert c["readinessProbe"]["httpGet"]["path"] == "/healthz/readiness"


def test_long_running_containers_have_readiness_and_liveness(docs):
    for d in docs:
        if d["kind"] in {"Deployment", "StatefulSet"}:
            for c in d["spec"]["template"]["spec"]["containers"]:
                assert c.get("readinessProbe") and c.get("livenessProbe"), d["metadata"]["name"]


def test_network_policies_default_deny_and_cover_every_workload(docs):
    policies = [d for d in docs if d["kind"] == "NetworkPolicy"]
    deny = next(p for p in policies if p["metadata"]["name"] == "default-deny-all")
    assert deny["spec"]["podSelector"] == {} and set(deny["spec"]["policyTypes"]) == {"Ingress", "Egress"}
    assert "ingress" not in deny["spec"] and "egress" not in deny["spec"]
    selected = {p["spec"]["podSelector"].get("matchLabels", {}).get("app.kubernetes.io/name") for p in policies}
    for d in docs:
        if d["kind"] in WORKLOADS:
            app = d["spec"]["template"]["metadata"]["labels"]["app.kubernetes.io/name"]
            assert app in selected, f"no NetworkPolicy for {app}"


def egress_targets(policy: dict) -> set[str]:
    out = set()
    for rule in policy["spec"].get("egress", []):
        for peer in rule.get("to", []):
            if "podSelector" in peer and "namespaceSelector" not in peer:
                out.add(peer["podSelector"]["matchLabels"]["app.kubernetes.io/name"])
            if "ipBlock" in peer:
                out.add("ip:" + peer["ipBlock"]["cidr"])
    return out


def test_internet_egress_excludes_private_metadata_and_loopback_ranges(docs):
    """every 0.0.0.0/0 egress rule must exclude RFC 1918, CGNAT, link-local (cloud metadata) and
    loopback."""
    required = {"10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16", "100.64.0.0/10", "169.254.0.0/16", "127.0.0.0/8"}
    seen = 0
    for d in docs:
        if d["kind"] != "NetworkPolicy":
            continue
        for rule in d["spec"].get("egress", []):
            for peer in rule.get("to", []):
                block = peer.get("ipBlock")
                if block and block["cidr"] == "0.0.0.0/0":
                    seen += 1
                    assert required <= set(block.get("except", [])), d["metadata"]["name"]
                    assert [p["port"] for p in rule["ports"]] == [443], d["metadata"]["name"]
    assert seen == 2   # backend (optional cloud model) and the reranker model download


def test_agent_never_reaches_qdrant_ollama_or_internet(docs):
    """the Python agent never touches Qdrant, the model runtime or a cloud key; only Spring does."""
    pol = {p["metadata"]["name"]: p for p in docs if p["kind"] == "NetworkPolicy"}
    for name in ("agent-service", "agent-worker"):
        targets = egress_targets(pol[name])
        assert "qdrant" not in targets and not any(t.startswith("ip:") for t in targets), (name, targets)
    assert egress_targets(pol["agent-worker"]) == {"backend", "postgres"}
    assert egress_targets(pol["frontend"]) == {"backend"}
    assert egress_targets(pol["backend-to-ollama"]) == {"ip:192.0.2.10/32"}
    ingress_qdrant = {p["podSelector"]["matchLabels"]["app.kubernetes.io/name"]
                      for r in pol["qdrant"]["spec"]["ingress"] for p in r["from"]}
    assert ingress_qdrant == {"backend"}


def test_agent_pods_get_no_business_db_or_openai_credentials(docs):
    for name, spec in pod_specs(docs):
        if name in {"agent-service", "agent-worker"}:
            env_names = {e["name"] for c in spec["containers"] for e in c.get("env", [])}
            assert not env_names & {"DB_PASSWORD", "OPENAI_API_KEY", "QDRANT_API_KEY"}, env_names
            refs = {e["valueFrom"]["secretKeyRef"]["name"] for c in spec["containers"] for e in c.get("env", [])
                    if "secretKeyRef" in e.get("valueFrom", {})}
            assert refs == {f"{name}-credentials"}, refs


def test_frontend_is_the_only_nodeport(docs):
    nodeports = [d["metadata"]["name"] for d in docs if d["kind"] == "Service" and d["spec"].get("type") == "NodePort"]
    assert nodeports == ["frontend"]
    fe = next(d for d in docs if d["kind"] == "Service" and d["metadata"]["name"] == "frontend")
    assert fe["spec"]["ports"][0]["nodePort"] == 30080


def test_ollama_endpoint_is_generated(docs):
    eps = next(d for d in docs if d["kind"] == "EndpointSlice")
    assert eps["metadata"]["labels"]["kubernetes.io/service-name"] == "ollama"
    assert eps["endpoints"][0]["addresses"] == ["192.0.2.10"]


# --- pm_runtime -------------------------------------------------------------------------------------------------

def test_pm_runtime_k8s_psql_keeps_secrets_off_the_command_line(monkeypatch):
    monkeypatch.setenv("PM_RUNTIME", "k8s")
    monkeypatch.setenv("DB_PASSWORD", "must-not-appear")
    import pm_runtime
    rt = importlib.reload(pm_runtime)
    query = "select 1; -- '$(touch /tmp/x)'"
    cmd, env = rt.psql_command("app", query)
    assert env is None
    assert cmd[:4] == ["kubectl", "-n", "peoplemind", "exec"]
    assert "must-not-appear" not in " ".join(cmd)
    assert cmd[-1] == query and query not in cmd[-3]   # passed as $1, never inside the sh -c script
    assert '"$DB_PASSWORD"' in cmd[-3] and '"$1"' in cmd[-3]
    monkeypatch.setenv("PM_RUNTIME", "compose")
    importlib.reload(pm_runtime)


def test_pm_runtime_rejects_unknown_runtime(monkeypatch):
    monkeypatch.setenv("PM_RUNTIME", "swarm")
    import pm_runtime
    with pytest.raises(SystemExit):
        importlib.reload(pm_runtime)
    monkeypatch.setenv("PM_RUNTIME", "compose")
    importlib.reload(pm_runtime)


# --- k8s_recovery_check -----------------------------------------------------------------------------------------

@pytest.fixture()
def rc(monkeypatch):
    monkeypatch.setenv("PM_RUNTIME", "k8s")
    import pm_runtime
    importlib.reload(pm_runtime)
    import k8s_recovery_check
    mod = importlib.reload(k8s_recovery_check)
    yield mod
    monkeypatch.setenv("PM_RUNTIME", "compose")
    importlib.reload(pm_runtime)


def pod(name: str, uid: str, restarts: int, ready: bool = True, deleting: bool = False) -> dict:
    meta = {"name": name, "uid": uid, **({"deletionTimestamp": "2026-11-26T00:00:00Z"} if deleting else {})}
    return {"metadata": meta, "status": {"containerStatuses": [
        {"name": "agent-worker", "containerID": "containerd://abc123", "restartCount": restarts, "ready": ready}]}}


def test_worker_pod_ignores_terminating_pods(rc, monkeypatch):
    items = [pod("old", "u1", 0, deleting=True), pod("new", "u2", 0)]
    monkeypatch.setattr(rc, "kubectl", lambda *a, **k: json.dumps({"items": items}))
    assert rc.worker_pod() == {"name": "new", "uid": "u2", "containerId": "abc123", "restarts": 0, "ready": True}


def test_worker_pod_is_empty_when_ambiguous(rc, monkeypatch):
    monkeypatch.setattr(rc, "kubectl", lambda *a, **k: json.dumps({"items": [pod("a", "1", 0), pod("b", "2", 0)]}))
    assert rc.worker_pod() == {}


@pytest.mark.parametrize("pid", ["", "0", "1", "12; rm -rf /", "-1"])
def test_sigkill_refuses_invalid_pids(rc, pid):
    with pytest.raises(RuntimeError):
        rc.sigkill(pid)


# --- evidence_secret_scan -----------------------------------------------------------------------------------------

@pytest.fixture()
def fake_root(tmp_path, monkeypatch):
    """TEST-ONLY throw-away .env / secrets/ with synthetic values (assembled at runtime, so secret scanners do not
    flag the test source itself)."""
    (tmp_path / "secrets").mkdir()
    env = "\n".join(["# c", "DB_" + "PASSWORD=" + "synthetic-db-pass-1", "DB_USER=peoplemind_app",
                     "SHORT_" + "SECRET=abc", ""])
    (tmp_path / ".env").write_text(env)
    (tmp_path / "secrets/demo-credentials.txt").write_text("# tenant,username,password\napex,david,Synthetic-Pw-9\n")
    (tmp_path / "secrets/jwt_private.pem").write_text("-----BEGIN PRIVATE KEY-----\nMIIEsyntheticline1\n-----END\n")
    import evidence_secret_scan
    mod = importlib.reload(evidence_secret_scan)
    monkeypatch.setattr(mod, "ROOT", tmp_path)
    return mod, tmp_path


def test_evidence_scan_collects_only_secret_values(fake_root):
    mod, _ = fake_root
    values = mod.secret_values()
    assert set(values.values()) == {"synthetic-db-pass-1", "Synthetic-Pw-9", "MIIEsyntheticline1"}
    assert "password" not in values.values()            # the comment header of demo-credentials.txt is skipped


JWT_LIKE = "eyJ" + "hbGciOiJSUzI1NiJ9" + "." + "eyJ" + "zdWIiOiJzeW50aGV0aWMifQ" + ".c2ln"   # synthetic, built at runtime


@pytest.mark.parametrize("content, rc", [("all fine\n", 0), ("x synthetic-db-pass-1 y", 1), ("Synthetic-Pw-9", 1),
                                         ("MIIEsyntheticline1", 1), ("Authorization: Bearer " + JWT_LIKE, 1),
                                         ("eyJhbGciOi is a prefix only", 0)])
def test_evidence_scan_fails_on_any_leak(fake_root, capsys, content, rc):
    mod, root = fake_root
    ev = root / "ev"
    ev.mkdir()
    (ev / "log.txt").write_text(content)
    assert mod.main([str(ev)]) == rc
    out = capsys.readouterr().out
    assert "synthetic-db-pass-1" not in out and "Synthetic-Pw-9" not in out   # names only, never values


def test_evidence_scan_fails_when_there_is_nothing_to_scan(fake_root):
    mod, root = fake_root
    (root / "empty").mkdir()
    assert mod.main([str(root / "empty")]) == 1


# --- release_gate -------------------------------------------------------------------------------------------------

def _results(tmp_path, met: bool) -> pathlib.Path:
    f = tmp_path / "evaluation-results.json"
    gate = {"target": 0.85, "actual": 0.9 if met else 0.81, "met": met}
    f.write_text(json.dumps({"gates": {"heldout": {"rag.answerCorrectness": gate},
                                       "all": {"security.passRate": {"target": 1.0, "actual": 1.0, "met": True}}}}))
    return f


@pytest.mark.parametrize("tag, met, rc", [("v1.0.0", True, 0), ("v1.0.0", False, 1), ("v1.0.0-rc1", False, 0)])
def test_release_gate_blocks_a_final_tag_with_unmet_gates(tmp_path, tag, met, rc):
    import release_gate
    notes = tmp_path / "notes.md"
    assert release_gate.main(tag, notes, _results(tmp_path, met)) == rc
    assert ("NOT MET - heldout: rag.answerCorrectness" in notes.read_text()) is (not met)


def test_release_gate_fails_closed_on_missing_or_empty_results(tmp_path):
    import release_gate
    assert release_gate.main("v1.0.0-rc1", tmp_path / "n.md", tmp_path / "missing.json") == 1
    (tmp_path / "e.json").write_text('{"gates": {}}')
    assert release_gate.main("v1.0.0-rc1", tmp_path / "n.md", tmp_path / "e.json") == 1


def test_release_gate_on_the_committed_m8_result(tmp_path):
    import release_gate
    assert release_gate.main("v1.0.0", tmp_path / "n.md") == 1          # held-out correctness 81.0 % < 85 %
    assert release_gate.main("v1.0.0-rc1", tmp_path / "n2.md") == 0
