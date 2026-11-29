package elvi.android

import elvi.core.DEMO_ADDRESS
import elvi.core.ElviApp
import elvi.core.Protocol as P

/** Eine Zeile der Hauptansicht: Anzeige aus den gelesenen Werten und optional ein Änderungsablauf. */
class Row(
    val label: String,
    val names: List<String>,        // Cache-Namen, aus denen die Anzeige entsteht
    val show: (ElviApp) -> String,
    val edit: (suspend (Ui, ElviApp) -> Unit)? = null,
)

class Section(val title: String, val rows: List<Row>)

private fun keyText(app: ElviApp, name: String, fmt: (String) -> String = { it }): String {
    if (!app.values.containsKey(name)) return "…"
    val v = app.value(name) ?: return "(Box kennt den Schlüssel nicht)"
    if (v.isEmpty()) return "(leer)"
    return try { fmt(v) } catch (e: Exception) { v }
}

private fun simple(key: String, fmt: (String) -> String = { it }): (ElviApp) -> String = { keyText(it, key, fmt) }

private fun onOff(v: String) = if (v.equals("true", true)) "ja" else "nein"
private fun autostartText(v: String) = if (v.lowercase() in listOf("", "false")) "aus" else "an (Karte $v)"

private fun wifiText(v: String): String {
    val s = P.parseWifiStatus(v)
    if (s.code != "7") return s.state + if (s.ssid.isNotEmpty()) " (${s.ssid})" else ""
    return "${s.ssid}  ${s.rssi} dBm  IP ${s.ip}"
}

private fun connText(v: String): String {
    val c = P.parseConnectionInfo(v)
    val parts = mutableListOf("aktiv: ${c.active}")
    c.wifiRssi?.let { parts.add("WLAN $it dBm") }
    parts.add(if (c.sim) "SIM vorhanden" else "keine SIM")
    return parts.joinToString(", ")
}

private fun ledText(v: String): String {
    val s = P.parseLed(v)
    val window = if (s.start to s.end == P.LED_ALL_DAY) "ganztägig" else "${s.start.take(5)}–${s.end.take(5)} UTC"
    return "${if (s.on) "an" else "aus"}, ${s.level} %, $window"
}

private fun cardsText(v: String): String {
    val w = P.parseWhitelist(v)
    return "${w.cards.size} von ${w.max ?: "?"}" + if (w.cards.isNotEmpty()) ": ${w.cards.joinToString(", ")}" else ""
}

private fun bootText(v: String): String {
    val b = P.parseBootInfo(v)
    return "${b.model}  SN ${b.serial}  FW ${b.firmware}"
}

// ---------- Eingaben ----------
private fun currentEditor(key: String, other: String, isMax: Boolean, title: String): suspend (Ui, ElviApp) -> Unit = { ui, app ->
    val otherValue = app.effective(other)
    if (otherValue == null && !isMax) throw IllegalArgumentException("Maximalstrom noch unbekannt – erst lesen lassen")
    val old = app.effective(key)
    val text = ui.prompt("$title in Ampere (6–32)", old?.toIntOrNull()?.let { P.fmtNumber(it / 10.0) } ?: "")
    val value = P.currentToValue(text, otherValue, isMax)
    ui.confirm("$title auf ${P.formatCurrent(value)} setzen?", "Nie höher als Absicherung und Zuleitung erlauben!")
    app.setKey(key, value, "$title = ${P.formatCurrent(value)}")
}

private val editUrl: suspend (Ui, ElviApp) -> Unit = { ui, app ->
    val old = app.effective("evb_ServerURL") ?: "ws://"
    val url = P.normalizeUrl(ui.prompt("Backend-URL (evcc: Port 8887, Home Assistant: 9000)", old))
    ui.confirm("Backend-URL auf $url setzen?")
    app.setKey("evb_ServerURL", url)
    if (app.effective("evb_UseBackend").orEmpty().lowercase() != "true") {
        if (ui.yesNo("Das Backend ist aus. Auch gleich einschalten?")) app.setKey("evb_UseBackend", "true", "Backend einschalten")
    }
}

private val editUseBackend: suspend (Ui, ElviApp) -> Unit = { ui, app ->
    val new = if (app.effective("evb_UseBackend").orEmpty().lowercase() == "true") "false" else "true"
    val verb = if (new == "true") "einschalten" else "ausschalten"
    ui.confirm("Backend $verb?")
    app.setKey("evb_UseBackend", new, "Backend $verb")
}

private val editWifi: suspend (Ui, ElviApp) -> Unit = { ui, app ->
    val options = ArrayList<Pair<Any, String>>()
    options.add("scan" to "Netze suchen (Ergebnis danach hier auswählen)")
    for (n in app.networks.orEmpty()) {
        options.add(n to "${n.ssid}   ${n.rssi} dBm  ${if (n.open) "offen" else "gesichert"}")
    }
    options.add("manual" to "Netz von Hand eingeben")
    options.add("clear" to "WLAN vergessen")
    options.add("read" to "Status neu lesen")
    when (val choice = ui.choose("WLAN", options)) {
        "scan" -> app.wifiScan()
        "read" -> app.readStatus("wifi")
        "clear" -> {
            ui.confirm("WLAN wirklich vergessen?", "Die Box ist danach nicht mehr im Netz.", true)
            app.wifiClear()
        }
        else -> {
            val ssid: String
            val bssid: String
            val open: Boolean
            if (choice == "manual") {
                ssid = ui.prompt("SSID")
                bssid = ui.prompt("BSSID (MAC des Access Points, z. B. AABBCCDDEEFF)").trim()
                open = false
            } else {
                val n = choice as P.Network
                ssid = n.ssid; bssid = n.bssid; open = n.open
            }
            val password = if (open) "" else ui.prompt("Passwort für $ssid (leer = offenes Netz)", secret = true)
            P.wifiSetPayload(ssid, bssid, password) // prüft die Eingabe vor der Rückfrage
            ui.confirm("Box mit WLAN '$ssid' verbinden?")
            app.wifiSet(ssid, bssid, password)
        }
    }
}

private val editLed: suspend (Ui, ElviApp) -> Unit = { ui, app ->
    val options = P.LED_LEVELS.map { (true to it) to "an, $it %" } + ((false to 15) to "aus")
    val (on, level) = ui.choose("LEDs im Leerlauf", options)
    val current = app.value("led")
    val old = current?.let { P.parseLed(it) }
    var start = P.LED_DAY_START
    var end = P.LED_DAY_END
    if (on) {
        val windows = ArrayList<Pair<Pair<String, String>?, String>>()
        if (old != null && old.start to old.end != P.LED_ALL_DAY) {
            windows.add((old.start to old.end) to "wie bisher: ${old.start.take(5)}–${old.end.take(5)} UTC")
        }
        windows.add(P.LED_ALL_DAY to "ganztägig")
        windows.add(null to "eigenes Zeitfenster (UTC)")
        val choice = ui.choose("Wann sollen die LEDs leuchten? (Box rechnet in UTC)", windows)
            ?: P.parseLedWindow(ui.prompt("Zeitfenster UTC, z. B. 18:00-04:00"))
        start = choice.first; end = choice.second
    } else if (old != null) {
        start = old.start; end = old.end
    }
    app.setLed(on, level, start, end)
}

private val editCards: suspend (Ui, ElviApp) -> Unit = { ui, app ->
    val v = app.value("cards")
    val cards = if (v != null) P.parseWhitelist(v).cards else emptyList()
    val options = ArrayList<Pair<String, String>>()
    options.add("add" to "Karte anlegen")
    cards.forEach { options.add("del:$it" to "löschen: $it") }
    options.add("read" to "Liste neu lesen")
    val choice = ui.choose("RFID-Karten (ungetestet an echter Box)", options)
    when {
        choice == "read" -> app.readStatus("cards")
        choice == "add" -> {
            val tag = P.checkCardTag(ui.prompt("Karten-ID (max. 20 Zeichen)"))
            ui.confirm("Karte $tag anlegen?")
            app.card(tag, true)
        }
        else -> {
            val tag = choice.removePrefix("del:")
            ui.confirm("Karte $tag löschen?")
            app.card(tag, false)
        }
    }
}

private val editAutostart: suspend (Ui, ElviApp) -> Unit = { ui, app ->
    var choice = ui.choose("Autostart (Laden ohne Karte)", listOf(
        "999999" to "an (Karten-ID 999999)", "own" to "an mit eigener Karten-ID", "false" to "aus"))
    if (choice == "own") choice = P.checkCardTag(ui.prompt("Karten-ID für Autostart"))
    ui.confirm("Autostart: ${autostartText(choice)}?")
    app.setKey("evb_AutoStart", choice, "Autostart ${autostartText(choice)}")
}

private val editPhase: suspend (Ui, ElviApp) -> Unit = { ui, app ->
    val old = app.effective("ConnectorPhaseRotation")
    if (old.isNullOrEmpty()) throw IllegalArgumentException("Phasenrotation noch unbekannt – erst lesen lassen")
    val phase = ui.choose("Phasenfolge", P.PHASES.map { it to it })
    val value = P.setPhase(old, phase)
    ui.confirm("Phasenfolge auf $phase setzen?", "Nur passend zur Verdrahtung ändern.", true)
    app.setKey("ConnectorPhaseRotation", value)
}

private val editKwh: suspend (Ui, ElviApp) -> Unit = { ui, app ->
    val old = app.effective("evb_ConnectorKWhMeterAddress")
    if (old.isNullOrEmpty()) throw IllegalArgumentException("Zählerwert noch unbekannt – erst lesen lassen")
    val present = ui.choose("kWh-Zähler eingebaut?", listOf(true to "ja", false to "nein"))
    val value = P.setKwh(old, present)
    ui.confirm("kWh-Zähler: ${if (present) "ja" else "nein"}?")
    app.setKey("evb_ConnectorKWhMeterAddress", value)
}

private fun textEditor(key: String, title: String): suspend (Ui, ElviApp) -> Unit = { ui, app ->
    val value = ui.prompt(title, app.effective(key).orEmpty())
    ui.confirm("$title auf '$value' setzen?")
    app.setKey(key, value)
}

private val editRaw: suspend (Ui, ElviApp) -> Unit = { ui, app ->
    val key = ui.prompt("Schlüssel (z. B. evb_APNpass)").trim()
    if (key.isNotEmpty()) {
        if (ui.choose(key, listOf("get" to "lesen", "set" to "schreiben")) == "get") {
            app.readKey(key, announce = true)
        } else {
            val value = ui.prompt("Neuer Wert für $key", secret = "pass" in key.lowercase())
            ui.confirm("$key direkt schreiben?", "Ohne Prüfung! Kann Laden oder Schutzfunktionen beeinträchtigen.", true)
            app.setKey(key, value, "$key (direkt)")
        }
    }
}

private val editFirmware: suspend (Ui, ElviApp) -> Unit = { ui, app ->
    val action = ui.choose("Firmware-Update", listOf(
        "update" to "Update auf ${P.formatVersion(P.FIRMWARE_ONLINE_VERSION)} starten",
        "url" to "Firmware-Adresse eintragen / ändern"))
    if (action == "url") {
        val url = ui.prompt("ftp://…/${P.FIRMWARE_ONLINE_FILE} (leer = löschen)", app.firmwareUrl, secret = true)
        app.setFirmwareUrl(url)
        ui.toast(if (app.firmwareUrl.isEmpty()) "Adresse gelöscht" else "Adresse gespeichert")
    } else {
        val (model, version) = app.firmwarePreflight()
        val old = P.formatVersion(version)
        val new = P.formatVersion(P.FIRMWARE_ONLINE_VERSION)
        ui.confirm("$model: Firmware $old auf $new aktualisieren?",
            "Fehlschlag kann die Box unbrauchbar machen. Nicht stromlos machen, nicht laden.", true)
        if (ui.prompt("Zum Starten UPDATE eintippen").trim() != "UPDATE") {
            throw IllegalArgumentException("Firmware-Update abgebrochen")
        }
        app.firmwareUpdate()
    }
}

/** Box suchen und wählen; auch von Hand oder die Demo-Box. */
suspend fun chooseBox(ui: Ui, app: ElviApp) {
    val devices = ui.busy("Suche Bluetooth-Geräte …") { app.scan() }
    val options = ArrayList<Pair<Pair<String, String>?, String>>()
    for (d in devices) {
        val name = d.name.ifEmpty { "(ohne Namen)" }
        options.add((d.address to d.name) to "${if (d.evbox) "★ " else ""}$name\n${d.address}  ${d.rssi ?: "?"} dBm")
    }
    options.add(null to "Adresse von Hand eingeben")
    options.add((DEMO_ADDRESS to "Demo") to "Demo-Box (simuliert, Kennung 0000000000)")
    val (address, name) = ui.choose(
        if (devices.any { it.evbox }) "Box wählen" else "Box wählen – keine EVBox gefunden", options,
    ) ?: (ui.prompt("Bluetooth-Adresse (AA:BB:CC:DD:EE:FF)").trim().uppercase() to "")
    if (address == DEMO_ADDRESS && app.link.code.isEmpty()) app.setCode("0000000000")
    app.selectBox(address, name)
}

fun buildSections(): List<Section> = listOf(
    Section("Gerät", listOf(
        Row("Box", emptyList(), { it.address.ifEmpty { "keine gewählt – hier tippen" } }) { ui, app -> chooseBox(ui, app) },
        Row("Modell", listOf("evb_BootInfo"), simple("evb_BootInfo", ::bootText)),
        Row("Firmware-Update", emptyList(), {
            "online auf ${P.formatVersion(P.FIRMWARE_ONLINE_VERSION)}" +
                if (it.firmwareUrl.isEmpty()) " – Adresse fehlt" else ""
        }, editFirmware),
    )),
    Section("Backend (OCPP)", listOf(
        Row("Server-URL", listOf("evb_ServerURL"), simple("evb_ServerURL"), editUrl),
        Row("Ladestation online", listOf("evb_UseBackend"), simple("evb_UseBackend", ::onOff), editUseBackend),
    )),
    Section("Ladestrom", listOf(
        Row("Maximalstrom", listOf("evb_MaximumStationCurrent"),
            simple("evb_MaximumStationCurrent", P::formatCurrent),
            currentEditor("evb_MaximumStationCurrent", "evb_MinimumChargeCurrent", true, "Maximalstrom")),
        Row("Minimalstrom", listOf("evb_MinimumChargeCurrent"),
            simple("evb_MinimumChargeCurrent", P::formatCurrent),
            currentEditor("evb_MinimumChargeCurrent", "evb_MaximumStationCurrent", false, "Minimalstrom")),
    )),
    Section("Netzwerk", listOf(
        Row("WLAN", listOf("wifi"), simple("wifi", ::wifiText), editWifi),
        Row("Verbindung", listOf("conninfo"), simple("conninfo", ::connText)),
        Row("Mobilfunk APN", listOf("evb_APNName"), simple("evb_APNName"), textEditor("evb_APNName", "APN-Name")),
        Row("APN-Benutzer", listOf("evb_APNuser"), simple("evb_APNuser"), textEditor("evb_APNuser", "APN-Benutzer")),
    )),
    Section("Bedienung", listOf(
        Row("Autostart", listOf("evb_AutoStart"), simple("evb_AutoStart", ::autostartText), editAutostart),
        Row("RFID-Karten", listOf("cards"), simple("cards", ::cardsText), editCards),
        Row("LEDs", listOf("led"), simple("led", ::ledText), editLed),
    )),
    Section("Installation", listOf(
        Row("Phasenfolge", listOf("ConnectorPhaseRotation"), simple("ConnectorPhaseRotation", P::connectorPhase), editPhase),
        Row("kWh-Zähler", listOf("evb_ConnectorKWhMeterAddress"),
            simple("evb_ConnectorKWhMeterAddress") { if (P.kwhPresent(it)) "ja" else "nein" }, editKwh),
        Row("Fehlerstromschutz", listOf("evb_ConnectorCCID"), simple("evb_ConnectorCCID")),
        Row("AC-Schutz (0 = an)", listOf("evb_ConnectorCCIDAC"), simple("evb_ConnectorCCIDAC")),
        Row("Beliebiger Schlüssel", emptyList(), { "lesen / schreiben" }, editRaw),
    )),
)
