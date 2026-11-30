"""Release gate for `release.yml`: reads the committed evaluation result and refuses a final release
(a tag without `-`, e.g. v1.0.0) unless every gate of every split is met. Pre-release tags (v1.0.0-rc1) are allowed
with unmet gates, and the unmet gates are written into the release notes.

The evaluation itself cannot run in CI (local CPU models, about an hour), so the gate reads
docs/evidence/m8/evaluation-results.json, the result of the last real run. A missing or malformed file fails.
Usage: python3 scripts/release_gate.py <tag> <notes-file>
"""
from __future__ import annotations

import json
import pathlib
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
RESULTS = ROOT / "docs/evidence/m8/evaluation-results.json"


def unmet_gates(results: dict) -> list[str]:
    gates = results["gates"]
    if not gates or not all(isinstance(g, dict) and g for g in gates.values()):
        raise ValueError("no gates in the evaluation result")
    return [f"{split}: {name} = {g['actual']} (target {g['target']})"
            for split, by_name in gates.items() for name, g in by_name.items() if g.get("met") is not True]


def main(tag: str, notes: pathlib.Path, results_file: pathlib.Path = RESULTS) -> int:
    try:
        unmet = unmet_gates(json.loads(results_file.read_text()))
    except (OSError, ValueError, KeyError, TypeError) as e:
        print(f"release gate: cannot read {results_file.name}: {type(e).__name__}")
        return 1
    prerelease = "-" in tag
    lines = [f"Release gate (from {results_file.relative_to(ROOT) if results_file.is_relative_to(ROOT) else results_file.name}):"]
    lines += ["all gates met"] if not unmet else [f"NOT MET - {u}" for u in unmet]
    with notes.open("a") as f:
        f.write("\n".join(lines) + "\n")
    print("\n".join(lines))
    if unmet and not prerelease:
        print(f"release gate: {tag} is a final release but {len(unmet)} gate(s) are not met; use a -rc tag")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1], pathlib.Path(sys.argv[2])))
