import asyncio
import json
import random
import tempfile
import unittest

from elvi import protocol as p
from elvi.app import App, CONFIG_KEYS
from elvi.store import Store
from elvi.transport import DemoBox


async def wait_until(condition, seconds):
    async def loop():
        while not condition():
            await asyncio.sleep(0.01)

    await asyncio.wait_for(loop(), seconds)


class ProtocolTest(unittest.TestCase):
    REAL = b'41[3,"1700000000000",{"status":"Accepted"}]'

    def test_real_frame(self):
        msg = [3, "1700000000000", {"status": "Accepted"}]
        self.assertEqual(p.encode(msg), self.REAL)
        self.assertEqual(p.Accumulator().feed(self.REAL), [msg])

    def test_split_and_joined(self):
        acc, out = p.Accumulator(), []
        for c in p.chunks(self.REAL * 3, 7):
            out += acc.feed(c)
        self.assertEqual(len(out), 3)

    def test_recovers_after_garbage(self):
        self.assertEqual(len(p.Accumulator().feed(b'tus":"x"}]' + self.REAL)), 1)

    def test_length_counts_bytes(self):
        msg = [2, "1", "DataTransfer", {"data": "Küche"}]
        self.assertEqual(p.Accumulator().feed(p.encode(msg)), [msg])

    def test_parsers(self):
        w = p.parse_wifi_status("7,Heimnetz,AABBCCDDEEFF,1,-46,192.168.1.50,255.255.255.0,"
                                "192.168.1.1,192.168.1.1,0.0.0.0,FE80::1")
        self.assertEqual((w["state"], w["ssid"], w["rssi"], w["ip"]),
                         ("verbunden", "Heimnetz", -46, "192.168.1.50"))
        c = p.parse_connection_info("none,{1,1,0,-47,},{0,0,1,0,3,}")
        self.assertEqual((c["active"], c["wifi_rssi"], c["sim"]), ("none", -47, False))
        self.assertEqual(p.parse_whitelist("0,250,"), {"version": 0, "max": 250, "cards": []})
        self.assertEqual(p.parse_boot_info("EV-BOX,G4,1,FW,,")["firmware"], "FW")
        nets = p.parse_wifi_scan("{A,01,1,1,-80,[WPA2,PSK]},{B,02,1,1,-40,Open}")
        self.assertEqual([(n["ssid"], n["open"]) for n in nets], [("B", True), ("A", False)])

    def test_current_limits(self):
        self.assertEqual(p.current_to_value("16", "60"), "160")
        self.assertEqual(p.current_to_value("6,5", "320", is_max=False), "65")
        for bad in ("5", "33", "abc", "nan"):
            with self.assertRaises(ValueError):
                p.current_to_value(bad)
        with self.assertRaises(ValueError):
            p.current_to_value("8", "100")
        with self.assertRaises(ValueError):
            p.current_to_value("20", "160", is_max=False)

    def test_formats(self):
        self.assertEqual(p.set_phase("0.Unknown, 12345678.RST", "STR"), "0.Unknown,12345678.STR")
        self.assertEqual(p.set_kwh("12345678.0", True), "12345678.1")
        self.assertEqual(p.set_kwh("1,12345678", False), "0,12345678")
        self.assertEqual(p.normalize_url("ws://host:8887"), "ws://host:8887/")
        with self.assertRaises(ValueError):
            p.normalize_url("http://host")
        self.assertEqual(p.wifi_set_payload("n", "AA", "pw"), "n,AA,{WPA/WPA2 PSK,,pw,,,},,")
        with self.assertRaises(ValueError):
            p.wifi_set_payload("n", "AA", "a,b")


class AdapterTest(unittest.TestCase):
    def test_parse_adapters(self):
        from elvi.bluez import parse_adapters

        class V:
            def __init__(self, value):
                self.value = value

        objects = {
            "/org/bluez": {"org.bluez.AgentManager1": {}},
            "/org/bluez/hci1": {"org.bluez.Adapter1": {
                "Address": V("66:77:88:99:AA:BB"), "Alias": V("USB"), "Powered": V(True),
                "Roles": V(["central", "peripheral"])}},
            "/org/bluez/hci0": {"org.bluez.Adapter1": {
                "Address": V("11:22:33:44:55:66"), "Powered": V(False), "Roles": V([])}},
            "/org/bluez/hci1/dev_AA_BB": {"org.bluez.Device1": {}},
        }
        adapters = parse_adapters(objects)
        self.assertEqual([a["name"] for a in adapters], ["hci0", "hci1"])
        self.assertEqual((adapters[1]["powered"], adapters[1]["le"]), (True, True))
        self.assertFalse(adapters[0]["powered"])


class SetupNeededTest(unittest.IsolatedAsyncioTestCase):
    async def test_stops_retrying_until_user_acts(self):
        from elvi.link import Link
        from elvi.transport import SetupNeeded

        class Broken:
            attempts = 0

            async def connect(self, on_data, on_lost):
                Broken.attempts += 1
                raise SetupNeeded("klassisch statt BLE")

            async def close(self):
                pass

        logs = []
        link = Link(Broken(), "code", lambda t, l="info": logs.append(t))
        link.RETRY_DELAY = 0.01
        task = asyncio.create_task(link.run())
        self.addCleanup(task.cancel)
        await asyncio.sleep(0.2)
        self.assertEqual(Broken.attempts, 1)
        self.assertIn("angehalten", link.state)
        link.set_paused(False)
        await asyncio.sleep(0.2)
        self.assertEqual(Broken.attempts, 2)


class ClassicErrorTest(unittest.TestCase):
    def test_detects_all_classic_errors(self):
        from elvi.transport import is_classic_error
        for text in ("[org.bluez.Error.BREDR.ProfileUnavailable] No more profiles to connect to",
                     "[org.bluez.Error.Failed] br-connection-sdp-search",
                     "[org.bluez.Error.Failed] br-connection-page-timeout"):
            self.assertTrue(is_classic_error(Exception(text)), text)
        self.assertFalse(is_classic_error(Exception("le-connection-abort-by-local")))


class NoBoxTest(unittest.IsolatedAsyncioTestCase):
    async def test_waits_without_box_then_connects(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        box = DemoBox(drop_rate=0, delay=0.001)
        box.SETTLE = 0.001
        app = App(None, None, box.code, Store(tmp.name, tmp.name), make_transport=lambda a: box)
        task = asyncio.create_task(app.link.run())
        self.addCleanup(task.cancel)
        app.refresh_all()
        await asyncio.sleep(0.1)
        self.assertIn("keine Box", app.link.state)
        app.select_box("de:mo:00:00:00:01")
        await wait_until(lambda: not (app.link.queue or app.link.current) and app.fresh, 10)
        self.assertEqual(app.address, "DE:MO:00:00:00:01")
        self.assertIn("evb_BootInfo", app.fresh)


class LinkTest(unittest.IsolatedAsyncioTestCase):
    async def asyncSetUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.box = DemoBox(drop_rate=0, delay=0.001)
        self.box.SETTLE = 0.001
        self.app = App(self.box, "TEST", self.box.code, Store(self.tmp.name, self.tmp.name))
        self.app.WIFI_POLL = 0.01
        link = self.app.link
        link.RETRY_DELAY, link.TIMEOUT = 0.005, 0.5
        self.task = asyncio.create_task(link.run())

    async def asyncTearDown(self):
        self.task.cancel()
        await asyncio.gather(self.task, return_exceptions=True)

    async def drain(self, seconds=30):
        link = self.app.link
        await wait_until(lambda: not (link.queue or link.current), seconds)

    def sent(self, action):
        return [m for m in self.box.received if m[0] == 2 and m[2] == action]

    async def test_read_all(self):
        self.app.refresh_all()
        await self.drain()
        for name in CONFIG_KEYS + ["wifi", "led", "cards", "conninfo"]:
            self.assertIn(name, self.app.fresh)

    async def test_everything_survives_unstable_link(self):
        random.seed(3)
        self.box.drop_rate = 0.03
        self.app.refresh_all()
        self.app.set_key("evb_MaximumStationCurrent", "160")
        self.app.set_key("evb_ServerURL", "ws://10.0.0.1:8887/")
        self.app.set_led(False, 15)
        self.app.card("ABC123", True)
        self.app.wifi_set("Neu", "AABB", "geheim")
        self.app.wifi_scan()
        await self.drain(60)
        self.assertGreater(self.app.link.connects, 1)
        self.assertEqual(self.box.config["evb_MaximumStationCurrent"], "160")
        self.assertEqual(self.box.config["evb_ServerURL"], "ws://10.0.0.1:8887/")
        self.assertEqual(self.box.cards, ["ABC123"])
        self.assertTrue(self.box.led.startswith("Off"))
        self.assertEqual(p.parse_wifi_status(self.app.value("wifi"))["ssid"], "Neu")
        self.assertEqual(len(self.app.networks), 2)
        self.assertTrue(self.app.reboot_needed)
        backup = self.app.store.backup_path.read_text()
        self.assertIn('"old": "320", "new": "160"', backup)
        self.assertNotIn("geheim", backup + self.app.store.cache_path.read_text())
        self.assertNotIn("geheim", str(self.app.logs))

    async def test_journal_records_and_redacts(self):
        self.app.wifi_set("Neu", "AABB", "geheimes-wort")
        self.app.set_key("evb_APNpass", "apn-geheim")
        self.app.read_key("evb_APNpass", announce=True)
        await self.drain()
        self.box._call("evbNeuUndFremd", "ftp://nutzer:ftp-geheim@host/x.evb")
        self.box._send([2, "x", "UpdateFirmwareStatus", "kein-objekt"])
        await asyncio.sleep(0.2)
        text = self.app.store.journal_path.read_text()
        for secret in (self.box.code, "geheimes-wort", "apn-geheim", "ftp-geheim"):
            self.assertNotIn(secret, text)
        entries = [json.loads(line) for line in text.splitlines()]
        unknown = json.dumps([e for e in entries if e.get("unbekannt")])
        self.assertIn("evbNeuUndFremd", unknown)
        self.assertIn("ftp://nutzer:***@host/x.evb", unknown)
        self.assertIn("UpdateFirmwareStatus", unknown)
        self.assertEqual({e["art"] for e in entries}, {"gesendet", "empfangen", "ereignis"})
        self.assertEqual(self.app.store.journal_path.stat().st_mode & 0o777, 0o600)

    async def test_journal_keeps_unreadable_bytes(self):
        self.app.read_key("evb_UseBackend")
        await self.drain()
        self.box.on_data(b"Muell{}")
        self.assertIn("Muell", self.app.store.journal_path.read_text())

    async def prepare_firmware(self):
        self.app.firmware_url = "ftp://nutzer:fw-geheim@host:21/firmware/G4P0425B0425v1.evb"
        self.app.refresh_all()
        await self.drain()

    async def test_firmware_update_sends_once_and_pauses(self):
        await self.prepare_firmware()
        self.app.firmware_update()
        await self.drain()
        await asyncio.sleep(0.2)
        sent = self.sent("UpdateFirmware")
        self.assertEqual(len(sent), 1)
        self.assertEqual(sent[0][3]["location"], self.app.firmware_url)
        self.assertTrue(self.app.link.paused)
        written = self.app.store.journal_path.read_text() + str(self.app.logs)
        self.assertNotIn("fw-geheim", written)

    async def test_firmware_not_resent_without_answer(self):
        await self.prepare_firmware()
        original = self.box._handle

        def swallow(uid, action, payload):
            if action == "UpdateFirmware":
                return self.box.drop()
            original(uid, action, payload)

        self.box._handle = swallow
        self.app.firmware_update()
        await asyncio.sleep(0.4)
        self.assertEqual(len(self.sent("UpdateFirmware")), 1)
        self.assertTrue(self.app.link.paused)
        self.assertFalse(self.app.link.pending_writes())

    async def test_firmware_aborts_after_reconnect(self):
        await self.prepare_firmware()
        self.app.firmware_update()
        self.box.drop()
        await asyncio.sleep(0.3)
        await self.drain()
        self.assertEqual(self.sent("UpdateFirmware"), [])

    async def test_firmware_preconditions(self):
        await self.prepare_firmware()
        self.box.wifi = "0,,,0,0,,,,,,"
        self.app.firmware_update()
        await self.drain()
        self.assertEqual(self.sent("UpdateFirmware"), [])
        for boot in ("EV-BOX,G4-X,1,P0425B0425v1,,", "EV-BOX,G4-X,1,P0428B0428v2,,",
                     "EV-BOX,G4Q-X,1,P0420B0420v1,,", "EV-BOX,G4-X,1,unklar,,", ""):
            with self.assertRaises(ValueError):
                p.check_firmware_target(boot)
        boot = "EV-BOX,G4-DEMO,12345678,P0420B0420v1.000000_U6.0.0,,"
        self.assertEqual(p.check_firmware_target(boot)[1], (420, 1))
        with self.assertRaises(ValueError):
            p.check_firmware_url("ftp://x/G4P0428B0428v2.evb")
        self.app.link.set_paused(True)
        await asyncio.sleep(0.05)
        with self.assertRaises(ValueError):
            self.app.firmware_update()

    async def test_box_call_without_call_result(self):
        original = self.box._handle

        def only_call(uid, action, payload):
            if payload.get("messageId") == "evbWifiScan":
                return self.box._call("evbWifiScan", "{A,01,1,1,-40,Open}")
            original(uid, action, payload)

        self.box._handle = only_call
        self.app.wifi_scan()
        await self.drain()
        self.assertEqual(len(self.app.networks), 1)

    async def test_select_box_from_scan(self):
        from elvi.transport import demo_scan
        other = DemoBox(drop_rate=0, delay=0.001)
        other.SETTLE = 0.001
        other.config["evb_MaximumStationCurrent"] = "100"
        self.app.scanner = demo_scan
        self.app.make_transport = lambda address: other
        self.app.link.set_paused(True)
        await asyncio.sleep(0.05)
        self.app.set_key("evb_UseBackend", "true")
        self.app.link.set_paused(False)
        devices = await self.app.scan(timeout=0)
        self.assertTrue(devices[0]["evbox"])
        self.app.select_box(devices[0]["address"], devices[0]["name"])
        await asyncio.sleep(0.1)
        await self.drain()
        self.assertEqual(self.app.value("evb_MaximumStationCurrent"), "100")
        self.assertEqual(self.app.store.config()["address"], devices[0]["address"])
        self.assertEqual(other.config["evb_UseBackend"], "false")
        self.assertFalse(self.box.connected)

    async def test_select_adapter_reconnects(self):
        made = []

        def make(address):
            made.append((address, self.app.adapter))
            return self.box

        self.app.make_transport = make
        self.app.address = "DE:MO:00:00:00:01"
        before = self.app.link.connects
        self.app.select_adapter("hci1")
        self.app.read_key("evb_UseBackend")
        await asyncio.sleep(0.2)
        await self.drain()
        self.assertEqual(made, [("DE:MO:00:00:00:01", "hci1")])
        self.assertEqual(self.app.store.config()["adapter"], "hci1")
        self.assertGreater(self.app.link.connects, before)

    async def test_key_spelling_from_box(self):
        self.app.refresh_all()
        await self.drain()
        self.assertEqual(self.app.value("evb_ConnectorCCID"), "12345678.CCID V2 Trip EU")
        self.assertEqual(self.app.value("evb_APNuser"), "")

    async def test_write_survives_stall_and_reconnects(self):
        await self.drain()
        before = self.app.link.connects
        self.box.ignore_next = 4
        self.app.set_key("evb_MaximumStationCurrent", "120")
        await asyncio.sleep(0.1)
        await self.drain(20)
        self.assertEqual(self.box.config["evb_MaximumStationCurrent"], "120")
        self.assertGreater(self.app.link.connects, before)

    async def test_late_answer_is_used(self):
        self.app.link.MAX_ATTEMPTS = 1
        self.app.link.SILENT_RECONNECT = 99
        self.box.answer_delay = 0.8
        self.app.read_key("evb_APNName")
        await self.drain()
        self.assertNotIn("evb_APNName", self.app.fresh)
        await asyncio.sleep(0.6)
        self.assertEqual(self.app.value("evb_APNName"), "m2m.example")

    async def test_led_keeps_time_window(self):
        self.app.read_status("led")
        await self.drain()
        old = p.parse_led(self.app.value("led"))
        self.assertEqual((old["start"], old["end"]), ("19:00:00Z", "05:00:00Z"))
        self.app.set_led(True, 15, old["start"], old["end"])
        await self.drain()
        self.assertEqual(self.box.led, "On,19:00:00Z,05:00:00Z,15")
        self.assertEqual(p.parse_led_window("6:30-22:00"), ("06:30:00Z", "22:00:00Z"))
        with self.assertRaises(ValueError):
            p.parse_led_window("25:00-01:00")

    async def test_card_remove(self):
        self.box.cards = ["X1"]
        self.app.card("X1", False)
        await self.drain()
        self.assertEqual(self.box.cards, [])

    async def test_newer_value_replaces_waiting_one(self):
        self.app.link.set_paused(True)
        await asyncio.sleep(0.05)
        self.app.set_key("evb_MaximumStationCurrent", "100")
        self.app.set_key("evb_MaximumStationCurrent", "130")
        self.assertEqual(self.app.effective("evb_MaximumStationCurrent"), "130")
        self.app.link.set_paused(False)
        await self.drain()
        values = [m[3]["value"] for m in self.sent("ChangeConfiguration")]
        self.assertEqual(values, ["130"])

    async def test_cancel(self):
        self.app.link.set_paused(True)
        await asyncio.sleep(0.05)
        self.app.set_key("evb_UseBackend", "true")
        self.assertEqual(self.app.link.cancel_writes(), 1)
        self.app.link.set_paused(False)
        await asyncio.sleep(0.1)
        self.assertEqual(self.sent("ChangeConfiguration"), [])

    async def test_reboot_sent_only_once(self):
        original = self.box._handle

        def swallow(uid, action, payload):
            if action == "Reset":
                return self.box.drop()
            original(uid, action, payload)

        self.box._handle = swallow
        self.app.reboot()
        await asyncio.sleep(0.3)
        self.assertEqual(len(self.sent("Reset")), 1)
        self.assertFalse(self.app.link.pending_writes())

    async def test_wrong_code_stops_retrying(self):
        self.app.link.set_code("falsch")
        self.box.drop()
        await asyncio.sleep(0.3)
        self.assertTrue(self.app.link.auth_failed)
        attempts = len(self.sent("DataTransfer"))
        await asyncio.sleep(0.2)
        self.assertEqual(len(self.sent("DataTransfer")), attempts)


if __name__ == "__main__":
    unittest.main()
