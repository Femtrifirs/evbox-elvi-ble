# elvi – EVBox Elvi in der Konsole konfigurieren

Ein Konsolenprogramm für Linux, mit dem sich eine **EVBox Elvi** lokal per Bluetooth LE
einstellen lässt: Backend-URL (OCPP), Ladeströme, WLAN, LEDs und mehr. Ohne Hersteller-App
und ohne Cloud. Alle Einstellungen stehen in **einer Ansicht**, und das Programm kommt mit
einer wackeligen Verbindung zurecht. Es läuft auch über SSH.

> **Inoffizielles Projekt.** Nicht von EVBox, nicht von EVBox geprüft oder unterstützt.
> „EVBox“ und „Elvi“ sind Marken ihrer Inhaber. Das Protokoll wurde durch Beobachtung der
> Bluetooth-Kommunikation und Analyse der Android-App „EVBox Connect“ (2.1.1) ermittelt; es
> enthält keinen Code des Herstellers. Ob und wie weit eine solche Analyse und Nutzung bei
> dir zulässig ist, musst du selbst prüfen.
>
> **Benutzung auf eigene Gefahr**, nur an der eigenen Box. Falsche Einstellungen können das
> Laden verhindern, Garantie berühren oder die Elektroinstallation überlasten.

> **Android:** Im Ordner [`android/`](android/README.md) gibt es eine Android-App mit
> demselben Funktionsumfang (außer Adapterwahl und BlueZ-Sonderwegen, die es auf Android nicht gibt). Sie ist neu und noch nicht an einer
> echten Box erprobt.

## Was ist erprobt, was nicht?

Erprobt wurde an **einer** Box: Modell `G4-WIFI-…`, Firmware `P0420B0420v1`, unter
Linux. Andere Modelle und Firmwarestände sind unbekannt.

| Funktion | Stand |
|---|---|
| Suchen, Verbinden, Anmelden | an der Box erprobt |
| Werte lesen (Modell, Backend, Ströme, WLAN-Status, LEDs, Kartenliste, Verbindungsinfo u. a.) | an der Box erprobt |
| Backend-URL ändern, Backend einschalten | an der Box erprobt (Box verlangt Neustart); ob sich die Box danach bei einem OCPP-Server meldet, wurde **nicht** nachgewiesen |
| Maximalstrom ändern | an der Box erprobt (Wert wird übernommen und zurückgelesen; die tatsächliche Strombegrenzung beim Laden wurde **nicht** gemessen) |
| LEDs an, Helligkeit | an der Box erprobt |
| Neustart | an der Box erprobt |
| Blinken | nur in der Original-App beobachtet |
| Minimalstrom ändern, LEDs ausschalten, eigenes LED-Zeitfenster | **ungetestet** |
| WLAN suchen, verbinden, vergessen | **ungetestet** |
| RFID-Karten anlegen | **ungetestet** |
| RFID-Karten löschen | **ungetestet und unsicher**: das Format ist nach dem OCPP-Standard angenommen |
| Autostart, Phasenfolge, kWh-Zähler, APN, beliebige Schlüssel schreiben | **ungetestet** |
| Firmware-Update | **nie an einer echten Box ausgeführt** |

Zusätzlich gibt es automatisierte Tests gegen eine **simulierte** Box. Sie prüfen die Logik
des Programms, nicht das Verhalten echter Hardware.

## Voraussetzungen

- Linux mit BlueZ und einem Bluetooth-Adapter, der **BLE** beherrscht
- Python 3.10 oder neuer (entwickelt mit 3.14; ältere Versionen sind nicht durchgetestet)
- das Paket für virtuelle Umgebungen (Debian/Ubuntu: `python3-venv`)
- einmalig Internet für die Installation der Bibliothek `bleak`
- die **10-stellige Installations-/Sicherheitskennung** deiner Box (aus den Unterlagen zur
  Box bzw. von der Installationsfirma)

## Installation

```bash
git clone https://github.com/Femtrifirs/evbox-elvi-ble.git elvi
```

```bash
cd elvi && ./setup.sh
```

`setup.sh` legt eine Umgebung `.venv` im Projektordner an und installiert dort `bleak`.

## Erster Start

Zum Ausprobieren ohne Box und ohne Bluetooth (simulierte Box mit gelegentlichen Abbrüchen,
nichts wird gespeichert; `bleak` ist dafür nicht nötig):

```bash
./elvi.sh --demo
```

Mit der echten Box:

```bash
./elvi.sh
```

1. Das Programm sucht etwa 8 Sekunden nach Bluetooth-Geräten. EVBox-Geräte (Name `EVB-P…`)
   stehen oben. Box mit ↑↓ wählen, Enter.
2. Kennung eingeben. Du wirst gefragt, ob sie gespeichert werden soll.
3. Die Werte werden gelesen. Danach kann geändert werden.

Trenne vorher die Hersteller-App auf dem Handy; solange sie verbunden ist, ist die Box
meist nicht erreichbar.

Das Terminal muss mindestens 50×16 Zeichen groß sein, empfohlen sind 80×24 oder mehr.

### Optionen

| Option | Wirkung |
|---|---|
| `--scan` | Bluetooth-Geräte auflisten und beenden |
| `--adapter hci1` | Bluetooth-Adapter vorgeben (wird gespeichert) |
| `--address AA:BB:CC:DD:EE:FF` | Box direkt vorgeben (wird gespeichert) |
| `--code …` | Kennung übergeben. Vorsicht: für andere Benutzer in der Prozessliste sichtbar; besser die Abfrage oder die Umgebungsvariable `EVBOX_CODE` |
| `--demo` | simulierte Box |

## Bedienung

Taste drücken, oder Zeile mit ↑↓ wählen und Enter. Enter auf einer reinen Anzeigezeile
liest den Wert neu.

| Taste | Funktion |
|---|---|
| `s` | Box suchen / wechseln |
| `A` | Bluetooth-Adapter wählen |
| `u` | Backend-URL (`ws://` oder `wss://`) |
| `o` | Ladestation online (Backend nutzen) ein/aus |
| `M` / `m` | Maximal- / Minimalstrom (6–32 A) |
| `w` | WLAN |
| `a` | Autostart (Laden ohne Karte) |
| `k` | RFID-Karten |
| `l` | LEDs: Helligkeit und Zeitfenster (**Zeiten vermutlich UTC**, nicht Ortszeit) |
| `h` | Phasenfolge (Verdrahtungsreihenfolge, keine Phasenumschaltung) |
| `z` | kWh-Zähler vorhanden |
| `e` | beliebigen Konfigurationsschlüssel lesen oder schreiben (ohne Prüfung) |
| `F` | Firmware-Update, siehe unten |
| `r` | alles neu lesen |
| `b` | Box blinken lassen |
| `R` | Box neu starten (nach „Neustart nötig“) |
| `x` | vorgemerkte Änderungen verwerfen |
| `p` | Verbindung pausieren / fortsetzen |
| `c` | Kennung ändern |
| `q` | beenden |

Bestätigt wird mit `j`, bei heiklen Aktionen mit großem `J`.

### Instabile Verbindung

- Änderungen werden **vorgemerkt** und ausgeführt, sobald die Box erreichbar ist, auch über
  mehrere Abbrüche hinweg. Eine neue Eingabe zum selben Wert ersetzt die wartende.
- Vorgemerktes gilt nur, solange das Programm läuft.
- Antwortet die Box nicht, verbindet das Programm nach zwei unbeantworteten Anfragen neu.
  Änderungen werden weiter versucht, reine Abfragen nach fünf Versuchen aufgegeben. Lehnt
  die Box etwas ausdrücklich ab, wird nicht wiederholt.
- Ein Neustart wird nach dem Senden nicht wiederholt.
- Bei Konfigurationsschlüsseln wird der alte Wert gesichert, der neue geschrieben und zur
  Kontrolle zurückgelesen. Für WLAN, LEDs und Karten gibt es keine Sicherung.
- Gedimmte Werte mit „(alter Stand)“ stammen aus einer früheren Sitzung.

Beobachtet wurde, dass die Box zeitweise rund eine Minute hängt und Antworten bis zu etwa
30 Sekunden zu spät schickt. Verspätet gelesene Werte werden noch übernommen.

## Fehlersuche

### BREDR: „No more profiles to connect to“ oder `br-connection-…`

Das Funkmodul der Box kann neben BLE auch klassisches Bluetooth. BlueZ versucht dann
manchmal die klassische Verbindung, die nicht funktioniert.

Das Programm setzt vor jeder Verbindung die BlueZ-Eigenschaft `PreferredBearer=le`
(vorhanden in neueren BlueZ-Versionen, ab etwa 5.80) und löscht einmalig einen alten
Geräteeintrag der Box. Im Protokollbereich steht, ob das Setzen geklappt hat. In einer
Sitzung gelang die Verbindung damit; ob dort zusätzlich eine der Einstellungen unten aktiv
war, ist nicht gesichert. Hilft es nicht, hält das Programm an. Dann eine der beiden
Möglichkeiten (beide brauchen Administratorrechte), danach `p` drücken:

**A) Klassisches Bluetooth an einem Adapter abschalten** (bis zum Neustart oder Abstecken).
Geräte wie Kopfhörer oder Tastaturen funktionieren an diesem Adapter solange nicht, am
besten also ein eigener USB-Adapter. **Achtung über SSH:** Hängt deine Tastatur oder dein
Netzwerk an diesem Adapter, sperrst du dich aus. Das Skript ist wenig erprobt.

```bash
sudo ./le-only.sh hci1
```

Zurück:

```bash
sudo ./le-only.sh hci1 zurück
```

**B)** In `/etc/bluetooth/main.conf` unter `[General]` die Zeile `Experimental = true`
eintragen (aktiviert experimentelle BlueZ-Funktionen systemweit), dann:

```bash
sudo systemctl restart bluetooth
```

### Box wird nicht gefunden

- Adapter eingeschaltet? `bluetoothctl show`
- Richtiger Adapter? Taste `A`, oder `bluetoothctl list`
- Ist ein anderes Gerät (Handy-App) gerade mit der Box verbunden?
- Näher an die Box gehen.

### Kopplung / PIN

Das Programm meldet sich bei BlueZ als **Kopplungs-Agent** an. Fragt die *gewählte* Box
nach PIN, Passkey oder Bestätigung, antwortet es automatisch mit der Kennung. Ob und wann
die Box über BLE überhaupt koppeln will, ist nicht geklärt. Ein 6-stelliger Passkey kann
nicht aus einer 10-stelligen Kennung gebildet werden; dieser Fall wird gemeldet.

Solange das Programm läuft, ist es der **Standard-Agent** des Rechners und lehnt
Kopplungsanfragen anderer Geräte ab. Beim Beenden meldet es sich ab.

### „Anmeldung abgelehnt“

Kennung prüfen (Taste `c`).

### Umbenennen

Fehlt absichtlich: Der naheliegende Befehl wird von der Box mit `ProtocolError` abgelehnt,
und die Hersteller-App benennt nur lokal auf dem Handy um.

## Gespeicherte Dateien und Datenschutz

| Datei | Inhalt |
|---|---|
| `~/.config/evbox-elvi/config.json` | Adresse, Adapter, ggf. Kennung **im Klartext** (Zugriff nur für dich) |
| `~/.config/evbox-elvi/firmware_url.txt` | optional, von dir angelegt (Firmware-Update) |
| `~/.local/share/evbox-elvi/cache.json` | zuletzt gelesene Werte |
| `~/.local/share/evbox-elvi/backup.jsonl` | alter und neuer Wert vor Schlüsseländerungen (Passwörter als `***`) |
| `~/.local/share/evbox-elvi/protokoll.log` | Mitschnitt aller Nachrichten und Ereignisse |

Der Mitschnitt hilft, unbekannte Funktionen zu verstehen. Nicht ausgewertete Nachrichten
tragen `"unbekannt": true`, nicht lesbare Bytes die Art `verworfen`. Ab 5 MB wird die
Datei einmal nach `protokoll.log.1` verschoben.

```bash
grep '"unbekannt"' ~/.local/share/evbox-elvi/protokoll.log
```

Kennung, WLAN-Passwort, Werte von Schlüsseln mit „pass“ im Namen und Passwörter in
Adressen werden als `***` gespeichert. Das ist **kein Garant**: Unbekannte Formate oder
unlesbare Bytes können Vertrauliches enthalten. **Netzwerknamen, MAC- und IP-Adressen,
Seriennummer und Karten-IDs stehen im Klartext darin** (auch in `cache.json`). Vor dem
Weitergeben, etwa in einem Issue, durchsehen und bereinigen.

## Firmware-Update

> ⚠️ **Nie an echter Hardware getestet. Ein Fehlschlag kann die Box dauerhaft unbrauchbar
> machen.** Es gibt keine Prüfsumme für die Datei, und die Übertragung läuft über
> unverschlüsseltes FTP.

Das Programm bildet nur den Online-Weg der Hersteller-App auf Version **425v1** ab: Die Box
bekommt per Bluetooth eine FTP-Adresse und lädt die Datei selbst über ihr WLAN.

**Die Adresse wird nicht mitgeliefert** (sie enthält Zugangsdaten des Herstellers). Ohne
sie ist die Funktion abgeschaltet. Wenn du eine Adresse hast, die du verwenden darfst, lege
sie als einzige Zeile in `~/.config/evbox-elvi/firmware_url.txt` ab (oder in der
Umgebungsvariable `ELVI_FIRMWARE_URL`). Sie muss mit `ftp://` beginnen und auf
`G4P0425B0425v1.evb` enden.

Angeboten wird das Update nur, wenn die Verbindung steht, nichts anderes offen ist, das
Modell mit `G4-` beginnt, die Firmware älter als 425v1 ist und die Box im WLAN ist.
Bestätigt wird mit `J` und dem Wort `UPDATE`. Reißt die Verbindung vor dem Senden ab, wird
abgebrochen; nach dem Senden wird nie wiederholt. Danach pausiert das Programm die
Verbindung. **Box nicht stromlos machen**, nicht laden, großzügig warten (mindestens
15 Minuten ist eine Vorsichtsannahme, keine gemessene Dauer), dann `p` und `r`.

Hintergründe: [docs/FIRMWARE.md](docs/FIRMWARE.md).

## Sicherheit der Elektroinstallation

- Den Maximalstrom **nie** höher stellen, als Absicherung und Zuleitung erlauben. Im
  Zweifel eine Elektrofachkraft fragen.
- Den Fehlerstromschutz (`evb_ConnectorCCIDAC`) zeigt das Programm nur an. Über `e` lässt
  er sich ungeprüft schreiben – **nicht tun**, wenn du nicht genau weißt, was das bedeutet.
- Backend-Einstellungen vor dem Ändern notieren.

## Für Entwickler

```bash
python3 -m unittest discover -s tests -t .
```

Die Tests brauchen weder Bluetooth noch `bleak`.

| Datei | Aufgabe |
|---|---|
| `elvi/protocol.py` | Framing, Wertformate, Prüfungen |
| `elvi/link.py` | Verbindung halten, Auftragsliste, Wiederholungen |
| `elvi/transport.py` | BLE über `bleak`, simulierte Box |
| `elvi/bluez.py` | Adapter, Kopplungs-Agent, BlueZ-Eigenheiten |
| `elvi/app.py` | Abläufe (lesen, schreiben, Firmware) |
| `elvi/tui.py` | Konsolenoberfläche (`curses`) |
| `elvi/journal.py`, `elvi/store.py` | Mitschnitt, lokale Dateien |

Das Protokoll ist in [docs/PROTOKOLL.md](docs/PROTOKOLL.md) beschrieben. Rückmeldungen zu
anderen Modellen sind willkommen; bitte vorher alle persönlichen Daten entfernen und weder
Kennung noch Firmware-Dateien oder Teile der Hersteller-App einstellen.

## Lizenz

[MIT](LICENSE) – für den Code und die Texte dieses Projekts, **soweit daran Rechte der
Mitwirkenden bestehen**.

Die Lizenz gibt **keine** Rechte an Software, Firmware, Marken oder sonstigem Material von
EVBox. Nichts davon liegt in diesem Repository.

Rechtlich ungeklärt: Ein Teil der Protokollkenntnisse stammt aus der Dekompilierung der
Hersteller-App. In Deutschland ist das nur eng begrenzt zum Herstellen von
Interoperabilität erlaubt
([§ 69e UrhG](https://www.gesetze-im-internet.de/urhg/__69e.html)); auch die Weitergabe der
so gewonnenen Informationen ist beschränkt. Beobachten und Testen eines Programms regelt
[§ 69d Abs. 3 UrhG](https://www.gesetze-im-internet.de/urhg/__69d.html). Ob dieses Projekt
samt Dokumentation innerhalb dieser Grenzen liegt, wurde **nicht** juristisch geprüft.
Teile des Codes wurden mit KI-Unterstützung erstellt; wie weit daran Urheberrechte
entstehen, ist ebenfalls offen.
