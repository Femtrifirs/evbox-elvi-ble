# Firmware-Update: Erkenntnisse aus der Hersteller-App

**Nichts davon wurde an einer echten Box ausgeführt.** Alles stammt aus der Analyse der
Android-App „EVBox Connect“ 2.1.1; einige Methoden ließen sich nicht vollständig
dekompilieren. Ein falsches Update kann die Box dauerhaft unbrauchbar machen.

Firmware-Dateien, Adressen mit Zugangsdaten und Teile der App sind **bewusst nicht**
Bestandteil dieses Repositories.

## Ablauf über Bluetooth

Über Bluetooth geht nur der Auftrag; die Box lädt die Datei selbst per FTP über ihr
Netzwerk:

```json
[2,"<id>","UpdateFirmware",{"location":"ftp://<benutzer>:<passwort>@<host>:<port>/<datei>.evb","retries":5,"retrieveDate":"2000-01-01T00:00:00.000Z","retryInterval":20}]
```

Eine Auswertung von Fortschrittsmeldungen über Bluetooth wurde in der App nicht gefunden.
Was die Box während eines Updates sendet, ist unbekannt.

## Zwei Wege in der App

| | „Update Firmware“ (Installationsansicht) | „Lokales Update“ (Einstellungen) |
|---|---|---|
| Sichtbar | in der Installationsansicht | nur bei Firmware **neuer als 425v1** |
| Quelle | FTP-Server des Herstellers (Adresse in den App-Texten) | FTP-Server auf dem Handy |
| Version | 425v1 | 428v2 (liegt der App bei) |
| Voraussetzung | Box hat Internet | Box und Handy im selben Netz |

Die Version liest die App aus `evb_BootInfo`, und zwar das letzte Vorkommen von
`<Zahl>v<Zahl>`.

Folgerungen und Grenzen:

- Einer Box mit **420v1** bietet die App nur den Online-Weg auf 425v1 an.
- Auch mit genau 425v1 bleibt das lokale Update verborgen. Wie eine Box regulär auf 428v2
  kommt, ist **nicht belegt**.
- Warum die Grenze existiert, ist nicht bekannt. Das lokale Update auf eine ältere Box zu
  erzwingen, ist ungetestet und **nicht empfohlen**.
- Ob und welche neuere Firmware für OCPP-Backends nötig ist, ist hier nicht belegt.
- Die App lädt Texte, darunter Adressen, auch zur Laufzeit von einem Übersetzungsdienst;
  installierte Apps können also andere Werte kennen als das Installationspaket.
- Ob der Herstellerserver dauerhaft erreichbar ist, die Datei dort liegt und die Nutzung
  der in der App enthaltenen Zugangsdaten außerhalb der App erlaubt ist, ist **ungeklärt**.

## Lokaler Weg

- FTP-Server der App auf Port 2121 mit festen Zugangsdaten; nur passiver Modus,
  Binärmodus, unterstützt u. a. `SIZE`, `MDTM`, `REST`, `RETR`; kein Upload.
- Die App rechnet mit etwa 5 Minuten Übertragung (Hinweistext), Zeitgrenzen: 150 s ohne
  Aktivität, 600 s gesamt.
- Beiliegende Datei: `G4P0428B0428v2.evb`, 2 271 707 Bytes, SHA-256
  `f5dbdc1e90bc0f9729342153abd39379505920d41f2bb84b5442448ab1079249`. Text im
  Intel-HEX-Stil mit zwei Abschnitten (`CHARGEPOINT`, `CHARGEBOX`) und einer Angabe
  `HWPIDS…`, vermutlich eine Hardware-Kennung. Bedeutung ungeklärt.

Der lokale Weg ist in diesem Programm **nicht** eingebaut.

## Was dieses Programm tut

Nur den Online-Weg auf 425v1, mit selbst bereitgestellter Adresse und zusätzlichen
Prüfungen (siehe README). Die Modellprüfung (`G4-`) ist eine Vorsichtsmaßnahme dieses
Programms; ob die Datei zu jeder solchen Box passt, ist nicht bekannt.
