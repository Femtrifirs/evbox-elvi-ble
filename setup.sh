#!/usr/bin/env bash
# Legt eine eigene Python-Umgebung an und installiert bleak (Bluetooth-Bibliothek).
set -euo pipefail
cd "$(dirname "$(readlink -f "$0")")"
python3 -c 'import sys; sys.exit(sys.version_info < (3, 10))' || {
    echo "Python 3.10 oder neuer wird benötigt." >&2; exit 1; }
python3 -m venv --clear .venv || {
    echo "venv fehlt - unter Debian/Ubuntu: sudo apt install python3-venv" >&2; exit 1; }
.venv/bin/pip install --upgrade 'bleak>=3.0,<4'
echo "Fertig. Start mit: ./elvi.sh"
