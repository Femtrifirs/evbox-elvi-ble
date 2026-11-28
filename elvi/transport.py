"""BLE-Transport (bleak) und eine simulierte Box für den Demo-Modus."""
import asyncio
import json
import random

from . import protocol as p


class LinkLost(Exception):
    pass


class SetupNeeded(LinkLost):
    """Ohne Eingriff am Rechner geht es nicht weiter; nicht endlos wiederholen."""


def is_classic_error(error):
    text = f"{getattr(error, 'dbus_error', '')} {error}"
    # z. B. BREDR.ProfileUnavailable, br-connection-sdp-search, br-connection-page-timeout
    return "BREDR" in text or "ProfileUnavailable" in text or "br-connection" in text


class BleTransport:
    SETTLE = 2.0  # Wartezeit nach dem Verbinden, wie in der Original-App

    def __init__(self, address, adapter=None):
        self.address = address
        self.adapter = adapter  # z. B. "hci1"; None = Standardadapter
        self.client = None
        self.log = lambda *_: None
        self.removed_once = False
        self.last_bearer_result = "noch nicht versucht"

    def _bluez(self):
        return {"adapter": self.adapter} if self.adapter else {}

    async def connect(self, on_data, on_lost):
        from bleak import BleakClient, BleakScanner

        device = await BleakScanner.find_device_by_address(self.address, timeout=12,
                                                           bluez=self._bluez())
        if device is None:
            raise LinkLost("Box nicht gefunden (Reichweite? anderes Gerät verbunden?)")
        from . import bluez
        path = (device.details or {}).get("path") if isinstance(device.details, dict) else None
        bearer_error = await bluez.prefer_le(path) if path else "kein D-Bus-Pfad"
        if bearer_error != self.last_bearer_result:
            self.last_bearer_result = bearer_error
            self.log("PreferredBearer=le gesetzt" if bearer_error is None
                     else f"PreferredBearer=le nicht möglich: {bearer_error}",
                     "info" if bearer_error is None else "warn")
        self.client = BleakClient(device, timeout=20, disconnected_callback=lambda _c: on_lost(),
                                  bluez=self._bluez())
        try:
            await self.client.connect()
        except Exception as e:
            if not is_classic_error(e):
                raise
            # Das Funkmodul der Box kann auch klassisches Bluetooth, und BlueZ wählt dann
            # manchmal diesen Weg. Liegt es an einem alten Geräteeintrag, hilft es, ihn
            # einmal zu löschen; sonst muss am Rechner etwas eingestellt werden.
            if not self.removed_once:
                self.removed_once = True
                try:
                    if await bluez.remove_device(self.adapter, self.address):
                        raise LinkLost("klassisches statt BLE-Bluetooth versucht – alte "
                                       "Kopplung der Box gelöscht, neuer Versuch") from e
                except LinkLost:
                    raise
                except Exception:
                    pass
            adapter = self.adapter or "hci0"
            reason = ("BlueZ wählt für diese Box klassisches Bluetooth statt BLE. "
                      + ("PreferredBearer=le wurde gesetzt und hat nicht geholfen. "
                         if not bearer_error else
                         f"PreferredBearer=le ging nicht ({bearer_error}). "))
            raise SetupNeeded(reason + f"Einmalig im Programmordner: sudo ./le-only.sh {adapter} "
                              "– dann Taste p. Details: README, Fehlersuche (BREDR).") from e
        await self.client.start_notify(p.FIFO, lambda _s, data: on_data(bytes(data)))
        await asyncio.sleep(self.SETTLE)

    async def write(self, chunk):
        if not self.client or not self.client.is_connected:
            raise LinkLost("Verbindung getrennt")
        await self.client.write_gatt_char(p.FIFO, chunk, response=True)

    async def close(self):
        client, self.client = self.client, None
        if client:
            try:
                await asyncio.wait_for(client.disconnect(), 5)
            except Exception:
                pass


def sort_devices(devices):
    """EVBox-Geräte zuerst, dann Geräte mit Namen, jeweils stärkstes Signal zuerst."""
    return sorted(devices, key=lambda d: (not d["evbox"], not d["name"], -(d["rssi"] or -999)))


async def scan(timeout=8, adapter=None):
    """Alle BLE-Geräte in Reichweite: [{address, name, rssi, evbox}]."""
    from bleak import BleakScanner

    found = await BleakScanner.discover(timeout=timeout, return_adv=True,
                                        bluez={"adapter": adapter} if adapter else {})
    out = []
    for dev, adv in found.values():
        name = (adv.local_name or dev.name or "").strip()
        if name.replace("-", ":").upper() == dev.address.upper():
            name = ""  # BlueZ setzt die Adresse als Namen, wenn keiner gesendet wird
        evbox = name.startswith("EVB") or p.SERVICE in [u.lower() for u in adv.service_uuids]
        out.append({"address": dev.address, "name": name, "rssi": adv.rssi, "evbox": evbox})
    return sort_devices(out)


async def demo_adapters():
    return [{"name": "hci0", "path": "/org/bluez/hci0", "address": "00:11:22:33:44:55",
             "alias": "eingebaut", "powered": True, "le": True},
            {"name": "hci1", "path": "/org/bluez/hci1", "address": "66:77:88:99:AA:BB",
             "alias": "USB-Stick", "powered": True, "le": True}]


async def demo_scan(timeout=8, adapter=None):
    await asyncio.sleep(min(timeout, 1.5))
    return sort_devices([
        {"address": "AA:BB:CC:00:00:01", "name": "", "rssi": -80, "evbox": False},
        {"address": "AA:BB:CC:00:00:02", "name": "Kopfhörer", "rssi": -60, "evbox": False},
        {"address": "DE:MO:00:00:00:01", "name": "EVB-P12345678", "rssi": -55, "evbox": True},
        {"address": "DE:MO:00:00:00:02", "name": "EVB-P87654321", "rssi": -90, "evbox": True},
    ])


class DemoBox:
    """Simulierte Elvi mit wackeliger Verbindung. Zustand lebt nur im Speicher."""

    SETTLE = 0.3

    def __init__(self, drop_rate=0.01, delay=0.01, code="0000000000"):
        self.drop_rate = drop_rate
        self.delay = delay
        self.code = code
        self.connected = False
        self.authed = False
        self.acc = p.Accumulator()
        self.tx_lock = asyncio.Lock()
        self.received = []
        self.config = {
            "evb_ServerURL": "ws://everon.io/ocpp/", "evb_UseBackend": "false",
            "evb_MaximumStationCurrent": "320", "evb_MinimumChargeCurrent": "60",
            "ConnectorPhaseRotation": "0.Unknown,12345678.RST", "evb_AutoStart": "999999",
            "evb_BootInfo": "EV-BOX,G4-DEMO,12345678,P0420B0420v1.demo_U6.0.0,,",
            "evb_ConnectorKWhMeterAddress": "12345678.0",
            "evb_ConnectorCCID": "12345678.CCID V2 Trip EU", "evb_ConnectorCCIDAC": "12345678.0",
            "evb_APNName": "m2m.example", "evb_APNuser": "", "LocalAuthListEnabled": "false",
        }
        self.wifi = "7,DemoNetz,AABBCCDDEEFF,1,-46,192.168.1.50,255.255.255.0,192.168.1.1,192.168.1.1,0.0.0.0,"
        self.led = "On,19:00:00Z,05:00:00Z,50"
        self.cards, self.list_version = [], 0
        # wie die echte Box: manche Schlüssel kommen anders geschrieben zurück
        self.key_alias = {"evb_ConnectorCCID": "evb_ConnectorCcid",
                          "evb_ConnectorCCIDAC": "evb_ConnectorCcidAC", "evb_APNuser": "evb_APNUser"}
        self.ignore_next = 0     # so viele Anfragen unbeantwortet lassen (Hänger)
        self.answer_delay = 0.0  # Antworten so viele Sekunden verzögern

    async def connect(self, on_data, on_lost):
        await asyncio.sleep(self.delay * 20)
        self.on_data, self.on_lost = on_data, on_lost
        self.connected, self.authed = True, False
        self.acc.clear()
        await asyncio.sleep(self.SETTLE)

    def drop(self):
        if self.connected:
            self.connected = False
            self.on_lost()

    async def write(self, chunk):
        await asyncio.sleep(self.delay)
        if self.connected and random.random() < self.drop_rate:
            self.drop()
        if not self.connected:
            raise LinkLost("Verbindung getrennt (Demo)")
        assert len(chunk) <= p.CHUNK
        for msg in self.acc.feed(chunk):
            self.received.append(msg)
            if msg[0] == 2:
                self._handle(*msg[1:4])

    async def close(self):
        self.connected = False

    def _send(self, msg):
        async def go():
            if self.answer_delay and msg[0] in (3, 4):
                await asyncio.sleep(self.answer_delay)
            async with self.tx_lock:  # wie die echte Box: eine Nachricht nach der anderen
                for c in p.chunks(p.encode(msg)):
                    await asyncio.sleep(self.delay / 4)
                    if not self.connected:
                        return
                    self.on_data(c)

        asyncio.get_running_loop().create_task(go())

    def _call(self, message_id, data):
        self._send([2, f"box-{message_id}", "DataTransfer",
                    {"messageId": message_id, "vendorId": "EV-BOX", "data": data}])

    def _handle(self, uid, action, payload):
        def ok(**kw):
            self._send([3, uid, {"status": "Accepted", **kw}])

        mid, data = payload.get("messageId"), payload.get("data", "")
        if self.ignore_next > 0 and mid != "evbBTConnect":
            self.ignore_next -= 1
            return
        if mid == "evbBTConnect":
            self.authed = data == f"Android,{self.code}"
            return self._send([3, uid, {"status": "Accepted" if self.authed else "Rejected"}])
        if not self.authed:
            return self._send([4, uid, "SecurityError", "not authorized", {}])
        if action == "GetConfiguration":
            key = payload["key"][0]
            if key in self.config:
                return self._send([3, uid, {"configurationKey": [
                    {"key": self.key_alias.get(key, key), "readonly": False,
                     "value": self.config[key]}]}])
            return self._send([3, uid, {"unknownKey": [key]}])
        if action == "ChangeConfiguration":
            key, value = payload["key"], payload["value"]
            if key == "evb_Trigger":
                ok()
                return self._call("evbConnectionInfo", "Wi-Fi,{1,1,0,-47,},{0,0,1,0,3,}")
            self.config[key] = value
            if key == "evb_ServerURL":
                return self._send([3, uid, {"status": "RebootRequired"}])
            return ok()
        if action == "Reset":
            ok()
            return asyncio.get_running_loop().call_later(self.delay * 30, self.drop)
        if action == "UpdateFirmware":
            self._send([3, uid, {}])
            self.config["evb_BootInfo"] = self.config["evb_BootInfo"].replace("0420", "0425")
            return asyncio.get_running_loop().call_later(self.delay * 30, self.drop)
        if action == "SendLocalList":
            for entry in payload["localAuthorizationList"]:
                tag = entry["idTag"]
                if tag in self.cards:
                    self.cards.remove(tag)
                if "idTagInfo" in entry:
                    self.cards.append(tag)
            self.list_version = payload["listVersion"]
            return ok()
        if mid == "evbWifiStatusGet":
            return ok(data=self.wifi)
        if mid == "evbWifiScan":
            ok()
            return self._call("evbWifiScan", "{DemoNetz,AABBCCDDEEFF,1,6,-46,[WPA2,PSK]},"
                                             "{Gast,001122334455,1,11,-70,Open}")
        if mid == "evbWifiSet":
            ssid = data.split(",")[0]
            self.wifi = f"7,{ssid},{data.split(',')[1]},1,-50,192.168.1.51,255.255.255.0,192.168.1.1,192.168.1.1,0.0.0.0,"
            return ok()
        if mid == "evbWifiClear":
            self.wifi = "0,,,0,0,,,,,,"
            return ok()
        if mid == "evbWhiteListGet":
            blocks = "".join(f"{{{c},}}" for c in self.cards)
            return ok(data=f"{self.list_version},250,{blocks}")
        if mid == "evbLEDsIdleGet":
            return ok(data=self.led)
        if mid == "evbLEDsIdleSet":
            self.led = data
            return ok()
        if mid == "evbBTShow":
            return ok()
        self._send([4, uid, "NotImplemented", json.dumps(payload), {}])
