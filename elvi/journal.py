"""Mitschnitt aller Nachrichten (eine JSON-Zeile je Ereignis), Geheimnisse geschwärzt."""
import json
import os
import re
import time
from pathlib import Path

MAX_BYTES = 5 * 1024 * 1024
HIDDEN = "***"


class Journal:
    def __init__(self, path):
        self.path = Path(path)
        self.secrets = set()
        self.error = None  # letzter Schreibfehler, der Betrieb läuft trotzdem weiter

    def add_secret(self, value):
        if isinstance(value, str) and len(value) >= 4:
            self.secrets.add(value)

    # ---------- Schwärzen ----------
    def _structural(self, node):
        """Bekannte Stellen für Kennung und Passwörter, unabhängig von gemerkten Werten."""
        if isinstance(node, list):
            return [self._structural(x) for x in node]
        if not isinstance(node, dict):
            return node
        node = {k: self._structural(v) for k, v in node.items()}
        data = node.get("data")
        if node.get("messageId") == "evbBTConnect" and isinstance(data, str):
            self.add_secret(data.partition(",")[2])
            node["data"] = data.partition(",")[0] + "," + HIDDEN
        elif node.get("messageId") == "evbWifiSet" and isinstance(data, str):
            node["data"] = re.sub(r"\{(WPA[^,]*),,.*,,,\},,$", r"{\1,," + HIDDEN + ",,,},,", data)
        if "pass" in str(node.get("key", "")).lower() and node.get("value"):
            self.add_secret(node["value"])
            node["value"] = HIDDEN
        return node

    def _scrub(self, node):
        if isinstance(node, str):
            for secret in sorted(self.secrets, key=len, reverse=True):
                node = node.replace(secret, HIDDEN)
            # Zugangsdaten in Adressen, z. B. ftp://name:passwort@host
            return re.sub(r"(\w+://[^/\s:@\"]+):[^/\s@\"]+@", r"\1:" + HIDDEN + "@", node)
        if isinstance(node, list):
            return [self._scrub(x) for x in node]
        if isinstance(node, dict):
            return {self._scrub(k): self._scrub(v) for k, v in node.items()}
        return node

    # ---------- Schreiben ----------
    def write(self, kind, content, unknown=False):
        """kind: 'gesendet', 'empfangen', 'verworfen' oder 'ereignis'."""
        entry = {"zeit": time.strftime("%Y-%m-%d %H:%M:%S"), "art": kind}
        if unknown:
            entry["unbekannt"] = True
        entry["inhalt"] = self._scrub(self._structural(content))
        try:
            self.path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
            if self.path.exists() and self.path.stat().st_size > MAX_BYTES:
                os.replace(self.path, self.path.with_name(self.path.name + ".1"))
            fd = os.open(self.path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600)
            with open(fd, "a", encoding="utf-8") as f:
                f.write(json.dumps(entry, ensure_ascii=False) + "\n")
        except OSError as e:
            self.error = str(e)
