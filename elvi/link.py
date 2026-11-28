"""Hält die Verbindung am Leben und arbeitet eine Auftragsliste ab.

Aufträge bleiben stehen, bis sie erledigt sind. Reißt die Verbindung ab, wird neu
verbunden, neu angemeldet und beim unterbrochenen Auftrag weitergemacht.
"""
import asyncio
import itertools
import time
from collections import deque

from . import protocol as p
from .transport import LinkLost, SetupNeeded


# Meldungen der Box, die das Programm auswertet. Alles andere gilt als unbekannt.
KNOWN_BOX_CALLS = {"evbConnectionInfo", "evbWifiScan"}


class JobFailed(Exception):
    """Die Box hat geantwortet, aber ablehnend - Wiederholen bringt nichts."""


class NoAnswer(Exception):
    pass


class Job:
    def __init__(self, key, label, run, write=False, once=False):
        self.key = key          # gleicher key ersetzt einen noch wartenden Auftrag
        self.label = label
        self.run = run          # async run(link)
        self.write = write
        self.once = once        # nie wiederholen, sobald gesendet (Neustart, Firmware)
        self.attempts = 0
        self.sent = False
        self.cancelled = False


class Link:
    TIMEOUT = 10.0
    CONNECT_TIMEOUT = 60.0
    KEEPALIVE = 25.0
    RETRY_DELAY = 2.0
    LOGIN_TIMEOUT = 20.0
    MAX_ATTEMPTS = 5      # Abfragen ohne Antwort; Änderungen geben nie auf
    SILENT_RECONNECT = 2  # so viele Anfragen ohne jede Antwort -> neu verbinden

    def __init__(self, transport, code, log=lambda *_: None, changed=lambda: None, journal=None):
        self.t = transport
        self.code = code
        self.log = log
        self.journal = journal
        if journal:
            journal.add_secret(code)
        self.changed = changed
        self.queue = deque()
        self.current = None
        self.state = "getrennt"
        self.paused = False
        self.auth_failed = False
        self.connects = 0
        self._acc = p.Accumulator()
        self._pending = {}
        self._box_waiters = {}
        self._ids = itertools.count(int(time.time() * 1000))
        self._lost = asyncio.Event()
        self._wake = asyncio.Event()
        self._last_io = 0.0
        self._send_lock = asyncio.Lock()
        self._tasks = set()
        self._next_transport = None
        self.on_late = lambda action, payload, result: None  # verspätete Antworten
        self._expired = {}   # uid -> (action, payload) für Anfragen ohne rechtzeitige Antwort
        self._silent = 0     # Anfragen in Folge, auf die nichts mehr kam
        self.blocked = None  # Grund, warum ohne Eingriff kein Verbindungsversuch sinnvoll ist

    @property
    def online(self):
        return self.state == "angemeldet"

    # ---------- Aufträge ----------
    def submit(self, job):
        for old in list(self.queue):
            if old.key == job.key:
                self.queue.remove(old)
        if job.write:  # Änderungen vor reinen Abfragen, in Eingabereihenfolge, Neustart zuletzt
            pos = next((i for i, j in enumerate(self.queue)
                        if not j.write or j.key == "reboot"), len(self.queue))
            self.queue.insert(pos, job)
        else:
            self.queue.append(job)
        self._wake.set()
        self.changed()

    def cancel_writes(self):
        gone = [j for j in self.queue if j.write]
        for j in gone:
            self.queue.remove(j)
        if self.current and self.current.write:
            self.current.cancelled = True
        self.changed()
        return len(gone)

    def pending_writes(self):
        jobs = ([self.current] if self.current else []) + list(self.queue)
        return [j for j in jobs if j.write and not j.cancelled]

    def set_paused(self, paused):
        self.paused = paused
        if not paused:
            self.blocked = None
        if paused:
            self._on_lost()
        self._wake.set()

    def switch_transport(self, transport):
        """Andere Box: laufende Verbindung beenden, danach mit der neuen weitermachen."""
        if self.t is None:
            self.t = transport
        else:
            self._next_transport = transport
            self._on_lost()
        self._expired.clear()
        self.auth_failed = False
        self.blocked = None
        self._wake.set()

    def set_code(self, code):
        self.code = code
        if self.journal:
            self.journal.add_secret(code)
        self.auth_failed = False
        self._wake.set()

    # ---------- Senden / Empfangen ----------
    def _on_data(self, data):
        self._last_io = time.monotonic()
        self._silent = 0
        messages = self._acc.feed(data)
        self._record_dropped(self._acc.dropped)
        self._acc.dropped = []
        for msg in messages:
            self._handle(msg)

    def _record(self, kind, content, unknown=False):
        if self.journal:
            self.journal.write(kind, content, unknown)

    def _record_dropped(self, pieces):
        for raw in pieces:
            self._record("verworfen", raw.decode(errors="backslashreplace"), True)

    def _handle(self, msg):
        if msg[0] in (3, 4):
            fut = self._pending.pop(str(msg[1]), None)
            late = self._expired.pop(str(msg[1]), None) if fut is None else None
            self._record("empfangen", msg, unknown=fut is None and late is None)
            if fut and not fut.done():
                fut.set_result(msg)
            elif late and msg[0] == 3:
                self.on_late(late[0], late[1], msg[2])
        elif msg[0] == 2 and len(msg) >= 4 and isinstance(msg[3], dict):
            message_id = str(msg[3].get("messageId", msg[2]))
            data = msg[3].get("data", "")
            unknown = msg[2] != "DataTransfer" or message_id not in KNOWN_BOX_CALLS
            self._record("empfangen", msg, unknown)
            self.log(f"Unbekannte Meldung {message_id} (mitgeschrieben)" if unknown
                     else f"Box meldet {message_id}", "warn" if unknown else "info")
            fut = self._box_waiters.pop(message_id, None)
            if fut and not fut.done():
                fut.set_result(data)
            # Antwortformat der Original-App (mit Aktionsname)
            self._spawn(self._ack([3, msg[1], msg[2], {"status": "Accepted"}]))
        else:
            self._record("empfangen", msg, True)
            self.log("Unbekannte Nachricht der Box (mitgeschrieben)", "warn")

    def _spawn(self, coro):
        task = asyncio.get_running_loop().create_task(coro)
        self._tasks.add(task)
        task.add_done_callback(self._tasks.discard)

    async def _ack(self, msg):
        try:
            await self._send(msg)
        except Exception:
            pass

    async def _send(self, msg):
        async with self._send_lock:  # Stücke zweier Nachrichten nie mischen
            self._record("gesendet", msg)
            for chunk in p.chunks(p.encode(msg)):
                if self._lost.is_set():
                    raise LinkLost("Verbindung getrennt")
                try:
                    await asyncio.wait_for(self.t.write(chunk), self.TIMEOUT)
                except LinkLost:
                    raise
                except Exception as e:
                    raise LinkLost(f"Senden fehlgeschlagen: {e or type(e).__name__}")
        self._last_io = time.monotonic()

    async def _await(self, fut, timeout):
        lost = asyncio.ensure_future(self._lost.wait())
        try:
            done, _ = await asyncio.wait({fut, lost}, timeout=timeout,
                                         return_when=asyncio.FIRST_COMPLETED)
        finally:
            lost.cancel()
        if fut in done:
            return fut.result()
        if self._lost.is_set():
            raise LinkLost("Verbindung getrennt")
        raise NoAnswer("keine Antwort")

    async def call(self, action, payload, timeout=None):
        uid = str(next(self._ids))
        fut = asyncio.get_running_loop().create_future()
        self._pending[uid] = fut
        try:
            await self._send([2, uid, action, payload])
            msg = await self._await(fut, timeout or self.TIMEOUT)
        except NoAnswer:
            self._silent += 1
            self._expired[uid] = (action, payload)
            while len(self._expired) > 50:
                self._expired.pop(next(iter(self._expired)))
            raise
        finally:
            self._pending.pop(uid, None)
        if msg[0] == 4:
            if msg[2] == "SecurityError":
                raise LinkLost("Anmeldung abgelaufen")
            raise JobFailed(f"{msg[2]}: {msg[3] if len(msg) > 3 else ''}")
        return msg[2] if isinstance(msg[2], dict) else {}

    # ---------- Befehle ----------
    async def data_transfer(self, message_id, data="", timeout=None):
        res = await self.call("DataTransfer",
                              {"messageId": message_id, "vendorId": "EV-BOX", "data": data},
                              timeout)
        if res.get("status") != "Accepted":
            raise JobFailed(f"{message_id}: {res.get('status')}")
        return res.get("data", "")

    async def get_config(self, key):
        """Wert eines Schlüssels, None wenn die Box ihn nicht kennt."""
        res = await self.call("GetConfiguration", {"key": [key]})
        # Die Box schreibt manche Schlüssel anders (evb_ConnectorCcid, evb_APNUser)
        for item in res.get("configurationKey", []):
            if str(item.get("key", "")).lower() == key.lower():
                return item.get("value", "")
        return None

    async def change_config(self, key, value):
        res = await self.call("ChangeConfiguration", {"key": key, "value": value})
        status = res.get("status")
        if status not in ("Accepted", "RebootRequired"):
            raise JobFailed(f"Box meldet {status}")
        return status

    async def request_box_call(self, message_id, trigger, timeout):
        """Anstoßen und auf die Meldung warten, die die Box von sich aus schickt."""
        fut = asyncio.get_running_loop().create_future()
        self._box_waiters[message_id] = fut
        try:
            try:
                await trigger()
            except NoAnswer:
                pass  # manche Anfragen werden nur durch die Meldung selbst beantwortet
            return await self._await(fut, timeout)
        finally:
            self._box_waiters.pop(message_id, None)

    # ---------- Hauptschleife ----------
    def _on_lost(self):
        self._lost.set()
        self._wake.set()

    def _set_state(self, state):
        self.state = state
        self.changed()

    async def _idle(self, seconds):
        self._wake.clear()
        try:
            await asyncio.wait_for(self._wake.wait(), seconds)
        except asyncio.TimeoutError:
            pass

    async def run(self):
        try:
            while True:
                if self._next_transport:
                    await self.t.close()
                    self.t, self._next_transport = self._next_transport, None
                if self.paused or self.auth_failed or self.blocked or not self.code or self.t is None:
                    self._set_state("pausiert" if self.paused else
                                    "angehalten – siehe Protokoll, dann p" if self.blocked else
                                    "keine Box gewählt (s)" if self.t is None else
                                    "Kennung falsch" if self.auth_failed else "Kennung fehlt")
                    await self._idle(1)
                    continue
                try:
                    await self._session()
                except asyncio.CancelledError:
                    raise
                except SetupNeeded as e:
                    self.blocked = str(e)
                    self.log(str(e), "error")
                except Exception as e:
                    if not self.paused:
                        self.log(f"Verbindung: {e or type(e).__name__}", "warn")
                await self.t.close()
                if not (self.paused or self.auth_failed or self.blocked or self._next_transport):
                    self._set_state("getrennt")
                    await asyncio.sleep(self.RETRY_DELAY)
        finally:
            if self.t:
                await self.t.close()

    async def _session(self):
        self._lost.clear()
        self._silent = 0
        self._record_dropped(self._acc.clear())  # Reste der abgerissenen Verbindung
        self._set_state("verbinde …")
        await asyncio.wait_for(self.t.connect(self._on_data, self._on_lost), self.CONNECT_TIMEOUT)
        if self._lost.is_set():
            raise LinkLost("Verbindung sofort wieder getrennt")
        self._set_state("melde an …")
        try:
            await self.data_transfer("evbBTConnect", f"Android,{self.code}", self.LOGIN_TIMEOUT)
        except JobFailed:
            self.auth_failed = True
            self.log("Anmeldung abgelehnt - Kennung prüfen (Taste c)", "error")
            return
        self.connects += 1
        self._set_state("angemeldet")
        self.log("Verbunden und angemeldet", "ok")

        while not self._lost.is_set():
            if self.queue:
                await self._run_next()
            elif time.monotonic() - self._last_io >= self.KEEPALIVE:
                await self.get_config("evb_UseBackend")
            else:
                await self._idle(1)
        if not (self.paused or self._next_transport):
            raise LinkLost("Verbindung getrennt")

    async def _run_next(self):
        job = self.current = self.queue.popleft()
        self.changed()
        retry = reconnect = False
        try:
            await job.run(self)
        except JobFailed as e:
            self.log(f"{job.label}: {e}", "error")
        except NoAnswer:
            job.attempts += 1
            retry = job.write or job.attempts < self.MAX_ATTEMPTS
            reconnect = self._silent >= self.SILENT_RECONNECT
            self.log(f"{job.label}: keine Antwort" + (
                " - Box reagiert nicht, verbinde neu" if reconnect and retry else
                "" if retry else " - aufgegeben"), "warn" if retry else "error")
        except (LinkLost, asyncio.CancelledError):
            retry = True
            raise
        except Exception as e:  # unerwartetes Antwortformat o. ä.
            self.log(f"{job.label}: {type(e).__name__}: {e}", "error")
        finally:
            self.current = None
            if retry and job.once and job.sent:
                self.log(f"{job.label}: gesendet, Bestätigung fehlt - wird nicht wiederholt", "warn")
                retry = False
            replaced = any(j.key == job.key for j in self.queue)
            if retry and not job.cancelled and not replaced:
                self.queue.appendleft(job)
            self.changed()
        if reconnect:
            self._silent = 0
            raise LinkLost("Box antwortet nicht mehr")
