# EVBox Elvi – Bluetooth-Protokoll

Inoffizielle Beschreibung. Grundlage: Mitschnitt der Kommunikation, eigene Versuche an
**einer** Box (`G4-WIFI-…`, Firmware `P0420B0420v1`, Funkmodul u-blox ODIN-W2) und
Analyse der Android-App „EVBox Connect“ 2.1.1. Für andere Modelle und Stände kann alles
abweichen.

Kennzeichnung:

- **[B]** an der Box beobachtet (Mitschnitt der Hersteller-App oder dieses Programm)
- **[A]** nur aus der App abgeleitet, **nicht** an der Box geprüft
- **[?]** Vermutung

Alle Beispielwerte sind erfunden.

## 1. Transport

u-blox Serial Port Service:

| | UUID |
|---|---|
| Service | `2456e1b9-26e2-8f83-e744-f34f01e9d701` |
| FIFO (Daten, beide Richtungen) | `2456e1b9-26e2-8f83-e744-f34f01e9d703` |
| Credits | `2456e1b9-26e2-8f83-e744-f34f01e9d704` – nicht verwenden |

- [B] Notifications (oder Indications) auf FIFO aktivieren.
- [B] Credits lassen sich nicht abonnieren; die Box arbeitet ohne Flusskontrolle.
- [B] Die MTU bleibt 23: höchstens **20 Bytes** je Write. Write mit Response, nacheinander.
- [A] Die App wartet nach dem Verbinden 2 s, bevor sie sendet.
- [B] Ohne Aktivität trennt die Box nach etwa 2–3 Minuten. Eine harmlose Abfrage etwa alle
  25–30 s hält die Verbindung.
- [B] Die Box hängt zeitweise rund eine Minute: Anfragen bleiben unbeantwortet oder werden
  bis etwa 30 s später beantwortet. Antworten über die `uniqueId` zuordnen.
- [B] Das Gerät beherrscht auch klassisches Bluetooth; Linux/BlueZ wählt unter Umständen
  diesen Weg (`BREDR.ProfileUnavailable`, `br-connection-sdp-search`). Abhilfe: siehe
  README.
- Gerätename `EVB-P<Seriennummer>`.
- [A] Andere EVBox-Modelle nutzen offenbar ein ESP32-Modul (Service `0000A002-…`, Write
  `0000C304-…`, Notify `0000C305-…`, 128-Byte-Stücke, längere Wartezeit). Dieses Programm
  unterstützt das **nicht**.

## 2. Nachrichtenformat

`<Länge><JSON>`: Die Länge ist die Byteanzahl des UTF-8-JSON als ASCII-Dezimalzahl direkt
davor. [B]

```
41[3,"1700000000000",{"status":"Accepted"}]
```

JSON nach OCPP-J 1.6:

- Call `[2,"<id>","<Action>",{…}]`
- CallResult `[3,"<id>",{…}]`
- CallError `[4,"<id>","<Code>","<Text>",{}]`

Als `id` genügt jede eindeutige Zeichenkette [B]; die App nutzt Millisekunden seit 1970.

Die Box sendet auch **eigene Calls**. Die App quittiert sie abweichend vom Standard mit
Aktionsname [B]:

```json
[3,"<id>","DataTransfer",{"status":"Accepted"}]
```

## 3. Anmeldung

Nach jedem Verbindungsaufbau [B]:

```json
[2,"<id>","DataTransfer",{"messageId":"evbBTConnect","vendorId":"EV-BOX","data":"Android,<KENNUNG>"}]
```

Antwort `Accepted` oder `Rejected`. Ohne Anmeldung kommt `SecurityError`. Die Antwort kann
mehrere Sekunden dauern. Die Kennung ist laut App-Analyse zugleich Installationscode [A].

## 4. OCPP-Aktionen

| Aktion | Payload | Stand |
|---|---|---|
| `GetConfiguration` | `{"key":["<key>"]}` (App: immer ein Schlüssel) | [B] |
| `ChangeConfiguration` | `{"key":"<key>","value":"<Text>"}` | [B] |
| `Reset` | `{"type":"Hard"}` | [B] |
| `GetLocalListVersion` | `{"key":[],"value":null}` | [A] |
| `SendLocalList` | `{"listVersion":N,"localAuthorizationList":[{"idTagInfo":{"status":"Accepted"},"idTag":"<Karte>"}],"updateType":"Differential"}` (auch `Full`) | [A] |
| `UpdateFirmware` | siehe [FIRMWARE.md](FIRMWARE.md) | [A] |

`ChangeConfiguration` ist bei `Accepted` oder `RebootRequired` erfolgreich; bei letzterem
folgt ein `Reset`.

Zum Löschen einer Karte sendet dieses Programm einen Eintrag **ohne** `idTagInfo`
(OCPP-Standard) [?].

## 5. DataTransfer-`messageId`

`{"messageId":"…","vendorId":"EV-BOX","data":"…"}`

| messageId | `data` | Bedeutung | Stand |
|---|---|---|---|
| `evbBTConnect` | `Android,<KENNUNG>` | Anmeldung | [B] |
| `evbBTShow` | leer | Box blinkt | [B] |
| `evbWifiStatusGet` | leer | WLAN-Status | [B] |
| `evbLEDsIdleGet` | leer | LED-Einstellung | [B] |
| `evbLEDsIdleSet` | `On\|Off,<Start>,<Ende>,<Prozent>` | Zeiten `HH:MM:SSZ` (wegen `Z` vermutlich UTC [?]), Prozent 15/30/50/100 | [B] für `On`, `Off` [A] |
| `evbWhiteListGet` | leer | Kartenliste | [B] (nur leere Liste) |
| `evbWifiScan` | leer | Suche; Ergebnis kommt als Call der Box | [A] |
| `evbWifiSet` | `ssid,bssid,{WPA/WPA2 PSK,,<Passwort>,,,},,` bzw. `ssid,bssid,{Open,,,,,},,` | verbinden | [A] |
| `evbWifiClear` | leer | WLAN vergessen | [A] |
| `evbConnectionInfo` | – | Box → Client | [B] |
| `evbWifiStatusNotification` | – | Box → Client | [A] |
| `evbRFScan` | – | Box → Client (Satelliten/Lastmanagement) | [A] |
| `evbConfigGlobalSet` | unbekannt | steht in der App, wird dort **nie aufgerufen**; `data` = neuer Name wird mit `ProtocolError` abgelehnt [B] | Format unbekannt |

## 6. Konfigurationsschlüssel

**Groß-/Kleinschreibung:** Die Box antwortet teils anders geschrieben als angefragt
(`evb_ConnectorCcid`, `evb_ConnectorCcidAC`, `evb_APNUser`) [B]. Ohne Rücksicht auf die
Schreibweise vergleichen.

| Schlüssel | Beispiel | Bedeutung | Lesen / Schreiben |
|---|---|---|---|
| `evb_BootInfo` | `EV-BOX,G4-WIFI-…,12345678,P0420B0420v1.…_U…,,` | Hersteller, Modell, Seriennr., Firmware | [B] / – |
| `evb_ServerURL` | `ws://192.168.1.10:9000/` | OCPP-Server, mit `/` am Ende | [B] / [B] (`RebootRequired`) |
| `evb_UseBackend` | `true` / `false` | Backend nutzen | [B] / [B] |
| `evb_MaximumStationCurrent` | `160` | in 0,1 A | [B] / [B] |
| `evb_MinimumChargeCurrent` | `60` | in 0,1 A | [B] / [A] |
| `ConnectorPhaseRotation` | `0.Unknown,12345678.RST` | `<Connector>.<Folge>`; nur Verdrahtungsreihenfolge | [B] / [A] |
| `evb_AutoStart` | `999999` | Karten-ID; leer oder `false` = aus | [B] / [A] |
| `evb_ConnectorKWhMeterAddress` | `12345678.0` | `.1` Zähler vorhanden, `.0` nicht (älter: `1,<id>`) | [B] / [A] |
| `evb_ConnectorCCID` | `12345678.CCID V2 Trip EU` | Typ des Fehlerstromschutzes | [B] / – |
| `evb_ConnectorCCIDAC` | `12345678.0` | `.0` AC-Schutz an, `.100` aus (laut App nur bei „CCID V2 Trip EU“) | [B] / [A] – sicherheitsrelevant |
| `evb_APNName`, `evb_APNuser`, `evb_APNpass` | | Mobilfunk (Modelle mit Modem) | Name, User [B] / [A] |
| `LocalAuthListEnabled` | `true` | die App setzt ihn vor dem Anlegen von Karten | [A] |
| `evb_RFModules` | | Satelliten; an der Testbox unbekannt | [B] |
| `evb_Trigger` | `ConnectionInfo` | Box sendet `evbConnectionInfo` | – / [B] |
| `evb_Trigger` | `RFScan,40`, `RFShow,<Typ>,<id>` | Satelliten | – / [A] |

Eine Einstellung für Phasenzahl, Phasenumschaltung oder Leistung in kW wurde in der App
nicht gefunden [A].

## 7. Wertformate

### WLAN-Status [B]

```
7,Heimnetz,AABBCCDDEEFF,1,-46,192.168.1.50,255.255.255.0,192.168.1.1,192.168.1.1,0.0.0.0,FE80::…
```

`0` Code, `1` SSID, `2` BSSID, `3` vermutlich Funkkanal [?], `4` RSSI, `5` IP, `6` Maske,
`7` Gateway, `8`/`9` DNS, `10` IPv6.

Codes: `7` verbunden [B]; `4` falsches Passwort, `0` getrennt [A]; `3` und `6` beim Aufbau
beobachtet [B].

Zum Verbinden [A]: `evbWifiSet`, dann alle 2 s den Status abfragen, höchstens 60 s.

### WLAN-Suche [A]

Blöcke `{ssid,bssid,?,?,rssi,auth1;auth2}`; eckige Gruppen `[…]` enthalten Kommas.

### Verbindungsinfo [B]

```
Wi-Fi,{1,1,1,-49,19},{0,0,1,0,3,}
```

Erster Teil `Wi-Fi`, `Cellular` oder `none`. WLAN-Block: Feld 3 RSSI, Feld 4 „zuletzt
online“ [A, Einheit unbekannt]. Mobilfunk-Block: Feld 1 SIM vorhanden, 4 RSSI, 5 zuletzt
online [A].

### LEDs [B]

```
On,19:00:00Z,05:00:00Z,50
```

Die Hersteller-App schreibt beim Ändern stets `00:00:00Z,23:59:59Z` [A] und überschreibt so
ein vorhandenes Zeitfenster.

### Kartenliste

`<Version>,<Kapazität>,` gefolgt von Blöcken `{<Karte>,…}`. Leer: `0,250,` [B]; Aufbau
mit Karten [A].

## 8. Typischer Ablauf der Hersteller-App [B]

```
evbBTConnect → Accepted
evbBTShow
GetConfiguration evb_UseBackend
evbWifiStatusGet
ChangeConfiguration evb_Trigger=ConnectionInfo   ← Box-Call evbConnectionInfo (quittieren)
GetConfiguration evb_AutoStart
evbWhiteListGet
GetConfiguration evb_BootInfo
…
```
