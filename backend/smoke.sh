#!/usr/bin/env bash
set -e
cd "$(dirname "$0")"
OVERHEAD_OFFLINE=1 python3 tools_smoke.py
python3 fix_smoke.py
