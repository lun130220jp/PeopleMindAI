"""Fails if any secret value of the local .env / secrets/ appears in the given evidence files.

Used before evidence is uploaded from a CI runner: the runner generated its own throw-away secrets, and none of
them (nor a demo password or the JWT private key) may leave the machine. Tokens minted at runtime (user JWTs,
delegation tokens) are not in .env, so anything shaped like a JWT also fails the scan. Prints only file names and
variable names, never values. Usage: python3 scripts/evidence_secret_scan.py <file-or-dir>...
"""
from __future__ import annotations

import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
SECRET_NAME = re.compile(r"PASSWORD|SECRET|_KEY$|API_KEY|TOKEN")
# header.payload. of a JWS: base64url of '{"' starts with "eyJ"
JWT_SHAPE = re.compile(r"eyJ[A-Za-z0-9_-]{10,}\.eyJ[A-Za-z0-9_-]{10,}\.")


def secret_values() -> dict[str, str]:
    values: dict[str, str] = {}
    for line in (ROOT / ".env").read_text().splitlines():
        if "=" in line and not line.lstrip().startswith("#"):
            name, value = line.split("=", 1)
            value = value.strip().strip('"').strip("'")
            if SECRET_NAME.search(name.strip()) and len(value) >= 8:
                values[name.strip()] = value
    creds = ROOT / "secrets/demo-credentials.txt"
    for i, line in enumerate(creds.read_text().splitlines()):
        if line.startswith("#"):
            continue
        parts = line.split(",")
        if len(parts) >= 3 and len(parts[2]) >= 8:
            values[f"demo-credentials line {i + 1}"] = parts[2]
    key = (ROOT / "secrets/jwt_private.pem").read_text()
    body = [ln for ln in key.splitlines() if ln and not ln.startswith("-----")]
    values.update({f"jwt_private.pem line {i + 1}": ln for i, ln in enumerate(body[:3])})
    return values


def main(paths: list[str]) -> int:
    values = secret_values()
    files = [f for p in map(pathlib.Path, paths) for f in ([p] if p.is_file() else sorted(p.rglob("*"))) if f.is_file()]
    hits = []
    for f in files:
        text = f.read_text(errors="replace")
        hits += [(str(f), name) for name, v in values.items() if v in text]
        if JWT_SHAPE.search(text):
            hits.append((str(f), "a JWT-shaped token"))
    for f, name in hits:
        print(f"LEAK {f}: value of {name}")
    print(f"scanned {len(files)} files for {len(values)} secret values: {'FAIL' if hits else 'PASS'}")
    return 1 if hits or not files else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
