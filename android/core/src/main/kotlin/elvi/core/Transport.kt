package elvi.core

open class LinkLost(message: String) : Exception(message)

/** Ohne Eingriff des Benutzers geht es nicht weiter; nicht endlos wiederholen. */
class SetupNeeded(message: String) : LinkLost(message)

/**
 * Bluetooth-Verbindung zur Box. Alle Aufrufe und Rückrufe geschehen auf dem Thread bzw.
 * Dispatcher der [Link]; Implementierungen müssen Rückrufe der Plattform dorthin umleiten.
 */
interface Transport {
    /** Verbindet, aktiviert die Benachrichtigungen und wartet die Einschwingzeit ab. */
    suspend fun connect(onData: (ByteArray) -> Unit, onLost: () -> Unit)

    /** Ein Stück (höchstens [Protocol.CHUNK] Bytes), mit Quittung. */
    suspend fun write(chunk: ByteArray)

    /** Darf mehrfach und ohne vorheriges connect aufgerufen werden. */
    suspend fun close()
}

class Device(val address: String, val name: String, val rssi: Int?, val evbox: Boolean)

/** EVBox-Geräte zuerst, dann Geräte mit Namen, jeweils stärkstes Signal zuerst. */
fun sortDevices(devices: List<Device>): List<Device> =
    devices.sortedWith(compareBy<Device>({ !it.evbox }, { it.name.isEmpty() }, { -(it.rssi ?: -999) }))

fun interface Scanner {
    suspend fun scan(timeoutMs: Long): List<Device>
}
