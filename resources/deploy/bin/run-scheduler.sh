#!/usr/bin/env bash
# What the desktop icon runs: make today's plan from the workbooks in inputs/ and open the report.
cd "$(dirname "$(readlink -f "$0")")/.."
if [ ! -x .venv/bin/python ]; then
  echo "Not installed yet: run ./install.sh first."
else
  .venv/bin/python run.py --open "$@"
fi
status=$?
echo
read -rp "Press Enter to close this window. "
exit $status
