"""Curses-Oberfläche: alles in einer Ansicht, Änderungen auch ohne Verbindung vormerken."""
import asyncio
import curses
import re
import textwrap
import time

from . import protocol as p


class Row:
    def __init__(self, hotkey, label, names, show, edit=None):
        self.hotkey = hotkey
        self.label = label
        self.names = names      # Cache-Namen, aus denen die Anzeige entsteht
        self.show = show        # show(app) -> Text
        self.edit = edit        # async edit(ui)


class Cancel(Exception):
    pass


def key_text(app, name, fmt=str):
    if name not in app.values:
        return "…"
    v = app.value(name)
    if v is None:
        return "(Box kennt den Schlüssel nicht)"
    try:
        return fmt(v) if v != "" else "(leer)"
    except Exception:
        return v


def on_off(v):
    return "ja" if v.lower() == "true" else "nein"


def autostart_text(v):
    return "aus" if v.lower() in ("", "false") else f"an (Karte {v})"


def wifi_text(v):
    s = p.parse_wifi_status(v)
    if s["code"] != "7":
        return s["state"] + (f" ({s['ssid']})" if s["ssid"] else "")
    return f"{s['ssid']}  {s['rssi']} dBm  IP {s['ip']}"


def conn_text(v):
    c = p.parse_connection_info(v)
    parts = [f"aktiv: {c['active']}"]
    if c["wifi_rssi"] is not None:
        parts.append(f"WLAN {c['wifi_rssi']} dBm")
    parts.append("SIM vorhanden" if c["sim"] else "keine SIM")
    return ", ".join(parts)


def led_text(v):
    s = p.parse_led(v)
    window = ("ganztägig" if (s["start"], s["end"]) == p.LED_ALL_DAY
              else f"{s['start'][:5]}–{s['end'][:5]} UTC")
    return f"{'an' if s['on'] else 'aus'}, {s['level']} %, {window}"


def cards_text(v):
    w = p.parse_whitelist(v)
    return f"{len(w['cards'])} von {w['max'] or '?'}" + (
        f": {', '.join(w['cards'])}" if w["cards"] else "")


def boot_text(v):
    b = p.parse_boot_info(v)
    return f"{b['model']}  SN {b['serial']}  FW {b['firmware']}"


# ---------- Eingaben ----------
def current_editor(key, other, is_max, title):
    async def edit(ui):
        other_value = ui.app.effective(other)
        if other_value is None and not is_max:
            raise ValueError("Maximalstrom noch unbekannt - erst lesen lassen")
        old = ui.app.effective(key)
        text = await ui.prompt(f"{title} in Ampere (6-32)",
                               f"{int(old) / 10:g}" if old and old.isdigit() else "")
        value = p.current_to_value(text, other_value, is_max)
        warn = "Nie höher als Absicherung und Zuleitung erlauben!"
        await ui.confirm(f"{title} auf {p.format_current(value)} setzen?", warn)
        ui.app.set_key(key, value, f"{title} = {p.format_current(value)}")

    return edit


async def edit_url(ui):
    old = ui.app.effective("evb_ServerURL") or "ws://"
    url = p.normalize_url(await ui.prompt("Backend-URL (evcc: Port 8887, Home Assistant: 9000)", old))
    await ui.confirm(f"Backend-URL auf {url} setzen?")
    ui.app.set_key("evb_ServerURL", url)
    if (ui.app.effective("evb_UseBackend") or "").lower() != "true":
        if await ui.yesno("Das Backend ist aus. Auch gleich einschalten?"):
            ui.app.set_key("evb_UseBackend", "true", "Backend einschalten")


async def edit_use_backend(ui):
    new = "false" if (ui.app.effective("evb_UseBackend") or "").lower() == "true" else "true"
    verb = "einschalten" if new == "true" else "ausschalten"
    await ui.confirm(f"Backend {verb}?")
    ui.app.set_key("evb_UseBackend", new, f"Backend {verb}")


async def edit_wifi(ui):
    app = ui.app
    options = [("scan", "Netze suchen (Ergebnis danach hier auswählen)")]
    for n in app.networks or []:
        options.append((n, f"{n['ssid']:<24.24} {n['rssi']:>4} dBm  {'offen' if n['open'] else 'gesichert'}"))
    options += [("manual", "Netz von Hand eingeben"), ("clear", "WLAN vergessen"),
                ("read", "Status neu lesen")]
    choice = await ui.choose("WLAN", options)
    if choice == "scan":
        app.wifi_scan()
    elif choice == "read":
        app.read_status("wifi")
    elif choice == "clear":
        await ui.confirm("WLAN wirklich vergessen?", "Die Box ist danach nicht mehr im Netz.", True)
        app.wifi_clear()
    else:
        if choice == "manual":
            ssid = await ui.prompt("SSID")
            bssid = (await ui.prompt("BSSID (MAC des Access Points, z. B. AABBCCDDEEFF)")).strip()
            is_open = False
        else:
            ssid, bssid, is_open = choice["ssid"], choice["bssid"], choice["open"]
        password = "" if is_open else await ui.prompt(f"Passwort für {ssid} (leer = offenes Netz)",
                                                       secret=True)
        p.wifi_set_payload(ssid, bssid, password)
        await ui.confirm(f"Box mit WLAN '{ssid}' verbinden?")
        app.wifi_set(ssid, bssid, password)


async def edit_led(ui):
    options = [((True, n), f"an, {n} %") for n in p.LED_LEVELS]
    options.append(((False, 15), "aus"))
    on, level = await ui.choose("LEDs im Leerlauf", options)
    current = ui.app.value("led")
    old = p.parse_led(current) if current else None
    start, end = p.LED_ALL_DAY
    if on:
        windows = []
        if old and (old["start"], old["end"]) != p.LED_ALL_DAY:
            windows.append(((old["start"], old["end"]),
                            f"wie bisher: {old['start'][:5]}–{old['end'][:5]} UTC"))
        windows += [(p.LED_ALL_DAY, "ganztägig"), ("own", "eigenes Zeitfenster (UTC)")]
        choice = await ui.choose("Wann sollen die LEDs leuchten? (Box rechnet in UTC)", windows)
        if choice == "own":
            choice = p.parse_led_window(await ui.prompt("Zeitfenster UTC, z. B. 18:00-04:00"))
        start, end = choice
    elif old:
        start, end = old["start"], old["end"]
    ui.app.set_led(on, level, start, end)


async def edit_cards(ui):
    v = ui.app.value("cards")
    cards = p.parse_whitelist(v)["cards"] if v is not None else []
    options = [("add", "Karte anlegen")] + [(c, f"löschen: {c}") for c in cards]
    options.append(("read", "Liste neu lesen"))
    choice = await ui.choose("RFID-Karten (ungetestet an echter Box)", options)
    if choice == "read":
        ui.app.read_status("cards")
        return
    if choice == "add":
        tag = (await ui.prompt("Karten-ID (max. 20 Zeichen)")).strip()
        if not (0 < len(tag) <= 20 and tag.isalnum()):
            raise ValueError("Karten-ID: 1 bis 20 Buchstaben/Ziffern")
        await ui.confirm(f"Karte {tag} anlegen?")
        ui.app.card(tag, True)
    else:
        await ui.confirm(f"Karte {choice} löschen?")
        ui.app.card(choice, False)


async def edit_autostart(ui):
    choice = await ui.choose("Autostart (Laden ohne Karte)", [
        ("999999", "an (Karten-ID 999999)"), ("own", "an mit eigener Karten-ID"),
        ("false", "aus")])
    if choice == "own":
        choice = (await ui.prompt("Karten-ID für Autostart")).strip()
        if not (0 < len(choice) <= 20 and choice.isalnum()):
            raise ValueError("Karten-ID: 1 bis 20 Buchstaben/Ziffern")
    await ui.confirm(f"Autostart: {autostart_text(choice)}?")
    ui.app.set_key("evb_AutoStart", choice, f"Autostart {autostart_text(choice)}")


async def edit_phase(ui):
    old = ui.app.effective("ConnectorPhaseRotation")
    if not old:
        raise ValueError("Phasenrotation noch unbekannt - erst lesen lassen")
    phase = await ui.choose("Phasenfolge", [(x, x) for x in p.PHASES])
    value = p.set_phase(old, phase)
    await ui.confirm(f"Phasenfolge auf {phase} setzen?", "Nur passend zur Verdrahtung ändern.", True)
    ui.app.set_key("ConnectorPhaseRotation", value)


async def edit_kwh(ui):
    old = ui.app.effective("evb_ConnectorKWhMeterAddress")
    if not old:
        raise ValueError("Zählerwert noch unbekannt - erst lesen lassen")
    present = await ui.choose("kWh-Zähler eingebaut?", [(True, "ja"), (False, "nein")])
    value = p.set_kwh(old, present)
    await ui.confirm(f"kWh-Zähler: {'ja' if present else 'nein'}?")
    ui.app.set_key("evb_ConnectorKWhMeterAddress", value)


def text_editor(key, title):
    async def edit(ui):
        value = await ui.prompt(title, ui.app.effective(key) or "")
        await ui.confirm(f"{title} auf '{value}' setzen?")
        ui.app.set_key(key, value)

    return edit


async def edit_adapter(ui):
    app = ui.app
    try:
        adapters = await app.adapter_lister()
    except Exception as e:
        raise ValueError(f"Adapter nicht lesbar: {e or type(e).__name__}")
    options = [(None, "Standard (von BlueZ gewählt)")]
    for ad in adapters:
        state = "" if ad["powered"] else "  AUS"
        le = "" if ad["le"] else "  kein BLE"
        current = "  ← aktuell" if ad["name"] == app.adapter else ""
        options.append((ad, f"{ad['name']}  {ad['address']}  {ad['alias']}{state}{le}{current}"))
    choice = await ui.choose(f"{len(adapters)} Bluetooth-Adapter", options)
    if choice is not None and not choice["powered"]:
        raise ValueError(f"{choice['name']} ist ausgeschaltet: bluetoothctl select "
                         f"{choice['address']} und dann power on")
    app.select_adapter(choice["name"] if choice else None)


async def edit_firmware(ui):
    model, version = ui.app.firmware_preflight()
    old, new = p.format_version(version), p.format_version(p.FIRMWARE_ONLINE_VERSION)
    await ui.confirm(f"{model}: Firmware {old} auf {new} aktualisieren?",
                     "Fehlschlag kann die Box unbrauchbar machen. Nicht stromlos machen, "
                     "nicht laden.", True)
    if (await ui.prompt("Zum Starten UPDATE eintippen")).strip() != "UPDATE":
        raise ValueError("Firmware-Update abgebrochen")
    ui.app.firmware_update()


async def edit_raw(ui):
    key = (await ui.prompt("Schlüssel (z. B. evb_APNpass)")).strip()
    if not key:
        raise Cancel
    choice = await ui.choose(key, [("get", "lesen"), ("set", "schreiben")])
    if choice == "get":
        ui.app.read_key(key, announce=True)
        return
    value = await ui.prompt(f"Neuer Wert für {key}", secret="pass" in key.lower())
    await ui.confirm(f"{key} direkt schreiben?",
                     "Ohne Prüfung! Kann Laden oder Schutzfunktionen beeinträchtigen.", True)
    ui.app.set_key(key, value, f"{key} (direkt)")


def simple(key, fmt=str):
    return lambda app: key_text(app, key, fmt)


def build_rows():
    return [
        "Gerät",
        Row("s", "Box", [], lambda a: a.address or "keine gewählt – s drücken", None),
        Row("A", "Bluetooth-Adapter", [], lambda a: a.adapter or "Standard", edit_adapter),
        Row("", "Modell", ["evb_BootInfo"], simple("evb_BootInfo", boot_text)),
        Row("F", "Firmware-Update", [], lambda a: "online auf 425v1", edit_firmware),
        "Backend (OCPP)",
        Row("u", "Server-URL", ["evb_ServerURL"], simple("evb_ServerURL"), edit_url),
        Row("o", "Ladestation online", ["evb_UseBackend"], simple("evb_UseBackend", on_off),
            edit_use_backend),
        "Ladestrom",
        Row("M", "Maximalstrom", ["evb_MaximumStationCurrent"],
            simple("evb_MaximumStationCurrent", p.format_current),
            current_editor("evb_MaximumStationCurrent", "evb_MinimumChargeCurrent", True,
                           "Maximalstrom")),
        Row("m", "Minimalstrom", ["evb_MinimumChargeCurrent"],
            simple("evb_MinimumChargeCurrent", p.format_current),
            current_editor("evb_MinimumChargeCurrent", "evb_MaximumStationCurrent", False,
                           "Minimalstrom")),
        "Netzwerk",
        Row("w", "WLAN", ["wifi"], simple("wifi", wifi_text), edit_wifi),
        Row("", "Verbindung", ["conninfo"], simple("conninfo", conn_text)),
        Row("", "Mobilfunk APN", ["evb_APNName"], simple("evb_APNName"),
            text_editor("evb_APNName", "APN-Name")),
        Row("", "APN-Benutzer", ["evb_APNuser"], simple("evb_APNuser"),
            text_editor("evb_APNuser", "APN-Benutzer")),
        "Bedienung",
        Row("a", "Autostart", ["evb_AutoStart"], simple("evb_AutoStart", autostart_text),
            edit_autostart),
        Row("k", "RFID-Karten", ["cards"], simple("cards", cards_text), edit_cards),
        Row("l", "LEDs", ["led"], simple("led", led_text), edit_led),
        "Installation",
        Row("h", "Phasenfolge", ["ConnectorPhaseRotation"],
            simple("ConnectorPhaseRotation", p.connector_phase), edit_phase),
        Row("z", "kWh-Zähler", ["evb_ConnectorKWhMeterAddress"],
            simple("evb_ConnectorKWhMeterAddress",
                   lambda v: "ja" if p.kwh_present(v) else "nein"), edit_kwh),
        Row("", "Fehlerstromschutz", ["evb_ConnectorCCID"], simple("evb_ConnectorCCID")),
        Row("", "AC-Schutz (0=an)", ["evb_ConnectorCCIDAC"], simple("evb_ConnectorCCIDAC")),
        Row("e", "Beliebiger Schlüssel", [], lambda a: "lesen / schreiben", edit_raw),
    ]


# jede Zeile muss in 80 Spalten passen
HELP = ("↑↓ wählen  Enter ändern  s Box suchen  A Adapter  r lesen  b blinken",
        "R Neustart  x Vorgemerktes verwerfen  p Pause  c Kennung  q Ende")


class UI:
    def __init__(self, screen, app):
        self.scr = screen
        self.app = app
        self.rows = build_rows()
        self.selectable = [i for i, r in enumerate(self.rows) if isinstance(r, Row)]
        self.sel = 0
        self.top = 0
        self.keys = asyncio.Queue()
        self.modal = None       # Zeichenfunktion des offenen Dialogs
        self.dirty = True
        self.running = True
        self.colors = {}

    # ---------- Zeichnen ----------
    def setup(self):
        try:
            curses.curs_set(0)
        except curses.error:
            pass
        self.scr.nodelay(True)
        self.scr.keypad(True)
        if curses.has_colors():
            curses.use_default_colors()
            for i, (name, fg) in enumerate([("ok", curses.COLOR_GREEN), ("warn", curses.COLOR_YELLOW),
                                            ("error", curses.COLOR_RED), ("head", curses.COLOR_CYAN)], 1):
                curses.init_pair(i, fg, -1)
                self.colors[name] = curses.color_pair(i)

    def color(self, name):
        return self.colors.get(name, 0)

    def put(self, y, x, text, attr=0, width=None):
        h, w = self.scr.getmaxyx()
        room = w - x if width is None else min(width, w - x)
        if 0 <= y < h and room > 0:
            text = "".join(c if c.isprintable() else "?" for c in str(text))
            try:
                self.scr.addnstr(y, x, text, room, attr)
            except curses.error:  # letzte Zelle des Bildschirms
                pass

    def draw(self):
        self.scr.erase()
        h, w = self.scr.getmaxyx()
        if h < 16 or w < 50:
            self.put(0, 0, "Fenster zu klein (mind. 50x16)")
            if self.modal:
                self.modal()
            self.scr.refresh()
            return
        app, link = self.app, self.app.link
        state_attr = self.color("ok" if link.online else
                                "error" if link.auth_failed else "warn") | curses.A_BOLD
        self.put(0, 0, "EVBox Elvi", curses.A_BOLD)
        self.put(0, 12, app.address or "keine Box")
        self.put(0, 32, f"● {link.state}", state_attr)
        pending = link.pending_writes()
        reads = len(link.queue) + bool(link.current) - len(pending)
        info = f"Änderungen offen: {len(pending)}  Abfragen offen: {max(reads, 0)}"
        self.put(1, 0, info, self.color("warn") if pending else curses.A_DIM)
        if app.reboot_needed:
            self.put(1, len(info) + 3, "Neustart nötig (R)", self.color("error") | curses.A_BOLD)

        log_h = max(3, min(8, h // 4))
        queue_lines = min(len(pending), 3)
        list_h = h - 3 - log_h - queue_lines - len(HELP) - 1
        sel_index = self.selectable[self.sel]
        if sel_index < self.top + 1:
            self.top = max(0, sel_index - 1)
        if sel_index >= self.top + list_h:
            self.top = sel_index - list_h + 1
        self.top = max(0, min(self.top, len(self.rows) - list_h))

        y = 2
        for i in range(self.top, min(len(self.rows), self.top + list_h)):
            row = self.rows[i]
            if isinstance(row, str):
                self.put(y, 0, f"── {row} " + "─" * w, self.color("head"))
            else:
                selected = i == sel_index
                attr = curses.A_REVERSE if selected else 0
                key = f"[{row.hotkey}]" if row.hotkey else "   "
                waiting = [j for j in pending if any(
                    j.key == f"set:{n}" or j.key.startswith(f"{n.rstrip('s')}:") or j.key == n
                    for n in row.names)]
                text = row.show(app)
                stale = row.names and not any(n in app.fresh for n in row.names) and text != "…"
                value_attr = attr | (curses.A_DIM if stale else 0)
                self.put(y, 0, f" {key} {row.label:<22}", attr)
                if waiting:
                    target = getattr(waiting[-1], "target", None)
                    text = f"{text}  → vorgemerkt" + (f": {target}" if target is not None else "")
                    value_attr = attr | self.color("warn")
                elif stale:
                    text += "  (alter Stand)"
                self.put(y, 28, text.ljust(w), value_attr)
            y += 1

        y = 2 + list_h
        for job in pending[:queue_lines]:
            mark = "▶" if job is link.current else "·"
            self.put(y, 0, f" {mark} {job.label}", self.color("warn"))
            y += 1
        self.put(y, 0, "── Protokoll " + "─" * w, self.color("head"))
        for t, level, text in list(app.logs)[-log_h:]:
            y += 1
            self.put(y, 0, f" {t} {text}", self.color(level))
        for i, line in enumerate(HELP):
            self.put(h - len(HELP) + i, 0, line, curses.A_DIM)
        if self.modal:
            self.modal()
        self.scr.refresh()

    def box(self, lines, title):
        """Zentrierter Dialog. lines: Liste aus (Text, Attribut)."""
        h, w = self.scr.getmaxyx()
        width = min(w, max(40, max([len(t) for t, _ in lines] + [len(title)]) + 6))
        height = min(h, len(lines) + 4)
        top, left = (h - height) // 2, (w - width) // 2
        inner = width - 2
        self.put(top, left, "┌" + "─" * inner + "┐")
        for y in range(1, height - 1):
            self.put(top + y, left, "│" + " " * inner + "│")
        self.put(top + height - 1, left, "└" + "─" * inner + "┘")
        self.put(top + 1, left + 3, title, curses.A_BOLD, inner - 3)
        for i, (text, attr) in enumerate(lines[:height - 4]):
            self.put(top + 3 + i, left + 3, text, attr, inner - 3)

    # ---------- Dialoge ----------
    async def next_key(self):
        self.dirty = True
        return await self.keys.get()

    async def prompt(self, title, default="", secret=False):
        text, pos, show = default, len(default), False

        def render():
            shown = text if (show or not secret) else "•" * len(text)
            width = max(20, self.scr.getmaxyx()[1] - 12)
            start = max(0, pos - width + 1)
            shown = shown + " "
            lines = [(shown[start:start + width], curses.A_UNDERLINE), ("", 0),
                     ("Enter übernehmen, Esc abbrechen, Strg-U leeren" +
                      (", Tab anzeigen" if secret else ""), curses.A_DIM)]
            self.box(lines, title)
            h, w = self.scr.getmaxyx()
            bw = min(w, max(40, max([len(t) for t, _ in lines] + [len(title)]) + 6))
            self.put((h - min(h, 7)) // 2 + 3, (w - bw) // 2 + 3 + pos - start,
                     shown[pos], curses.A_REVERSE)

        self.modal = render
        try:
            while True:
                k = await self.next_key()
                if k in ("\n", "\r", curses.KEY_ENTER):
                    return text
                if k == "\x1b":
                    raise Cancel
                if k in (curses.KEY_BACKSPACE, "\x7f", "\b"):
                    if pos:
                        text, pos = text[:pos - 1] + text[pos:], pos - 1
                elif k == curses.KEY_DC:
                    text = text[:pos] + text[pos + 1:]
                elif k == curses.KEY_LEFT:
                    pos = max(0, pos - 1)
                elif k == curses.KEY_RIGHT:
                    pos = min(len(text), pos + 1)
                elif k == curses.KEY_HOME:
                    pos = 0
                elif k == curses.KEY_END:
                    pos = len(text)
                elif k == "\x15":
                    text, pos = "", 0
                elif k == "\t":
                    show = not show
                elif isinstance(k, str) and k.isprintable():
                    text, pos = text[:pos] + k + text[pos:], pos + 1
        finally:
            self.modal = None
            self.dirty = True

    async def choose(self, title, options):
        sel = 0

        def render():
            room = max(3, self.scr.getmaxyx()[0] - 6)
            start = max(0, min(sel - room // 2, len(options) - room))
            lines = [(f" {label} ", curses.A_REVERSE if i == sel else 0)
                     for i, (_, label) in enumerate(options)][start:start + room]
            self.box(lines + [("Enter wählen, Esc zurück", curses.A_DIM)], title)

        self.modal = render
        try:
            while True:
                k = await self.next_key()
                if k == curses.KEY_UP:
                    sel = (sel - 1) % len(options)
                elif k == curses.KEY_DOWN:
                    sel = (sel + 1) % len(options)
                elif k in ("\n", "\r", curses.KEY_ENTER):
                    return options[sel][0]
                elif k in ("\x1b", "q"):
                    raise Cancel
        finally:
            self.modal = None
            self.dirty = True

    async def yesno(self, question, warning="", danger=False):
        def render():
            width = max(30, min(70, self.scr.getmaxyx()[1] - 8))
            lines = [(part, 0) for part in textwrap.wrap(question, width)]
            attr = self.color("error" if danger else "warn")
            lines += [(part, attr) for part in textwrap.wrap(warning, width)]
            hint = "Zum Bestätigen J (groß) drücken" if danger else "j = ja"
            self.box(lines + [("", 0), (f"{hint}, n/Esc = nein", curses.A_DIM)], "Bestätigen")

        self.modal = render
        try:
            while True:
                k = await self.next_key()
                if k == "J" or (k in ("j", "y") and not danger):
                    return True
                if k in ("n", "N", "\x1b"):
                    return False
        finally:
            self.modal = None
            self.dirty = True

    async def confirm(self, question, warning="", danger=False):
        if not await self.yesno(question, warning, danger):
            raise Cancel

    # ---------- Tasten ----------
    async def handle(self, k):
        app, link = self.app, self.app.link
        row = self.rows[self.selectable[self.sel]]
        if k == curses.KEY_UP:
            self.sel = (self.sel - 1) % len(self.selectable)
        elif k == curses.KEY_DOWN:
            self.sel = (self.sel + 1) % len(self.selectable)
        elif k == "s" or (k in ("\n", "\r", curses.KEY_ENTER) and row.hotkey == "s"):
            await self.choose_box()
        elif k in ("\n", "\r", curses.KEY_ENTER):
            if row.edit:
                await row.edit(self)
            else:
                for name in row.names:
                    if name == "conninfo":
                        app.read_connection_info()
                    else:
                        app.read_key(name)
        elif k in ("q", "\x03"):
            if link.pending_writes():
                await self.confirm("Beenden? Offene Änderungen gehen verloren.")
            self.running = False
        elif k == "r":
            app.refresh_all()
        elif k == "b":
            app.blink()
        elif k == "R":
            await self.confirm("Box neu starten?", "Ein laufender Ladevorgang wird abgebrochen.", True)
            app.reboot()
        elif k == "x":
            if link.pending_writes():
                await self.confirm("Alle vorgemerkten Änderungen verwerfen?",
                                   "Bereits Gesendetes lässt sich nicht zurückholen.")
                link.cancel_writes()
                app.log("Vorgemerkte Änderungen verworfen", "warn")
        elif k == "p" and link.blocked:
            link.set_paused(False)
            app.log("Neuer Verbindungsversuch")
        elif k == "p":
            link.set_paused(not link.paused)
            app.log("Verbindung pausiert" if link.paused else "Verbindung wird wieder aufgebaut")
        elif k == "c":
            await self.ask_code()
        else:
            for i, index in enumerate(self.selectable):
                r = self.rows[index]
                if r.hotkey and r.hotkey == k:
                    self.sel = i
                    await r.edit(self)
                    break

    async def choose_box(self):
        app = self.app
        while True:
            def render():
                self.box([("Bitte warten, etwa 8 Sekunden …", 0)], "Suche Bluetooth-Geräte")

            self.modal = render
            self.draw()
            try:
                devices = await app.scan()
            except Exception as e:
                devices = []
                app.log(f"Suche fehlgeschlagen: {e or type(e).__name__}", "error")
            finally:
                self.modal = None
            options = []
            for d in devices:
                tag = "EVBox " if d["evbox"] else "      "
                current = "  ← aktuell" if d["address"] == app.address else ""
                label = f"{tag}{d['address']}  {d['rssi']:>4} dBm  {d['name'] or '(ohne Namen)'}"
                options.append((d, label + current))
            if not devices:
                options.append((None, "Nichts gefunden – Bluetooth an? Box in Reichweite?"))
            options += [("again", "Neu suchen"), ("manual", "Adresse von Hand eingeben")]
            n_evbox = sum(d["evbox"] for d in devices)
            choice = await self.choose(f"{len(devices)} Geräte, davon {n_evbox} EVBox", options)
            if choice == "again" or choice is None:
                continue
            if choice == "manual":
                address = (await self.prompt("BLE-Adresse, z. B. AA:BB:CC:DD:EE:FF")).strip()
                if not re.fullmatch(r"[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}", address):
                    raise ValueError("Adresse muss die Form AA:BB:CC:DD:EE:FF haben")
                choice = {"address": address, "name": "", "evbox": True}
            if not choice["evbox"]:
                await self.confirm(f"{choice['name'] or choice['address']} sieht nicht nach "
                                   "einer EVBox aus. Trotzdem wählen?")
            if app.link.pending_writes() and choice["address"] != app.address:
                await self.confirm("Vorgemerkte Änderungen gehören zur alten Box und werden "
                                   "verworfen. Weiter?")
            app.select_box(choice["address"], choice["name"])
            return

    async def ask_code(self):
        code = (await self.prompt("Installationskennung der Box (10-stellig)", secret=True)).strip()
        if not code:
            return
        save = await self.yesno("Kennung speichern?", str(self.app.store.config_path))
        self.app.link.set_code(code)
        if save:
            self.app.store.save_config(code=code)

    def read_input(self):
        while True:
            try:
                k = self.scr.get_wch()
            except curses.error:
                return
            if k == curses.KEY_RESIZE:
                curses.update_lines_cols()
                self.dirty = True
            else:
                self.keys.put_nowait(k)

    async def controller(self):
        if self.app.agent:
            try:
                await self.app.agent.start()
                self.app.log("Kopplungsanfragen der Box werden automatisch beantwortet")
            except Exception as e:
                self.app.agent = None
                self.app.log(f"Kopplungs-Agent nicht gestartet: {e or type(e).__name__}", "warn")
        if not self.app.address:
            try:
                await self.choose_box()
            except Cancel:
                pass
            except ValueError as e:
                self.app.log(str(e), "error")
        if not self.app.link.code:
            try:
                await self.ask_code()
            except Cancel:
                pass
        while self.running:
            k = await self.next_key()
            try:
                await self.handle(k)
            except Cancel:
                pass
            except (ValueError, OSError) as e:
                self.app.log(str(e), "error")
            self.dirty = True

    async def main(self):
        self.setup()
        self.app.on_change = self.mark_dirty
        self.app.refresh_all()
        tasks = [asyncio.create_task(self.app.link.run()), asyncio.create_task(self.controller())]
        last = 0.0
        try:
            while self.running:
                self.read_input()
                for t in tasks:
                    if t.done():
                        t.result()  # Programmfehler nicht verschlucken
                await asyncio.sleep(0.03)
                if self.dirty or time.monotonic() - last > 1:
                    self.dirty, last = False, time.monotonic()
                    self.draw()
        finally:
            for t in tasks:
                t.cancel()
            await asyncio.gather(*tasks, return_exceptions=True)
            if self.app.agent:
                await self.app.agent.stop()

    def mark_dirty(self):
        self.dirty = True


def run(app):
    curses.set_escdelay(25)

    def start(screen):
        curses.raw()  # Strg-U usw. selbst auswerten
        asyncio.run(_main(screen))

    async def _main(screen):
        await UI(screen, app).main()

    curses.wrapper(start)
