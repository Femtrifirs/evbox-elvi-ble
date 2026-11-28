#!/usr/bin/env bash
# Schaltet klassisches Bluetooth (BR/EDR) an einem Adapter aus, damit BlueZ die Box
# nur noch per BLE verbindet. Gilt bis zum Neustart oder Ab-/Anstecken des Adapters.
#
#   sudo ./le-only.sh hci1          klassisch aus (nur BLE)
#   sudo ./le-only.sh hci1 zurück   klassisch wieder an
#
# Andere Geräte am selben Adapter, die klassisches Bluetooth brauchen (Kopfhörer,
# Tastaturen), funktionieren solange nicht. Am besten den USB-Adapter dafür nehmen.
set -euo pipefail
adapter="${1:-}"
if [[ ! "$adapter" =~ ^hci[0-9]+$ ]]; then
    echo "Aufruf: sudo $0 hciN [zurück]   (Adapter anzeigen: bluetoothctl list, btmgmt info)" >&2
    exit 1
fi
[ "$(id -u)" -eq 0 ] || { echo "Bitte mit sudo starten." >&2; exit 1; }
command -v btmgmt >/dev/null || { echo "btmgmt fehlt (Paket bluez)." >&2; exit 1; }
idx="${adapter#hci}"
mode=off
case "${2:-}" in zurück|zurueck|on) mode=on ;; "") ;; *) echo "Unbekannt: $2" >&2; exit 1 ;; esac
btmgmt --index "$idx" power off >/dev/null
btmgmt --index "$idx" bredr "$mode"
btmgmt --index "$idx" power on >/dev/null
btmgmt --index "$idx" info | grep -E "current settings" || true
if [ "$mode" = off ]; then
    echo "$adapter: nur noch BLE. Im Programm Taste p drücken."
else
    echo "$adapter: klassisches Bluetooth wieder an."
fi
