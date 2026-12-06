#!/usr/bin/env bash
# Rebuilds the magnitude tables and scores them on the held-out MMT night (run on any machine with network access).
set -euo pipefail
cd "$(dirname "$0")/.."
python3 eval/make_magnitudes.py
EXCLUDE_TEST=1 python3 eval/make_magnitudes.py
cp android/app/src/main/assets/mag.csv backend/data/mag.csv
python3 eval/brightness_eval.py > /dev/null
python3 -c "import json;d=json.load(open('eval/brightness_report.json'));print(json.dumps({k:d[k] for k in ('model','model_unseen','flat','v1','bootstrap')},indent=0))"
