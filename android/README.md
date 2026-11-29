# Elvi BLE für Android

Android-Fassung des Konsolenprogramms (siehe [../README.md](../README.md)): dieselben
Einstellungen in **einer Ansicht**, Änderungen werden vorgemerkt und bei wackeliger
Verbindung automatisch wiederholt. Gesprochen wird dasselbe Protokoll
([../docs/PROTOKOLL.md](../docs/PROTOKOLL.md)).

> **Neu und an keiner echten Box ausprobiert.** Protokoll und Verbindungslogik sind eine
> Portierung der Python-Fassung und gegen die simulierte Box getestet. Das Android-BLE
> (`BleTransport`) ist **ungetestet**. Es gelten alle Hinweise und Einschränkungen aus der
> Haupt-README. Benutzung auf eigene Gefahr, nur an der eigenen Box.

## Aufbau

| Ordner | Inhalt |
|---|---|
| `core/` | reines Kotlin/JVM: Protokoll, Verbindung (`Link`), App-Logik, simulierte Box. Läuft ohne Android und ist getestet |
| `app/` | Android-Oberfläche (ohne AndroidX/Compose), `BleTransport`, `BleScanner`, Ablage im privaten App-Speicher |

Entsprechungen zur Python-Fassung: `protocol.py` → `Protocol.kt`, `link.py` → `Link.kt`,
`app.py` → `ElviApp.kt`, `journal.py` → `Journal.kt`, `transport.py` (Demo) → `DemoBox.kt`,
`tui.py` → `Rows.kt`, `Ui.kt`, `MainActivity.kt`.

## Bauen

Am einfachsten über GitHub: Der Workflow **Android** (`.github/workflows/android.yml`)
führt die Tests aus und legt die Debug-APK als Artefakt ab (Actions → Lauf →
`elvi-ble-debug-apk`).

Lokal (JDK 17+ und Android-SDK mit Plattform 35 nötig):

```bash
cd android
```

```bash
./gradlew :core:test :app:assembleDebug
```

Die APK liegt dann unter `app/build/outputs/apk/debug/`. Das SDK wird über `ANDROID_HOME`
oder eine Datei `local.properties` mit `sdk.dir=/Pfad/zum/Android/Sdk` gefunden (Android
Studio legt sie beim Öffnen des Ordners `android/` an). Nur die Tests des Kerns, ohne SDK:

```bash
ELVI_CORE_ONLY=1 ./gradlew :core:test
```

Installieren: APK aufs Handy kopieren und öffnen (Installation aus unbekannten Quellen
erlauben) oder per `adb install`.

## Benutzung

1. Beim ersten Start Bluetooth-Berechtigung erlauben („Geräte in der Nähe“; unter Android
   11 und älter „Standort“, dazu muss der Standort eingeschaltet sein).
2. Die 10-stellige Installations-/Sicherheitskennung der Box eingeben.
3. Box aus der Liste wählen (EVBox-Geräte sind mit ★ markiert). Mit der **Demo-Box**
   (Kennung `0000000000`) lässt sich alles ohne Hardware ausprobieren.
4. Zeile antippen = ändern, reine Anzeigezeilen antippen = neu lesen. Das Menü bietet
   Neu lesen, Box blinken, Neustart, Vorgemerktes verwerfen, Pause, Protokoll.

Die Hersteller-App muss getrennt sein, solange diese App verbunden ist.

## Unterschiede zur Konsolenfassung

- **Firmware-Update** wie in der Konsolenfassung: nur der Online-Weg auf 425v1, mit denselben
  Prüfungen (Modell `G4-`, ältere Firmware, Box im WLAN, keine offenen Änderungen) und
  doppelter Bestätigung. Die Adresse (`ftp://…/G4P0425B0425v1.evb`) liegt nicht bei der App;
  sie wird in der Zeile „Firmware-Update“ unter „Adresse eintragen“ gespeichert. Danach ruht
  die Verbindung, bis du sie im Menü fortsetzt. **Nie an einer echten Box ausgeführt**, siehe
  [../docs/FIRMWARE.md](../docs/FIRMWARE.md) und den Abschnitt in der Haupt-README.
- Kein Wechsel des Bluetooth-Adapters, kein Kopplungs-Agent und kein BlueZ-Sonderweg
  (`BREDR`): Android wählt für GATT selbst LE.
- Die Verbindung läuft nur, solange die App im Vordergrund ist. Sind Änderungen
  vorgemerkt, bleibt sie auch im Hintergrund bestehen, solange Android den Prozess nicht
  beendet. Einen Hintergrunddienst gibt es nicht.
- Vorgemerkte Änderungen gelten nur, solange der Prozess lebt.

## Gespeicherte Daten

Alles im privaten Speicher der App (`allowBackup=false`, also auch nicht im Cloud-Backup):
Kennung, Boxadresse und Firmware-Adresse (ggf. mit Zugangsdaten; SharedPreferences, Klartext), `cache.json`, `backup.jsonl`,
`protokoll.log` (geschwärzt wie in der Konsolenfassung; Teilen nur nach Durchsicht).
