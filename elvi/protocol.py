"""Reine Protokoll-Logik: Framing, Wertformate, Prüfungen. Ohne BLE und ohne UI."""
import json
import re

SERVICE = "2456e1b9-26e2-8f83-e744-f34f01e9d701"
FIFO = "2456e1b9-26e2-8f83-e744-f34f01e9d703"
CHUNK = 20

LED_LEVELS = (15, 30, 50, 100)
PHASES = ("RST", "RTS", "SRT", "STR", "TRS", "TSR")
WIFI_CODES = {"7": "verbunden", "4": "falsches Passwort", "0": "getrennt",
              "3": "Verbindungsaufbau", "6": "Verbindungsaufbau"}
CURRENT_MIN_A = 6.0
CURRENT_MAX_A = 32.0
MAX_MESSAGE = 64 * 1024


# ---------- Framing ----------
def encode(msg):
    body = json.dumps(msg, separators=(",", ":"), ensure_ascii=False).encode()
    return str(len(body)).encode() + body


def chunks(data, size=CHUNK):
    return [data[i:i + size] for i in range(0, len(data), size)]


class Accumulator:
    """Setzt <Länge><JSON>-Nachrichten aus beliebig geschnittenen Stücken zusammen."""

    def __init__(self):
        self.buf = b""
        self.dropped = []  # nicht lesbare Bytes, für den Mitschnitt

    def clear(self):
        """Puffer leeren und alles zurückgeben, was nicht verarbeitet wurde."""
        rest = self.dropped + ([self.buf] if self.buf else [])
        self.buf, self.dropped = b"", []
        return rest

    def feed(self, data):
        self.buf += bytes(data)
        out = []
        while self.buf:
            m = re.match(rb"(\d*)", self.buf)
            digits = m.group(1)
            if len(digits) == len(self.buf):
                break  # Länge noch unvollständig
            if not digits or self.buf[len(digits):len(digits) + 1] != b"[":
                # Reste einer abgerissenen Nachricht: bis zum nächsten Anfang verwerfen
                nxt = re.search(rb"\d+\[[234],", self.buf[1:])
                cut = 1 + nxt.start() if nxt else len(self.buf)
                self.dropped.append(self.buf[:cut])
                self.buf = self.buf[cut:]
                continue
            length = int(digits)
            if length > MAX_MESSAGE:
                self.dropped.append(digits)
                self.buf = self.buf[len(digits):]
                continue
            end = len(digits) + length
            if len(self.buf) < end:
                break
            body, self.buf = self.buf[len(digits):end], self.buf[end:]
            try:
                msg = json.loads(body.decode())
            except ValueError:
                self.dropped.append(body)
                continue
            if isinstance(msg, list) and len(msg) >= 3:
                out.append(msg)
            else:
                self.dropped.append(body)
        return out


# ---------- Wertformate ----------
def _int(s):
    try:
        return int(str(s).strip())
    except ValueError:
        return None


def parse_wifi_status(data):
    f = data.split(",")
    f += [""] * (11 - len(f))
    return {"code": f[0], "state": WIFI_CODES.get(f[0], f"Status {f[0]}"), "ssid": f[1],
            "rssi": _int(f[4]), "ip": f[5], "netmask": f[6], "gateway": f[7], "dns": f[8]}


def parse_wifi_scan(data):
    """Netze aus {ssid,bssid,?,?,rssi,auth1;auth2}-Blöcken, stärkstes zuerst."""
    nets = {}
    for block in re.findall(r"\{([^}]*)\}", data or ""):
        block = re.sub(r"\[([^\]]*)\]", lambda m: m.group(1).replace(",", ";"), block)
        f = [x.strip() for x in block.split(",")]
        if len(f) < 6 or not f[0]:
            continue
        auth = [a for a in (x.strip() for x in f[5].split(";")) if a]
        net = {"ssid": f[0], "bssid": f[1], "rssi": _int(f[4]) or 0,
               "open": not auth or all(a.lower() in ("open", "none") for a in auth),
               "auth": " ".join(auth)}
        if f[1] not in nets or net["rssi"] > nets[f[1]]["rssi"]:
            nets[f[1]] = net
    return sorted(nets.values(), key=lambda n: -n["rssi"])


def wifi_set_payload(ssid, bssid, password):
    for name, value in (("SSID", ssid), ("BSSID", bssid), ("Passwort", password)):
        if any(c in value for c in ",{}\r\n"):
            raise ValueError(f"{name} darf kein Komma und keine geschweiften Klammern enthalten")
    if not ssid:
        raise ValueError("SSID fehlt")
    if not password:
        return f"{ssid},{bssid},{{Open,,,,,}},,"
    return f"{ssid},{bssid},{{WPA/WPA2 PSK,,{password},,,}},,"


def parse_connection_info(data):
    parts = [p.replace("}", "") for p in data.split(",{")]
    parts += [""] * (3 - len(parts))
    wifi, cell = parts[1].split(","), parts[2].split(",")

    def at(lst, i):
        return _int(lst[i]) if i < len(lst) else None

    return {"active": parts[0].strip(), "wifi_rssi": at(wifi, 3),
            "sim": bool(at(cell, 1)), "cell_rssi": at(cell, 4)}


LED_ALL_DAY = ("00:00:00Z", "23:59:59Z")


def parse_led(data):
    """'On,19:00:00Z,05:00:00Z,50' -> an/aus, Zeitfenster (UTC), Helligkeit."""
    f = [x.strip() for x in data.split(",")]
    f += [""] * (4 - len(f))
    level = _int(f[3])
    return {"on": f[0] != "Off", "start": f[1] or LED_ALL_DAY[0], "end": f[2] or LED_ALL_DAY[1],
            "level": level if level is not None else 50}


def parse_led_window(text):
    """'19:00-05:00' (UTC) -> ('19:00:00Z', '05:00:00Z')."""
    m = re.fullmatch(r"\s*(\d{1,2}):(\d{2})\s*-\s*(\d{1,2}):(\d{2})\s*", text or "")
    if not m or int(m[1]) > 23 or int(m[3]) > 23 or int(m[2]) > 59 or int(m[4]) > 59:
        raise ValueError("Zeitfenster als HH:MM-HH:MM eingeben, z. B. 19:00-05:00")
    return f"{int(m[1]):02d}:{m[2]}:00Z", f"{int(m[3]):02d}:{m[4]}:00Z"


def led_payload(on, level, start=LED_ALL_DAY[0], end=LED_ALL_DAY[1]):
    if level not in LED_LEVELS:
        raise ValueError("Helligkeit muss 15, 30, 50 oder 100 % sein")
    for t in (start, end):
        if not re.fullmatch(r"\d{2}:\d{2}:\d{2}Z", t):
            raise ValueError(f"Ungültige Uhrzeit {t}")
    return f"{'On' if on else 'Off'},{start},{end},{level}"


def parse_whitelist(data):
    """'<version>,<max>,{karte,...}...' -> Version, Kapazität, Karten."""
    head = data.split("{", 1)[0].split(",")
    cards = [b.split(",")[0].strip() for b in re.findall(r"\{([^}]*)\}", data)]
    return {"version": _int(head[0]) if head else None,
            "max": _int(head[1]) if len(head) > 1 else None,
            "cards": [c for c in cards if c]}


# Online-Update wie in der Installationsansicht der Original-App
FIRMWARE_ONLINE_FILE = "G4P0425B0425v1.evb"
FIRMWARE_ONLINE_VERSION = (425, 1)


def parse_firmware_version(text):
    """Letztes Vorkommen von <Zahl>v<Zahl>, wie in der Original-App."""
    found = re.findall(r"(\d+)v(\d+)", text or "")
    return (int(found[-1][0]), int(found[-1][1])) if found else None


def format_version(version):
    return f"{version[0]}v{version[1]}"


def check_firmware_url(url):
    pattern = r"ftp://[^\s\"\\]+/" + re.escape(FIRMWARE_ONLINE_FILE)
    if not re.fullmatch(pattern, url or ""):
        raise ValueError(f"Firmware-Adresse fehlt oder zeigt nicht auf {FIRMWARE_ONLINE_FILE}")
    return url


def check_firmware_target(boot_value):
    """Prüft, ob 425v1 für diese Box in Frage kommt. Gibt (Modell, aktuelle Version) zurück."""
    boot = parse_boot_info(boot_value or "")
    model = boot["model"]
    # Bewusst eng: nur die Bauart "G4-". Für G4Q kennt die App keine Datei,
    # G4E und G4X wurden nie ausprobiert.
    if not model.startswith("G4-"):
        raise ValueError(f"Update nur für Modelle 'G4-…', Box meldet '{model or 'unbekannt'}'")
    version = parse_firmware_version(boot["firmware"])
    if version is None:
        raise ValueError(f"Firmwareversion nicht lesbar: '{boot['firmware']}'")
    if version >= FIRMWARE_ONLINE_VERSION:
        raise ValueError(f"Box hat bereits {format_version(version)}, "
                         f"{format_version(FIRMWARE_ONLINE_VERSION)} wäre nicht neuer")
    return model, version


def parse_boot_info(value):
    f = value.split(",")
    f += [""] * (4 - len(f))
    return {"vendor": f[0], "model": f[1], "serial": f[2], "firmware": f[3]}


def format_current(value):
    n = _int(value)
    return f"{n / 10:g} A" if n is not None else value


def current_to_value(text, other_value=None, is_max=True):
    """Eingabe in Ampere -> Wert in 0,1 A. other_value: min bzw. max in 0,1 A."""
    try:
        amps = float(text.strip().replace(",", ".").rstrip("aA "))
    except ValueError:
        raise ValueError("Bitte eine Zahl in Ampere eingeben")
    if not CURRENT_MIN_A <= amps <= CURRENT_MAX_A:
        raise ValueError("Erlaubt sind 6 bis 32 A")
    value = round(amps * 10)
    other = _int(other_value) if other_value is not None else None
    if other is not None:
        if is_max and value < other:
            raise ValueError(f"Maximum liegt unter dem Minimum ({other / 10:g} A)")
        if not is_max and value > other:
            raise ValueError(f"Minimum liegt über dem Maximum ({other / 10:g} A)")
    return str(value)


def normalize_url(url):
    url = url.strip()
    if not re.match(r"^wss?://[^\s/]+(/\S*)?$", url):
        raise ValueError("URL muss mit ws:// oder wss:// beginnen, z. B. ws://192.168.1.10:8887/")
    return url if url.endswith("/") else url + "/"


def _connectors(value):
    return [e.replace(" ", "") for e in value.split(",") if e.strip()]


def connector_phase(value):
    for e in _connectors(value):
        cid, _, phase = e.partition(".")
        if cid != "0":
            return phase
    return value


def set_phase(value, phase):
    if phase not in PHASES:
        raise ValueError("Ungültige Phasenfolge")
    entries = _connectors(value)
    if not any(e.split(".")[0] != "0" for e in entries):
        raise ValueError("Keine Connector-ID im aktuellen Wert gefunden")
    out = [e if e.split(".")[0] == "0" else f"{e.split('.')[0]}.{phase}" for e in entries]
    return ",".join(out)


def kwh_present(value):
    if "." in value:
        return value.split(",")[0].strip().rsplit(".", 1)[-1] == "1"
    return value.split(",")[0].strip() == "1"


def set_kwh(value, present):
    flag = "1" if present else "0"
    parts = [p.strip() for p in value.split(",")]
    if "." in parts[0]:  # <connectorId>.<1|0>
        return f"{parts[0].rsplit('.', 1)[0]}.{flag}"
    if len(parts) >= 2 and parts[1]:  # alt: <1|0>,<connectorId>
        return f"{flag},{parts[1]}"
    raise ValueError("Unbekanntes Zählerformat")
