#!/usr/bin/env bash
# One-time setup on this computer: checks MiniZinc and Python, makes the Python environment,
# copies the template workbooks into inputs/ (if you have none yet), installs the desktop launcher,
# and runs the self-tests. Safe to run again.
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
REPO="$PWD"
APP_NAME="{{APP_NAME}}"
MINIZINC_REQUIRED="{{MINIZINC_VERSION}}"
PYTHON_REQUIRED="3.11"

say() { printf '%s\n' "$*"; }
die() { say "ERROR: $*" >&2; exit 1; }
vge() { [ "$(printf '%s\n%s\n' "$2" "$1" | sort -V | head -1)" = "$2" ]; }  # $1 >= $2

# ---- MiniZinc
MZN="${MINIZINC_PATH:-$(command -v minizinc || true)}"
[ -z "$MZN" ] && [ -x /opt/minizinc/current/bin/minizinc ] && MZN=/opt/minizinc/current/bin/minizinc
[ -n "$MZN" ] || die "minizinc not found. Install MiniZinc $MINIZINC_REQUIRED or newer from https://www.minizinc.org/software.html, then run this again (or set MINIZINC_PATH)."
MZN_VER="$("$MZN" --version | grep -oE '[0-9]+\.[0-9]+\.[0-9]+' | head -1)"
vge "$MZN_VER" "$MINIZINC_REQUIRED" || die "MiniZinc $MZN_VER found at $MZN; $MINIZINC_REQUIRED or newer is needed."
say "MiniZinc $MZN_VER at $MZN"

# ---- Python
PY="${PYTHON:-$(command -v python3 || true)}"
[ -n "$PY" ] || die "python3 not found. Install Python $PYTHON_REQUIRED or newer."
PY_VER="$("$PY" -c 'import sys; print("%d.%d" % sys.version_info[:2])')"
vge "$PY_VER" "$PYTHON_REQUIRED" || die "Python $PY_VER found; $PYTHON_REQUIRED or newer is needed."
if [ ! -x .venv/bin/python ]; then
  say "creating Python environment in .venv"
  "$PY" -m venv .venv
fi
.venv/bin/python -m pip install --quiet --disable-pip-version-check -r requirements.txt
say "Python $PY_VER, packages installed"

# ---- inputs and runs
mkdir -p inputs runs
if [ ! -d seed/templates ] || [ -z "$(ls -A seed/templates 2>/dev/null)" ]; then
  .venv/bin/python run.py --make-templates
fi
for f in seed/templates/*.xlsx; do
  [ -e "inputs/$(basename "$f")" ] || cp "$f" inputs/
done
say "inputs/ holds: $(ls inputs | tr '\n' ' ')"

# ---- launcher
chmod +x bin/run-scheduler.sh run.py
sed "s|__REPO__|$REPO|g" bin/launcher.desktop > "bin/$APP_NAME.desktop"
chmod +x "bin/$APP_NAME.desktop"
mkdir -p "$HOME/.local/share/applications"
cp "bin/$APP_NAME.desktop" "$HOME/.local/share/applications/$APP_NAME.desktop"
if [ -d "$HOME/Desktop" ]; then
  cp "bin/$APP_NAME.desktop" "$HOME/Desktop/$APP_NAME.desktop"
  say "desktop icon: ~/Desktop/$APP_NAME.desktop (and in the application menu)"
fi
command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database "$HOME/.local/share/applications" || true

# ---- self-test
say "running self-tests"
.venv/bin/python -m unittest discover -s tests -q
say "installed. Run it from the desktop icon or: bin/run-scheduler.sh"
