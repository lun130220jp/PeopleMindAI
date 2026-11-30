#!/usr/bin/env bash
# Loads an evaluation results file into the benchmark history (evaluation_runs / evaluation_results) read by
# GET /api/v1/evaluation-runs. run_evaluation.py records every new run itself; this imports earlier evidence.
# Idempotent: the same file is recorded once. Usage: scripts/evaluation-history.sh [results.json]
SCRIPT_NAME=evaluation-history
source "$(dirname "$0")/lib.sh"
load_env
export DB_USER DB_PASSWORD DB_NAME
exec python3 evaluations/runners/run_history.py "${1:-docs/evidence/m8/evaluation-results.json}"
