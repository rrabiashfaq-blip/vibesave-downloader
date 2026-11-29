#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"
python3 -m pip install --quiet -r requirements.txt
exec python3 -m uvicorn backend.main:app --host 0.0.0.0 --port 8000
