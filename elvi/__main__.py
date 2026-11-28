import argparse
import asyncio
import locale
import os
import sys
import tempfile

from . import bluez, transport, tui
from .app import App
from .store import Store


def firmware_url(store):
    """Adresse für das Firmware-Update. Liegt bewusst nicht beim Programm."""
    url = os.environ.get("ELVI_FIRMWARE_URL", "").strip()
    if url:
        return url
    try:
        return store.firmware_url_path.read_text().strip()
    except OSError:
        return ""


def main():
    ap = argparse.ArgumentParser(prog="elvi", description="EVBox Elvi in der Konsole konfigurieren")
    ap.add_argument("--address", help="BLE-Adresse der Box (sonst Auswahl per Suche, Taste s)")
    ap.add_argument("--code", help="Installationskennung (besser: EVBOX_CODE oder Abfrage im Programm)")
    ap.add_argument("--scan", action="store_true", help="Bluetooth-Geräte auflisten und beenden")
    ap.add_argument("--adapter", help="Bluetooth-Adapter, z. B. hci1 (sonst Auswahl mit Taste A)")
    ap.add_argument("--demo", action="store_true", help="simulierte Box, kein Bluetooth nötig")
    a = ap.parse_args()
    locale.setlocale(locale.LC_ALL, "")

    if not a.demo:
        try:
            import bleak  # noqa: F401
        except ImportError:
            sys.exit("Das Paket 'bleak' fehlt. Bitte einmal ./setup.sh ausführen "
                     "(oder zum Ausprobieren: ./elvi.sh --demo).")
    if a.scan:
        print("Suche 8 s nach Bluetooth-Geräten …")
        found = asyncio.run(transport.scan(adapter=a.adapter or Store().config().get("adapter")))
        for d in found:
            mark = "EVBox" if d["evbox"] else "     "
            print(f"{mark}  {d['address']}  {d['rssi']:>4} dBm  {d['name'] or '(ohne Namen)'}")
        if not found:
            print("Nichts gefunden. Bluetooth eingeschaltet? (bluetoothctl show)")
        return

    if a.demo:
        tmp = tempfile.TemporaryDirectory(prefix="elvi-demo-")
        store = Store(tmp.name, tmp.name)
        box = transport.DemoBox()
        app = App(None, None, box.code, store,
                  firmware_url="ftp://demo:demo@demo.invalid/G4P0425B0425v1.evb",
                  scanner=transport.demo_scan, make_transport=lambda _address: box,
                  adapter_lister=transport.demo_adapters)
    else:
        store = Store()
        cfg = store.config()
        address = (a.address or cfg.get("address") or "").upper() or None
        adapter = a.adapter or cfg.get("adapter") or None
        if a.address:
            store.save_config(address=address)
        if a.adapter:
            store.save_config(adapter=adapter)
        code = a.code or os.environ.get("EVBOX_CODE") or cfg.get("code", "")
        app = App(None, address, code, store, firmware_url=firmware_url(store),
                  scanner=transport.scan, adapter=adapter, adapter_lister=bluez.list_adapters)

        def make_transport(addr):
            t = transport.BleTransport(addr, app.adapter)
            t.log = app.log
            return t

        app.make_transport = make_transport
        if address:
            app.link.t = app.make_transport(address)
        app.agent = bluez.PairingAgent(lambda: app.address, lambda: app.link.code, app.log)

    try:
        tui.run(app)
    except KeyboardInterrupt:
        pass
    open_writes = app.link.pending_writes()
    if open_writes:
        print("Nicht ausgeführt:")
        for job in open_writes:
            print("  -", job.label)
    if not a.demo:
        print("Mitschnitt:", app.journal.path)


if __name__ == "__main__":
    main()
