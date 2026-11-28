#!/usr/bin/env bash
dir="$(dirname "$(readlink -f "$0")")"
py="$dir/.venv/bin/python"
[ -x "$py" ] || py=python3
"$py" -c 'import sys; sys.exit(sys.version_info < (3, 10))' || {
    echo "Python 3.10 oder neuer wird benötigt." >&2; exit 1; }
PYTHONPATH="$dir${PYTHONPATH:+:$PYTHONPATH}" exec "$py" -m elvi "$@"
