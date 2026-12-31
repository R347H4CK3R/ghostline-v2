#!/usr/bin/env sh
set -eu
cd "$(dirname "$0")"
if [ ! -d .venv ]; then python3 -m venv .venv; fi
.venv/bin/python -m pip install -r requirements.txt
if [ ! -d .trainer ]; then python3 -m venv .trainer; fi
.trainer/bin/python -m pip install -r rvc-requirements.txt
.trainer/bin/python prepare_rvc.py
exec .venv/bin/python -m uvicorn main:app --host 0.0.0.0 --port 8000
