package elvi.core

import java.text.SimpleDateFormat
import java.util.Date

/** Mitschnitt aller Nachrichten (eine JSON-Zeile je Ereignis), Geheimnisse geschwärzt. */
class Journal(private val sink: (String) -> Unit) {
    private val secrets = LinkedHashSet<String>()
    var error: String? = null // letzter Schreibfehler, der Betrieb läuft trotzdem weiter
        private set

    fun addSecret(value: String?) {
        if (value != null && value.length >= 4) secrets.add(value)
    }

    /** Bekannte Stellen für Kennung und Passwörter, unabhängig von gemerkten Werten. */
    private fun structural(node: Any?): Any? {
        if (node is List<*>) return node.map { structural(it) }
        if (node !is Map<*, *>) return node
        val out = LinkedHashMap<Any?, Any?>()
        for ((k, v) in node) out[k] = structural(v)
        val data = out["data"]
        if (out["messageId"] == "evbBTConnect" && data is String) {
            addSecret(data.substringAfter(",", ""))
            out["data"] = data.substringBefore(",") + "," + HIDDEN
        } else if (out["messageId"] == "evbWifiSet" && data is String) {
            out["data"] = WIFI_SET.replace(data) { "{${it.groupValues[1]},,$HIDDEN,,,},," }
        }
        val value = out["value"]
        if ("pass" in out["key"].toString().lowercase() && value is String && value.isNotEmpty()) {
            addSecret(value)
            out["value"] = HIDDEN
        }
        return out
    }

    private fun scrub(node: Any?): Any? = when (node) {
        is String -> {
            var s: String = node
            for (secret in secrets.sortedByDescending { it.length }) s = s.replace(secret, HIDDEN)
            // Zugangsdaten in Adressen, z. B. ftp://name:passwort@host
            CREDENTIALS.replace(s) { "${it.groupValues[1]}:$HIDDEN@" }
        }
        is List<*> -> node.map { scrub(it) }
        is Map<*, *> -> node.entries.associate { (k, v) -> scrub(k) to scrub(v) }
        else -> node
    }

    /** [kind]: "gesendet", "empfangen", "verworfen" oder "ereignis". */
    fun write(kind: String, content: Any?, unknown: Boolean = false) {
        val entry = LinkedHashMap<String, Any?>()
        entry["zeit"] = SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(Date())
        entry["art"] = kind
        if (unknown) entry["unbekannt"] = true
        entry["inhalt"] = scrub(structural(content))
        try {
            sink(Json.encode(entry))
        } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
        }
    }

    companion object {
        const val HIDDEN = "***"
        private val WIFI_SET = Regex("""\{(WPA[^,]*),,.*,,,\},,$""")
        private val CREDENTIALS = Regex("""(\w+://[^/\s:@"]+):[^/\s@"]+@""")
    }
}
