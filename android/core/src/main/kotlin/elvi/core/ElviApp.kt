package elvi.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date

class LogEntry(val time: String, val level: String, val text: String)

/** Anwendungslogik ohne Bildschirm: bekannte Werte und die Aufträge dazu. */
class ElviApp(
    transport: Transport?,
    address: String,
    code: String,
    val store: Store,
    private val scope: CoroutineScope,
    private val onChange: () -> Unit = {},
    private val scanner: Scanner? = null,
    private val makeTransport: (String) -> Transport = { error("kein Transport") },
) {
    var address: String = address
        private set

    // Name -> Rohwert, null = Box kennt den Schlüssel nicht. Fehlt der Name: noch nicht gelesen.
    val values = LinkedHashMap<String, String?>(if (address.isNotEmpty()) store.cache(address) else emptyMap())
    val fresh = HashSet<String>() // in dieser Sitzung gelesen
    val logs = ArrayDeque<LogEntry>()
    var networks: List<Protocol.Network>? = null
        private set
    var rebootNeeded = false
        private set
    var wifiTimeoutMs = 60_000L
    var wifiPollMs = 2_000L

    val journal = Journal { store.journal(it) }
    private var journalWarned = false
    val link = Link(transport, code, scope, { text, level -> log(text, level) }, { onChange() }, journal)

    init {
        link.onLate = ::lateAnswer
    }

    fun start() {
        scope.launch { link.run() }
    }

    private fun lateAnswer(action: String, payload: Map<String, Any?>, result: Any?) {
        if (action == "GetConfiguration" && result is Map<*, *>) {
            val wanted = ((payload["key"] as? List<*>)?.firstOrNull() ?: "").toString()
            for (item in (result["configurationKey"] as? List<*>) ?: emptyList<Any?>()) {
                if (item is Map<*, *> && item["key"].toString().equals(wanted, ignoreCase = true)) {
                    remember(wanted, item["value"]?.toString() ?: "")
                }
            }
        }
    }

    fun log(text: String, level: String = "info") {
        logs.addLast(LogEntry(SimpleDateFormat("HH:mm:ss").format(Date()), level, text))
        while (logs.size > 200) logs.removeFirst()
        journal.write("ereignis", text)
        val err = journal.error
        if (err != null && !journalWarned) {
            journalWarned = true
            logs.addLast(LogEntry(SimpleDateFormat("HH:mm:ss").format(Date()), "error", "Mitschnitt nicht möglich: $err"))
        }
        onChange()
    }

    /** Umgebung absuchen; die Verbindung ruht solange, damit sich nichts stört. */
    suspend fun scan(timeoutMs: Long = 8_000): List<Device> {
        val s = scanner ?: throw IllegalArgumentException("Kein Scanner verfügbar")
        val wasPaused = link.paused
        link.setPaused(true)
        try {
            return s.scan(timeoutMs)
        } finally {
            link.setPaused(wasPaused)
        }
    }

    /** Auf eine andere Box umschalten und merken. */
    fun selectBox(newAddress: String, name: String = "") {
        val addr = newAddress.trim().uppercase()
        if (addr == address) return
        val dropped = link.cancelWrites()
        if (dropped > 0) log("$dropped vorgemerkte Änderung(en) für die alte Box verworfen", "warn")
        link.queue.clear()
        address = addr
        values.clear()
        values.putAll(store.cache(addr))
        fresh.clear()
        networks = null
        rebootNeeded = false
        try {
            store.saveConfig(mapOf("address" to addr))
        } catch (e: Exception) {
            log("Auswahl nicht gespeichert: ${e.message}", "warn")
        }
        link.switchTransport(makeTransport(addr))
        log("Box gewählt: ${if (name.isNotEmpty()) "$name " else ""}$addr", "ok")
        refreshAll()
    }

    fun setCode(code: String) {
        link.updateCode(code)
        try {
            store.saveConfig(mapOf("code" to code))
        } catch (e: Exception) {
            log("Kennung nicht gespeichert: ${e.message}", "warn")
        }
        log("Kennung geändert", "ok")
    }

    fun value(name: String): String? = values[name]

    /** Wert unter Berücksichtigung noch wartender Änderungen. */
    fun effective(name: String): String? {
        for (job in link.pendingWrites().reversed()) if (job.key == "set:$name") return job.target
        return value(name)
    }

    private fun remember(name: String, value: String?) {
        values[name] = value
        fresh.add(name)
        try {
            store.saveCache(address, values)
        } catch (e: Exception) {
            log("Stand nicht gespeichert: ${e.message}", "warn")
        }
        onChange()
    }

    // ---------- Lesen ----------
    fun readKey(key: String, announce: Boolean = false) {
        link.submit(Job("get:$key", "Lese $key") { link ->
            val v = link.getConfig(key)
            remember(key, v)
            if (announce) log("$key = ${v ?: "unbekannt"}", "ok")
        })
    }

    fun readStatus(name: String) {
        link.submit(Job("get:$name", "Lese $name") { link ->
            remember(name, link.dataTransfer(STATUS_QUERIES.getValue(name)))
        })
    }

    fun readConnectionInfo() {
        link.submit(Job("get:conninfo", "Lese Verbindungsinfo") { link ->
            val data = link.requestBoxCall("evbConnectionInfo", 15_000) {
                link.changeConfig("evb_Trigger", "ConnectionInfo")
            }
            remember("conninfo", data)
        })
    }

    fun refreshAll() {
        // das Wichtigste zuerst, falls die Verbindung früh abreißt
        for (key in CONFIG_KEYS.take(5)) readKey(key)
        readStatus("wifi")
        for (key in CONFIG_KEYS.drop(5)) readKey(key)
        readStatus("led")
        readStatus("cards")
        readConnectionInfo()
    }

    // ---------- Schreiben ----------
    private fun submitWrite(key: String, label: String, once: Boolean = false, target: String? = null,
                            run: suspend Job.(Link) -> Unit) {
        val job = Job(key, label, write = true, once = once, run = run)
        job.target = target
        link.submit(job)
        log("Vorgemerkt: $label")
    }

    /** Alten Wert sichern, schreiben, zur Kontrolle erneut lesen. */
    fun setKey(key: String, value: String, label: String = "$key = $value") {
        if ("pass" in key.lowercase()) journal.addSecret(value)
        var backedUp = false
        submitWrite("set:$key", label, target = value) { link ->
            if (!backedUp) { // bei Wiederholung nicht den neuen Wert als alten sichern
                val old = link.getConfig(key)
                val secret = "pass" in key.lowercase()
                store.backup(address, key, if (secret) "***" else old, if (secret) "***" else value)
                backedUp = true
            }
            val status = link.changeConfig(key, value)
            if (status == "RebootRequired") rebootNeeded = true
            val new = link.getConfig(key)
            remember(key, new)
            if (new != null && new != value && status == "Accepted") {
                throw JobFailed("Kontrolle: Box meldet weiterhin '$new'")
            }
            log("$label: erledigt" + if (status == "RebootRequired") " (Neustart nötig)" else "", "ok")
        }
    }

    private fun action(messageId: String, data: String, label: String, after: String? = null, key: String? = null) {
        submitWrite(key ?: "do:$messageId", label) { link ->
            link.dataTransfer(messageId, data)
            log("$label: erledigt", "ok")
            if (after != null) readStatus(after)
        }
    }

    fun blink() = action("evbBTShow", "", "Box blinken lassen")

    fun setLed(on: Boolean, level: Int, start: String = Protocol.LED_DAY_START, end: String = Protocol.LED_DAY_END) {
        val window = if (start to end == Protocol.LED_ALL_DAY) "" else ", ${start.take(5)}–${end.take(5)} UTC"
        action("evbLEDsIdleSet", Protocol.ledPayload(on, level, start, end),
            "LEDs ${if (on) "an" else "aus"}, $level %$window", after = "led", key = "led")
    }

    fun wifiClear() = action("evbWifiClear", "", "WLAN vergessen", after = "wifi", key = "wifi")

    fun wifiScan() {
        link.submit(Job("scan", "WLAN-Suche") { link ->
            val data = link.requestBoxCall("evbWifiScan", 30_000) { link.dataTransfer("evbWifiScan") }
            networks = Protocol.parseWifiScan(data).also { log("WLAN-Suche: ${it.size} Netze", "ok") }
            onChange()
        })
    }

    fun wifiSet(ssid: String, bssid: String, password: String) {
        val payload = Protocol.wifiSetPayload(ssid, bssid, password)
        journal.addSecret(password)
        submitWrite("wifi", "WLAN verbinden mit $ssid") { link ->
            link.dataTransfer("evbWifiSet", payload)
            val start = System.nanoTime() / 1_000_000
            while (System.nanoTime() / 1_000_000 - start < wifiTimeoutMs) {
                delay(wifiPollMs)
                val data = link.dataTransfer("evbWifiStatusGet")
                remember("wifi", data)
                val st = Protocol.parseWifiStatus(data)
                if (st.code == "7" && st.ssid == ssid) {
                    log("WLAN verbunden, IP ${st.ip}", "ok")
                    return@submitWrite
                }
                if (st.code == "4") throw JobFailed("falsches Passwort")
                if (st.code == "0" && System.nanoTime() / 1_000_000 - start > wifiTimeoutMs / 4) {
                    throw JobFailed("Box meldet 'getrennt'")
                }
            }
            throw JobFailed("Zeitüberschreitung beim WLAN-Aufbau")
        }
    }

    fun card(tag: String, add: Boolean) {
        val label = "Karte $tag ${if (add) "anlegen" else "löschen"}"
        submitWrite("card:$tag", label) { link ->
            if (add) {
                val enabled = link.getConfig("LocalAuthListEnabled")
                if (enabled != null && !enabled.equals("true", ignoreCase = true)) {
                    if (link.changeConfig("LocalAuthListEnabled", "true") == "RebootRequired") rebootNeeded = true
                }
            }
            val current = Protocol.parseWhitelist(link.dataTransfer("evbWhiteListGet"))
            if ((tag in current.cards) != add) {
                val entry: Map<String, Any?> = if (add) {
                    mapOf("idTagInfo" to mapOf("status" to "Accepted"), "idTag" to tag)
                } else {
                    mapOf("idTag" to tag)
                }
                val res = link.call("SendLocalList", mapOf(
                    "listVersion" to (current.version ?: 0) + 1,
                    "localAuthorizationList" to listOf(entry), "updateType" to "Differential"))
                if (res["status"] != "Accepted") throw JobFailed("Box meldet ${res["status"]}")
            }
            val data = link.dataTransfer("evbWhiteListGet")
            remember("cards", data)
            if ((tag in Protocol.parseWhitelist(data).cards) != add) throw JobFailed("Kartenliste der Box ist unverändert")
            log("$label: erledigt", "ok")
        }
    }

    fun reboot() {
        // ein Neustart kommt immer hinter alle anderen Änderungen
        submitWrite("reboot", "Neustart der Box", once = true) { link ->
            sent = true
            val res = try {
                link.call("Reset", mapOf("type" to "Hard"))
            } catch (e: NoAnswer) {
                log("Neustart gesendet, keine Bestätigung", "warn")
                return@submitWrite
            }
            if (res["status"] != "Accepted") throw JobFailed("Box meldet ${res["status"]}")
            rebootNeeded = false
            log("Box startet neu", "ok")
            refreshAll()
        }
    }

    companion object {
        val CONFIG_KEYS = listOf(
            "evb_BootInfo", "evb_ServerURL", "evb_UseBackend", "evb_MaximumStationCurrent",
            "evb_MinimumChargeCurrent", "ConnectorPhaseRotation", "evb_AutoStart",
            "evb_ConnectorKWhMeterAddress", "evb_ConnectorCCID", "evb_ConnectorCCIDAC",
            "evb_APNName", "evb_APNuser",
        )

        /** DataTransfer-Abfragen: Name im Cache -> messageId */
        val STATUS_QUERIES = mapOf("wifi" to "evbWifiStatusGet", "led" to "evbLEDsIdleGet", "cards" to "evbWhiteListGet")
    }
}
