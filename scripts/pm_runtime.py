"""Where the live check scripts find the running stack: Docker Compose (default) or the Kind demo.

PM_RUNTIME=compose  psql runs via `docker compose exec postgres`, the password is passed through the environment
                    of the `docker compose` process (-e PGPASSWORD), as before.
PM_RUNTIME=k8s      psql runs via `kubectl exec` in the postgres StatefulSet pod. The role password is read from
                    that pod's own environment (the Kubernetes Secret it already references), so no secret is
                    ever placed on a command line or needs to exist on the host.

PM_FRONT_URL overrides the public edge URL (default http://127.0.0.1:${FRONTEND_PORT:-3000}); the Kind demo
publishes the frontend NodePort on 127.0.0.1:3080.
"""
from __future__ import annotations

import os
import subprocess

RUNTIME = os.environ.get("PM_RUNTIME", "compose")
K8S_NAMESPACE = os.environ.get("PM_K8S_NAMESPACE", "peoplemind")
K8S_POSTGRES_POD = os.environ.get("PM_K8S_POSTGRES_POD", "postgres-0")

# role -> (user, password, database) variable names; identical in the compose postgres service and the
# Kubernetes postgres pod, because both feed infrastructure/postgres/init-databases.sql
ROLES = {
    "app": ("DB_USER", "DB_PASSWORD", "DB_NAME"),
    "agent": ("AGENT_DB_USER", "AGENT_DB_PASSWORD", "AGENT_DB_NAME"),
    "n8n": ("N8N_DB_USER", "N8N_DB_PASSWORD", "N8N_DB_NAME"),
}

if RUNTIME not in {"compose", "k8s"}:
    raise SystemExit(f"PM_RUNTIME must be 'compose' or 'k8s', not {RUNTIME!r}")


def front_url() -> str:
    return os.environ.get("PM_FRONT_URL") or f"http://127.0.0.1:{os.environ.get('FRONTEND_PORT', '3000')}"


def psql_command(role: str, query: str) -> tuple[list[str], dict[str, str] | None]:
    """The psql command for one `-tAc` query as the given role, plus the environment for subprocess.run."""
    user_var, pw_var, db_var = ROLES[role]
    if RUNTIME == "k8s":
        # the variable names are fixed constants above; the query is passed as a positional argument ($1),
        # never interpolated into the shell string
        script = f'PGPASSWORD="${pw_var}" exec psql -h 127.0.0.1 -U "${user_var}" -d "${db_var}" -tAc "$1"'
        return (["kubectl", "-n", K8S_NAMESPACE, "exec", "-i", K8S_POSTGRES_POD, "-c", "postgres", "--",
                 "sh", "-c", script, "sh", query], None)
    env = {**os.environ}
    cmd = ["docker", "compose", "exec", "-T", "-e", "PGPASSWORD", "postgres", "psql", "-h", "127.0.0.1",
           "-U", env[user_var], "-d", env[db_var], "-tAc", query]
    return cmd, {**env, "PGPASSWORD": env[pw_var]}


def psql(role: str, query: str) -> list[str]:
    """Runs one query as the given database role and returns the non-empty output lines."""
    cmd, env = psql_command(role, query)
    res = subprocess.run(cmd, env=env, capture_output=True, text=True, check=True)
    return [line for line in res.stdout.splitlines() if line]
