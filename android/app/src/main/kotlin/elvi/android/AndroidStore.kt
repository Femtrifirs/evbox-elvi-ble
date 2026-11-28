package elvi.android

import android.content.Context
import elvi.core.Json
import elvi.core.Store
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date

/** Ablage im privaten App-Speicher (kein Zugriff für andere Apps, kein Cloud-Backup). */
class AndroidStore(private val context: Context) : Store {
    private val prefs = context.getSharedPreferences("elvi", Context.MODE_PRIVATE)
    private val cacheFile get() = File(context.filesDir, "cache.json")
    private val backupFile get() = File(context.filesDir, "backup.jsonl")
    private val journalFile get() = File(context.filesDir, "protokoll.log")

    override fun config(): Map<String, String> =
        prefs.all.mapNotNull { (k, v) -> (v as? String)?.let { k to it } }.toMap()

    override fun saveConfig(values: Map<String, String>) {
        prefs.edit().apply { values.forEach { (k, v) -> putString(k, v) } }.apply()
    }

    private fun readCacheFile(): Map<String, Any?> = try {
        (Json.parse(cacheFile.readText()) as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value } ?: emptyMap()
    } catch (e: Exception) {
        emptyMap()
    }

    override fun cache(address: String): Map<String, String?> =
        (readCacheFile()[address] as? Map<*, *>)?.entries?.associate { it.key.toString() to it.value?.toString() } ?: emptyMap()

    override fun saveCache(address: String, values: Map<String, String?>) {
        val all = LinkedHashMap(readCacheFile())
        all[address] = values
        val tmp = File(cacheFile.path + ".tmp")
        tmp.writeText(Json.encode(all))
        tmp.renameTo(cacheFile)
    }

    override fun backup(address: String, key: String, old: String?, new: String) {
        val entry = mapOf("time" to SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(Date()),
            "box" to address, "key" to key, "old" to old, "new" to new)
        FileOutputStream(backupFile, true).use { it.write((Json.encode(entry) + "\n").toByteArray()) }
    }

    override fun journal(line: String) {
        if (journalFile.exists() && journalFile.length() > MAX_JOURNAL) {
            journalFile.renameTo(File(journalFile.path + ".1"))
        }
        FileOutputStream(journalFile, true).use { it.write((line + "\n").toByteArray()) }
    }

    /** Die letzten Zeilen des Mitschnitts, höchstens [maxBytes] groß. */
    fun journalTail(maxBytes: Int = 100_000): String = try {
        val text = journalFile.readText()
        if (text.length <= maxBytes) text else text.takeLast(maxBytes).substringAfter('\n')
    } catch (e: Exception) {
        ""
    }

    private companion object {
        const val MAX_JOURNAL = 5L * 1024 * 1024
    }
}
