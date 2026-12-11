#!/usr/bin/env bash
# HOST=0.0.0.0 ./run.sh   listen on the LAN (headless Raspberry Pi); PORT=8001 ./run.sh   another port
set -e
cd "$(dirname "$0")"
[ -d .venv ] || { python3 -m venv .venv && .venv/bin/pip install -q -r requirements.txt; }
exec .venv/bin/uvicorn app.main:app --host "${HOST:-127.0.0.1}" --port "${PORT:-8000}"
