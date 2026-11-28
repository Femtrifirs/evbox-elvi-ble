"""Anwendungslogik ohne Bildschirm: bekannte Werte und die Aufträge dazu."""
import asyncio
import time
from collections import deque

from . import protocol as p
from .journal import Journal
from .link import Job, JobFailed, Link, NoAnswer

CONFIG_KEYS = [
    "evb_BootInfo", "evb_ServerURL", "evb_UseBackend", "evb_MaximumStationCurrent",
    "evb_MinimumChargeCurrent", "ConnectorPhaseRotation", "evb_AutoStart",
    "evb_ConnectorKWhMeterAddress", "evb_ConnectorCCID", "evb_ConnectorCCIDAC",
    "evb_APNName", "evb_APNuser",
]
# DataTransfer-Abfragen: Name im Cache -> messageId
STATUS_QUERIES = {"wifi": "evbWifiStatusGet", "led": "evbLEDsIdleGet", "cards": "evbWhiteListGet"}


class App:
    WIFI_POLL = 2.0
    WIFI_TIMEOUT = 60.0

    def __init__(self, transport, address, code, store, on_change=lambda: None,
                 firmware_url="", scanner=None, make_transport=None,
                 adapter=None, adapter_lister=None):
        self.address = address
        self.adapter = adapter              # "hci0", "hci1" … oder None (Standard)
        self.adapter_lister = adapter_lister  # async () -> Adapterliste
        self.agent = None                   # PairingAgent, wird von der Oberfläche gestartet
        self.scanner = scanner              # async scanner(timeout, adapter) -> Geräteliste
        self.make_transport = make_transport  # make_transport(address) -> Transport
        self.firmware_url = firmware_url
        self.store = store
        self.on_change = on_change
        # name -> {"v": Rohwert oder None (unbekannt), "t": Zeitpunkt}
        self.values = store.cache(address) if address else {}
        self.fresh = set()          # in dieser Sitzung gelesen
        self.logs = deque(maxlen=200)
        self.networks = None        # Ergebnis des letzten WLAN-Scans
        self.reboot_needed = False
        self.journal = Journal(store.journal_path)
        self._journal_warned = False
        self.link = Link(transport, code, self.log, lambda: self.on_change(), self.journal)
        self.link.on_late = self._late_answer

    def _late_answer(self, action, payload, result):
        if action == "GetConfiguration" and isinstance(result, dict):
            for item in result.get("configurationKey", []):
                wanted = payload.get("key", [""])[0]
                if str(item.get("key", "")).lower() == wanted.lower():
                    self._remember(wanted, item.get("value", ""))

    def log(self, text, level="info"):
        self.logs.append((time.strftime("%H:%M:%S"), level, text))
        self.journal.write("ereignis", text)
        if self.journal.error and not self._journal_warned:
            self._journal_warned = True
            self.logs.append((time.strftime("%H:%M:%S"), "error",
                              f"Mitschnitt nicht möglich: {self.journal.error}"))
        self.on_change()

    async def scan(self, timeout=8):
        """Umgebung absuchen; die Verbindung ruht solange, damit sich nichts stört."""
        was_paused = self.link.paused
        self.link.set_paused(True)
        try:
            return await self.scanner(timeout, self.adapter)
        finally:
            self.link.set_paused(was_paused)

    def select_adapter(self, name):
        """Anderen Bluetooth-Adapter verwenden; die Box bleibt gewählt."""
        if name == self.adapter:
            return
        self.adapter = name
        try:
            self.store.save_config(adapter=name)
        except OSError as e:
            self.log(f"Auswahl nicht gespeichert: {e}", "warn")
        self.log(f"Adapter: {name or 'Standard'}", "ok")
        if self.address:
            self.link.switch_transport(self.make_transport(self.address))

    def select_box(self, address, name=""):
        """Auf eine andere Box umschalten und merken."""
        address = address.strip().upper()
        if address == self.address:
            return
        dropped = self.link.cancel_writes()
        if dropped:
            self.log(f"{dropped} vorgemerkte Änderung(en) für die alte Box verworfen", "warn")
        self.link.queue.clear()
        self.address = address
        self.values = self.store.cache(address)
        self.fresh.clear()
        self.networks = None
        self.reboot_needed = False
        try:
            self.store.save_config(address=address)
        except OSError as e:
            self.log(f"Auswahl nicht gespeichert: {e}", "warn")
        self.link.switch_transport(self.make_transport(address))
        self.log(f"Box gewählt: {name + ' ' if name else ''}{address}", "ok")
        self.refresh_all()

    def value(self, name):
        return self.values.get(name, {}).get("v")

    def effective(self, name):
        """Wert unter Berücksichtigung noch wartender Änderungen."""
        for job in reversed(self.link.pending_writes()):
            if job.key == f"set:{name}":
                return job.target
        return self.value(name)

    def _remember(self, name, value):
        self.values[name] = {"v": value, "t": time.time()}
        self.fresh.add(name)
        try:
            self.store.save_cache(self.address, self.values)
        except OSError as e:
            self.log(f"Stand nicht gespeichert: {e}", "warn")
        self.on_change()

    # ---------- Lesen ----------
    def read_key(self, key, announce=False):
        async def run(link):
            value = await link.get_config(key)
            self._remember(key, value)
            if announce:
                self.log(f"{key} = {'unbekannt' if value is None else value!s}", "ok")

        self.link.submit(Job(f"get:{key}", f"Lese {key}", run))

    def read_status(self, name):
        async def run(link):
            self._remember(name, await link.data_transfer(STATUS_QUERIES[name]))

        self.link.submit(Job(f"get:{name}", f"Lese {name}", run))

    def read_connection_info(self):
        async def run(link):
            data = await link.request_box_call(
                "evbConnectionInfo",
                lambda: link.change_config("evb_Trigger", "ConnectionInfo"), 15)
            self._remember("conninfo", data)

        self.link.submit(Job("get:conninfo", "Lese Verbindungsinfo", run))

    def refresh_all(self):
        # das Wichtigste zuerst, falls die Verbindung früh abreißt
        for key in CONFIG_KEYS[:5]:
            self.read_key(key)
        self.read_status("wifi")
        for key in CONFIG_KEYS[5:]:
            self.read_key(key)
        self.read_status("led")
        self.read_status("cards")
        self.read_connection_info()

    # ---------- Schreiben ----------
    def _submit_write(self, key, label, run, target=None, once=False):
        job = Job(key, label, run, write=True, once=once)
        job.target = target
        self.link.submit(job)
        self.log(f"Vorgemerkt: {label}")

    def set_key(self, key, value, label=None):
        """Alten Wert sichern, schreiben, zur Kontrolle erneut lesen."""
        if "pass" in key.lower():
            self.journal.add_secret(value)
        label = label or f"{key} = {value}"
        backed_up = []

        async def run(link):
            if not backed_up:  # bei Wiederholung nicht den neuen Wert als alten sichern
                old = await link.get_config(key)
                secret = "pass" in key.lower()
                self.store.backup(self.address, key, "***" if secret else old,
                                  "***" if secret else value)
                backed_up.append(True)
            status = await link.change_config(key, value)
            if status == "RebootRequired":
                self.reboot_needed = True
            new = await link.get_config(key)
            self._remember(key, new)
            if new is not None and new != value and status == "Accepted":
                raise JobFailed(f"Kontrolle: Box meldet weiterhin '{new}'")
            self.log(f"{label}: erledigt" + (" (Neustart nötig, Taste R)"
                     if status == "RebootRequired" else ""), "ok")

        self._submit_write(f"set:{key}", label, run, target=value)

    def _action(self, message_id, data, label, after=None, key=None):
        async def run(link):
            await link.data_transfer(message_id, data)
            self.log(f"{label}: erledigt", "ok")
            if after:
                self.read_status(after)

        self._submit_write(key or f"do:{message_id}", label, run)

    def blink(self):
        self._action("evbBTShow", "", "Box blinken lassen")

    def set_led(self, on, level, start=p.LED_ALL_DAY[0], end=p.LED_ALL_DAY[1]):
        window = "" if (start, end) == p.LED_ALL_DAY else f", {start[:5]}–{end[:5]} UTC"
        self._action("evbLEDsIdleSet", p.led_payload(on, level, start, end),
                     f"LEDs {'an' if on else 'aus'}, {level} %{window}", after="led", key="led")

    def wifi_clear(self):
        self._action("evbWifiClear", "", "WLAN vergessen", after="wifi", key="wifi")

    def wifi_scan(self):
        async def run(link):
            data = await link.request_box_call(
                "evbWifiScan", lambda: link.data_transfer("evbWifiScan"), 30)
            self.networks = p.parse_wifi_scan(data)
            self.log(f"WLAN-Suche: {len(self.networks)} Netze (Taste w)", "ok")

        self.link.submit(Job("scan", "WLAN-Suche", run))

    def wifi_set(self, ssid, bssid, password):
        payload = p.wifi_set_payload(ssid, bssid, password)
        self.journal.add_secret(password)
        label = f"WLAN verbinden mit {ssid}"

        async def run(link):
            await link.data_transfer("evbWifiSet", payload)
            start = time.monotonic()
            while time.monotonic() - start < self.WIFI_TIMEOUT:
                await asyncio.sleep(self.WIFI_POLL)
                data = await link.data_transfer("evbWifiStatusGet")
                self._remember("wifi", data)
                st = p.parse_wifi_status(data)
                if st["code"] == "7" and st["ssid"] == ssid:
                    self.log(f"WLAN verbunden, IP {st['ip']}", "ok")
                    return
                if st["code"] == "4":
                    raise JobFailed("falsches Passwort")
                if st["code"] == "0" and time.monotonic() - start > self.WIFI_TIMEOUT / 4:
                    raise JobFailed("Box meldet 'getrennt'")
            raise JobFailed("Zeitüberschreitung beim WLAN-Aufbau")

        self._submit_write("wifi", label, run)

    def card(self, tag, add):
        label = f"Karte {tag} {'anlegen' if add else 'löschen'}"

        async def run(link):
            if add:
                enabled = await link.get_config("LocalAuthListEnabled")
                if enabled is not None and enabled.lower() != "true":
                    if await link.change_config("LocalAuthListEnabled", "true") == "RebootRequired":
                        self.reboot_needed = True
            current = p.parse_whitelist(await link.data_transfer("evbWhiteListGet"))
            if (tag in current["cards"]) != add:
                entry = {"idTag": tag}
                if add:
                    entry = {"idTagInfo": {"status": "Accepted"}, "idTag": tag}
                res = await link.call("SendLocalList", {
                    "listVersion": (current["version"] or 0) + 1,
                    "localAuthorizationList": [entry], "updateType": "Differential"})
                if res.get("status") != "Accepted":
                    raise JobFailed(f"Box meldet {res.get('status')}")
            data = await link.data_transfer("evbWhiteListGet")
            self._remember("cards", data)
            if (tag in p.parse_whitelist(data)["cards"]) != add:
                raise JobFailed("Kartenliste der Box ist unverändert")
            self.log(f"{label}: erledigt", "ok")

        self._submit_write(f"card:{tag}", label, run)

    # ---------- Firmware ----------
    def firmware_preflight(self):
        """Voraussetzungen vor der Rückfrage. Gibt (Modell, aktuelle Version) zurück."""
        if not self.firmware_url:
            raise ValueError("Keine Firmware-Adresse hinterlegt (siehe docs/FIRMWARE.md): "
                             f"{self.store.firmware_url_path}")
        p.check_firmware_url(self.firmware_url)
        if not self.link.online:
            raise ValueError("Firmware-Update nur bei stehender Verbindung")
        if self.link.pending_writes():
            raise ValueError("Erst offene Änderungen abwarten oder verwerfen (x)")
        if "evb_BootInfo" not in self.fresh:
            raise ValueError("Aktuelle Version noch nicht gelesen (r)")
        return p.check_firmware_target(self.value("evb_BootInfo"))

    def firmware_update(self):
        """Der Box die Adresse der 425v1-Datei geben; sie lädt selbst über WLAN."""
        self.firmware_preflight()
        url, confirmed_on = self.firmware_url, self.link.connects
        label = "Firmware-Update auf 425v1"

        async def run(link):
            if link.connects != confirmed_on:
                raise JobFailed("Verbindung war inzwischen weg - NICHT gesendet, bitte neu auslösen")
            boot = await link.get_config("evb_BootInfo")
            try:
                p.check_firmware_target(boot)
            except ValueError as e:
                raise JobFailed(f"NICHT gesendet: {e}")
            wifi = await link.data_transfer("evbWifiStatusGet")
            self._remember("wifi", wifi)
            if p.parse_wifi_status(wifi)["code"] != "7":
                raise JobFailed("NICHT gesendet: Box ist nicht im WLAN")
            self.store.backup(self.address, "firmware", boot, p.FIRMWARE_ONLINE_FILE)
            job.sent = True
            rejected = False
            try:
                await link.call("UpdateFirmware", {
                    "location": url, "retries": 5,
                    "retrieveDate": "2000-01-01T00:00:00.000Z", "retryInterval": 20})
                self.log("Box hat den Update-Befehl angenommen", "ok")
            except NoAnswer:
                self.log("Update-Befehl gesendet, keine Bestätigung", "warn")
            except JobFailed:
                rejected = True
                raise
            finally:
                if not rejected:
                    # wie die App: Verbindung ruhen lassen, damit nichts dazwischenfunkt
                    self.fresh.discard("evb_BootInfo")
                    link.set_paused(True)
                    self.log("Box NICHT stromlos machen!", "warn")
                    self.log("Mind. 15 min warten, bis LED ruhig, dann p und r", "warn")

        job = Job("firmware", label, run, write=True, once=True)
        self.link.submit(job)
        self.log(f"Vorgemerkt: {label}")

    def reboot(self):
        async def run(link):
            job.sent = True
            try:
                res = await link.call("Reset", {"type": "Hard"})
            except NoAnswer:
                self.log("Neustart gesendet, keine Bestätigung", "warn")
                return
            if res.get("status") != "Accepted":
                raise JobFailed(f"Box meldet {res.get('status')}")
            self.reboot_needed = False
            self.log("Box startet neu", "ok")
            self.refresh_all()

        job = Job("reboot", "Neustart der Box", run, write=True, once=True)
        # ein Neustart kommt immer hinter alle anderen Änderungen
        self.link.submit(job)
        self.log("Vorgemerkt: Neustart der Box")
