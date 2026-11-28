"""Lokale Dateien: Konfiguration (mit Kennung), letzter Stand, Sicherung, Mitschnitt."""
import json
import os
import time
from pathlib import Path

CONFIG_DIR = Path(os.environ.get("XDG_CONFIG_HOME") or Path.home() / ".config") / "evbox-elvi"
DATA_DIR = Path(os.environ.get("XDG_DATA_HOME") or Path.home() / ".local/share") / "evbox-elvi"


def _read(path):
    try:
        data = json.loads(path.read_text())
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def _write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    tmp = path.with_suffix(".tmp")
    with open(os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600), "w") as f:
        json.dump(data, f, indent=2, ensure_ascii=False)
    os.replace(tmp, path)


class Store:
    def __init__(self, config_dir=CONFIG_DIR, data_dir=DATA_DIR):
        self.config_path = Path(config_dir) / "config.json"
        self.firmware_url_path = Path(config_dir) / "firmware_url.txt"
        self.cache_path = Path(data_dir) / "cache.json"
        self.backup_path = Path(data_dir) / "backup.jsonl"
        self.journal_path = Path(data_dir) / "protokoll.log"

    def config(self):
        return _read(self.config_path)

    def save_config(self, **values):
        _write(self.config_path, {**self.config(), **values})

    def cache(self, address):
        return _read(self.cache_path).get(address, {})

    def save_cache(self, address, values):
        _write(self.cache_path, {**_read(self.cache_path), address: values})

    def backup(self, address, key, old, new):
        self.backup_path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
        entry = {"time": time.strftime("%Y-%m-%d %H:%M:%S"), "box": address,
                 "key": key, "old": old, "new": new}
        with open(os.open(self.backup_path, os.O_WRONLY | os.O_CREAT | os.O_APPEND, 0o600), "a") as f:
            f.write(json.dumps(entry, ensure_ascii=False) + "\n")
