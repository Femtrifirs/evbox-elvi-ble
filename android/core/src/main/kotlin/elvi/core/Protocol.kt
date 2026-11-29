package elvi.core

/** Reine Protokoll-Logik: Framing, Wertformate, Prüfungen. Ohne BLE und ohne UI. */
object Protocol {
    const val SERVICE = "2456e1b9-26e2-8f83-e744-f34f01e9d701"
    const val FIFO = "2456e1b9-26e2-8f83-e744-f34f01e9d703"
    const val CHUNK = 20

    val LED_LEVELS = listOf(15, 30, 50, 100)
    val PHASES = listOf("RST", "RTS", "SRT", "STR", "TRS", "TSR")
    val WIFI_CODES = mapOf("7" to "verbunden", "4" to "falsches Passwort", "0" to "getrennt",
        "3" to "Verbindungsaufbau", "6" to "Verbindungsaufbau")
    const val CURRENT_MIN_A = 6.0
    const val CURRENT_MAX_A = 32.0
    const val MAX_MESSAGE = 64 * 1024

    // ---------- Framing ----------
    fun encode(msg: Any?): ByteArray {
        val body = Json.encode(msg).toByteArray(Charsets.UTF_8)
        return body.size.toString().toByteArray(Charsets.US_ASCII) + body
    }

    fun chunks(data: ByteArray, size: Int = CHUNK): List<ByteArray> =
        (data.indices step size).map { data.copyOfRange(it, minOf(it + size, data.size)) }

    /** Setzt `<Länge><JSON>`-Nachrichten aus beliebig geschnittenen Stücken zusammen. */
    class Accumulator {
        // Byte-für-Byte als Latin-1-Text, damit Längen Bytes zählen und Regex nutzbar ist.
        private var buf = ""
        val dropped = ArrayList<ByteArray>() // nicht lesbare Bytes, für den Mitschnitt

        private fun raw(s: String) = s.toByteArray(Charsets.ISO_8859_1)

        /** Puffer leeren und alles zurückgeben, was nicht verarbeitet wurde. */
        fun clear(): List<ByteArray> {
            val rest = dropped.toList() + (if (buf.isNotEmpty()) listOf(raw(buf)) else emptyList())
            buf = ""
            dropped.clear()
            return rest
        }

        fun feed(data: ByteArray): List<List<Any?>> {
            buf += String(data, Charsets.ISO_8859_1)
            val out = ArrayList<List<Any?>>()
            while (buf.isNotEmpty()) {
                val digits = buf.takeWhile { it in '0'..'9' }
                if (digits.length == buf.length) break // Länge noch unvollständig
                if (digits.isEmpty() || buf[digits.length] != '[') {
                    // Reste einer abgerissenen Nachricht: bis zum nächsten Anfang verwerfen
                    val next = START.find(buf, 1)
                    val cut = next?.range?.first ?: buf.length
                    dropped.add(raw(buf.substring(0, cut)))
                    buf = buf.substring(cut)
                    continue
                }
                val length = digits.toLongOrNull() ?: Long.MAX_VALUE
                if (length > MAX_MESSAGE) {
                    dropped.add(raw(digits))
                    buf = buf.substring(digits.length)
                    continue
                }
                val end = digits.length + length.toInt()
                if (buf.length < end) break
                val bodyRaw = buf.substring(digits.length, end)
                buf = buf.substring(end)
                val msg = try {
                    Json.parse(String(raw(bodyRaw), Charsets.UTF_8))
                } catch (e: IllegalArgumentException) {
                    dropped.add(raw(bodyRaw))
                    continue
                }
                if (msg is List<*> && msg.size >= 3) out.add(msg) else dropped.add(raw(bodyRaw))
            }
            return out
        }

        private companion object {
            val START = Regex("""\d+\[[234],""")
        }
    }

    // ---------- Wertformate ----------
    fun int(s: String?): Int? = s?.trim()?.toIntOrNull()

    class WifiStatus(val code: String, val state: String, val ssid: String, val rssi: Int?,
                     val ip: String, val netmask: String, val gateway: String, val dns: String)

    fun parseWifiStatus(data: String): WifiStatus {
        val f = data.split(",").toMutableList()
        while (f.size < 11) f.add("")
        return WifiStatus(f[0], WIFI_CODES[f[0]] ?: "Status ${f[0]}", f[1], int(f[4]),
            f[5], f[6], f[7], f[8])
    }

    class Network(val ssid: String, val bssid: String, val rssi: Int, val open: Boolean, val auth: String)

    /** Netze aus {ssid,bssid,?,?,rssi,auth1;auth2}-Blöcken, stärkstes zuerst. */
    fun parseWifiScan(data: String?): List<Network> {
        val nets = LinkedHashMap<String, Network>()
        for (m in Regex("""\{([^}]*)\}""").findAll(data ?: "")) {
            val block = Regex("""\[([^\]]*)\]""").replace(m.groupValues[1]) { it.groupValues[1].replace(",", ";") }
            val f = block.split(",").map { it.trim() }
            if (f.size < 6 || f[0].isEmpty()) continue
            val auth = f[5].split(";").map { it.trim() }.filter { it.isNotEmpty() }
            val net = Network(f[0], f[1], int(f[4]) ?: 0,
                auth.isEmpty() || auth.all { it.lowercase() in listOf("open", "none") }, auth.joinToString(" "))
            val old = nets[f[1]]
            if (old == null || net.rssi > old.rssi) nets[f[1]] = net
        }
        return nets.values.sortedByDescending { it.rssi }
    }

    fun wifiSetPayload(ssid: String, bssid: String, password: String): String {
        for ((name, value) in listOf("SSID" to ssid, "BSSID" to bssid, "Passwort" to password)) {
            if (value.any { it in ",{}\r\n" }) {
                throw IllegalArgumentException("$name darf kein Komma und keine geschweiften Klammern enthalten")
            }
        }
        if (ssid.isEmpty()) throw IllegalArgumentException("SSID fehlt")
        if (password.isEmpty()) return "$ssid,$bssid,{Open,,,,,},,"
        return "$ssid,$bssid,{WPA/WPA2 PSK,,$password,,,},,"
    }

    class ConnectionInfo(val active: String, val wifiRssi: Int?, val sim: Boolean, val cellRssi: Int?)

    fun parseConnectionInfo(data: String): ConnectionInfo {
        val parts = data.split(",{").map { it.replace("}", "") }.toMutableList()
        while (parts.size < 3) parts.add("")
        val wifi = parts[1].split(",")
        val cell = parts[2].split(",")
        fun at(l: List<String>, i: Int) = if (i < l.size) int(l[i]) else null
        return ConnectionInfo(parts[0].trim(), at(wifi, 3), (at(cell, 1) ?: 0) != 0, at(cell, 4))
    }

    const val LED_DAY_START = "00:00:00Z"
    const val LED_DAY_END = "23:59:59Z"
    val LED_ALL_DAY = LED_DAY_START to LED_DAY_END

    class Led(val on: Boolean, val start: String, val end: String, val level: Int)

    /** "On,19:00:00Z,05:00:00Z,50" -> an/aus, Zeitfenster (UTC), Helligkeit. */
    fun parseLed(data: String): Led {
        val f = data.split(",").map { it.trim() }.toMutableList()
        while (f.size < 4) f.add("")
        return Led(f[0] != "Off", f[1].ifEmpty { LED_DAY_START }, f[2].ifEmpty { LED_DAY_END }, int(f[3]) ?: 50)
    }

    /** "19:00-05:00" (UTC) -> ("19:00:00Z", "05:00:00Z"). */
    fun parseLedWindow(text: String?): Pair<String, String> {
        val m = Regex("""\s*(\d{1,2}):(\d{2})\s*-\s*(\d{1,2}):(\d{2})\s*""").matchEntire(text ?: "")
        if (m == null || m.groupValues[1].toInt() > 23 || m.groupValues[3].toInt() > 23 ||
            m.groupValues[2].toInt() > 59 || m.groupValues[4].toInt() > 59) {
            throw IllegalArgumentException("Zeitfenster als HH:MM-HH:MM eingeben, z. B. 19:00-05:00")
        }
        val g = m.groupValues
        return "%02d:%s:00Z".format(g[1].toInt(), g[2]) to "%02d:%s:00Z".format(g[3].toInt(), g[4])
    }

    fun ledPayload(on: Boolean, level: Int, start: String = LED_DAY_START, end: String = LED_DAY_END): String {
        if (level !in LED_LEVELS) throw IllegalArgumentException("Helligkeit muss 15, 30, 50 oder 100 % sein")
        for (t in listOf(start, end)) {
            if (!Regex("""\d{2}:\d{2}:\d{2}Z""").matches(t)) throw IllegalArgumentException("Ungültige Uhrzeit $t")
        }
        return "${if (on) "On" else "Off"},$start,$end,$level"
    }

    class Whitelist(val version: Int?, val max: Int?, val cards: List<String>)

    /** "<version>,<max>,{karte,...}..." -> Version, Kapazität, Karten. */
    fun parseWhitelist(data: String): Whitelist {
        val head = data.substringBefore("{").split(",")
        val cards = Regex("""\{([^}]*)\}""").findAll(data).map { it.groupValues[1].split(",")[0].trim() }
        return Whitelist(int(head.getOrNull(0)), int(head.getOrNull(1)), cards.filter { it.isNotEmpty() }.toList())
    }

    class BootInfo(val vendor: String, val model: String, val serial: String, val firmware: String)

    fun parseBootInfo(value: String): BootInfo {
        val f = value.split(",").toMutableList()
        while (f.size < 4) f.add("")
        return BootInfo(f[0], f[1], f[2], f[3])
    }

    /** Ganze Zahlen ohne Nachkommastelle, sonst eine ("16", "6.5"), wie Pythons :g. */
    fun fmtNumber(x: Double): String = if (x == Math.rint(x)) x.toLong().toString() else x.toString()

    fun formatCurrent(value: String): String = int(value)?.let { fmtNumber(it / 10.0) + " A" } ?: value

    /** Eingabe in Ampere -> Wert in 0,1 A. [other]: Min bzw. Max in 0,1 A. */
    fun currentToValue(text: String, other: String? = null, isMax: Boolean = true): String {
        val amps = text.trim().replace(',', '.').trimEnd('a', 'A', ' ').toDoubleOrNull()
            ?: throw IllegalArgumentException("Bitte eine Zahl in Ampere eingeben")
        if (!(amps >= CURRENT_MIN_A && amps <= CURRENT_MAX_A)) throw IllegalArgumentException("Erlaubt sind 6 bis 32 A")
        val value = Math.rint(amps * 10).toInt()
        val o = int(other)
        if (o != null) {
            if (isMax && value < o) throw IllegalArgumentException("Maximum liegt unter dem Minimum (${fmtNumber(o / 10.0)} A)")
            if (!isMax && value > o) throw IllegalArgumentException("Minimum liegt über dem Maximum (${fmtNumber(o / 10.0)} A)")
        }
        return value.toString()
    }

    fun normalizeUrl(url: String): String {
        val u = url.trim()
        if (!Regex("""wss?://[^\s/]+(/\S*)?""").matches(u)) {
            throw IllegalArgumentException("URL muss mit ws:// oder wss:// beginnen, z. B. ws://192.168.1.10:8887/")
        }
        return if (u.endsWith("/")) u else "$u/"
    }

    private fun connectors(value: String) = value.split(",").filter { it.isNotBlank() }.map { it.replace(" ", "") }

    fun connectorPhase(value: String): String {
        for (e in connectors(value)) {
            if (e.substringBefore(".") != "0") return e.substringAfter(".", "")
        }
        return value
    }

    fun setPhase(value: String, phase: String): String {
        if (phase !in PHASES) throw IllegalArgumentException("Ungültige Phasenfolge")
        val entries = connectors(value)
        if (entries.none { it.substringBefore(".") != "0" }) {
            throw IllegalArgumentException("Keine Connector-ID im aktuellen Wert gefunden")
        }
        return entries.joinToString(",") { if (it.substringBefore(".") == "0") it else "${it.substringBefore(".")}.$phase" }
    }

    fun kwhPresent(value: String): Boolean {
        val first = value.split(",")[0].trim()
        return if ("." in first) first.substringAfterLast(".") == "1" else first == "1"
    }

    fun setKwh(value: String, present: Boolean): String {
        val flag = if (present) "1" else "0"
        val parts = value.split(",").map { it.trim() }
        if ("." in parts[0]) return "${parts[0].substringBeforeLast(".")}.$flag" // <connectorId>.<1|0>
        if (parts.size >= 2 && parts[1].isNotEmpty()) return "$flag,${parts[1]}" // alt: <1|0>,<connectorId>
        throw IllegalArgumentException("Unbekanntes Zählerformat")
    }

    /** Kartenkennung wie in der Konsolenversion: 1 bis 20 Buchstaben/Ziffern. */
    fun checkCardTag(tag: String): String {
        val t = tag.trim()
        if (t.isEmpty() || t.length > 20 || !t.all { it.isLetterOrDigit() }) {
            throw IllegalArgumentException("Karten-ID: 1 bis 20 Buchstaben/Ziffern")
        }
        return t
    }

    // ---------- Firmware (Online-Update wie in der Installationsansicht der Original-App) ----------
    const val FIRMWARE_ONLINE_FILE = "G4P0425B0425v1.evb"
    val FIRMWARE_ONLINE_VERSION = 425 to 1

    /** Letztes Vorkommen von <Zahl>v<Zahl>, wie in der Original-App. */
    fun parseFirmwareVersion(text: String?): Pair<Int, Int>? =
        Regex("""(\d+)v(\d+)""").findAll(text ?: "").lastOrNull()?.let { it.groupValues[1].toInt() to it.groupValues[2].toInt() }

    fun formatVersion(v: Pair<Int, Int>) = "${v.first}v${v.second}"

    fun checkFirmwareUrl(url: String?): String {
        if (url == null || !Regex("""ftp://[^\s"\\]+/""" + Regex.escape(FIRMWARE_ONLINE_FILE)).matches(url)) {
            throw IllegalArgumentException("Firmware-Adresse fehlt oder zeigt nicht auf $FIRMWARE_ONLINE_FILE")
        }
        return url
    }

    /** Adresse ohne Zugangsdaten, für die Anzeige. */
    fun hideCredentials(url: String) = Regex("""(\w+://[^/\s:@]+):[^/\s@]+@""").replace(url) { "${it.groupValues[1]}:***@" }

    /** Prüft, ob 425v1 für diese Box in Frage kommt. Gibt (Modell, aktuelle Version) zurück. */
    fun checkFirmwareTarget(bootValue: String?): Pair<String, Pair<Int, Int>> {
        val boot = parseBootInfo(bootValue ?: "")
        // Bewusst eng: nur die Bauart "G4-". Für G4Q kennt die App keine Datei,
        // G4E und G4X wurden nie ausprobiert.
        if (!boot.model.startsWith("G4-")) {
            throw IllegalArgumentException("Update nur für Modelle 'G4-…', Box meldet '${boot.model.ifEmpty { "unbekannt" }}'")
        }
        val version = parseFirmwareVersion(boot.firmware)
            ?: throw IllegalArgumentException("Firmwareversion nicht lesbar: '${boot.firmware}'")
        if (version.first > FIRMWARE_ONLINE_VERSION.first ||
            (version.first == FIRMWARE_ONLINE_VERSION.first && version.second >= FIRMWARE_ONLINE_VERSION.second)) {
            throw IllegalArgumentException("Box hat bereits ${formatVersion(version)}, " +
                "${formatVersion(FIRMWARE_ONLINE_VERSION)} wäre nicht neuer")
        }
        return boot.model to version
    }
}
