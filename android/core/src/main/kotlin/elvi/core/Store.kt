package elvi.core

/** Lokale Ablage: Konfiguration (mit Kennung), letzter Stand, Sicherung. */
interface Store {
    fun config(): Map<String, String>
    fun saveConfig(values: Map<String, String>)

    /** Zuletzt gelesene Werte einer Box; null = Box kennt den Schlüssel nicht. */
    fun cache(address: String): Map<String, String?>
    fun saveCache(address: String, values: Map<String, String?>)

    fun backup(address: String, key: String, old: String?, new: String)

    /** Eine Zeile des Mitschnitts anhängen. */
    fun journal(line: String)
}

class MemoryStore : Store {
    val config = LinkedHashMap<String, String>()
    val caches = HashMap<String, Map<String, String?>>()
    val backups = ArrayList<Triple<String, String?, String>>()
    val journalLines = ArrayList<String>()
    override fun config(): Map<String, String> = config
    override fun saveConfig(values: Map<String, String>) { config.putAll(values) }
    override fun cache(address: String) = caches[address] ?: emptyMap()
    override fun saveCache(address: String, values: Map<String, String?>) { caches[address] = values.toMap() }
    override fun backup(address: String, key: String, old: String?, new: String) { backups.add(Triple(key, old, new)) }
    override fun journal(line: String) { journalLines.add(line) }
}
