package elvi.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.NonCancellable
import java.util.concurrent.atomic.AtomicLong

/** Die Box hat geantwortet, aber ablehnend - Wiederholen bringt nichts. */
class JobFailed(message: String) : Exception(message)

class NoAnswer : Exception("keine Antwort")

class Job(
    val key: String,          // gleicher key ersetzt einen noch wartenden Auftrag
    val label: String,
    val write: Boolean = false,
    val once: Boolean = false, // nie wiederholen, sobald gesendet (Neustart)
    val run: suspend Job.(Link) -> Unit,
) {
    var attempts = 0
    var sent = false
    var cancelled = false
    var target: String? = null
}

/**
 * Hält die Verbindung am Leben und arbeitet eine Auftragsliste ab.
 *
 * Aufträge bleiben stehen, bis sie erledigt sind. Reißt die Verbindung ab, wird neu
 * verbunden, neu angemeldet und beim unterbrochenen Auftrag weitergemacht.
 *
 * Alles hier läuft auf dem Dispatcher von [scope] (auf Android: Main). Von außen aufgerufene
 * Methoden gehören auf denselben Dispatcher.
 */
class Link(
    var transport: Transport?,
    var code: String,
    private val scope: CoroutineScope,
    val log: (String, String) -> Unit = { _, _ -> },
    val changed: () -> Unit = {},
    val journal: Journal? = null,
) {
    var timeoutMs = 10_000L
    var connectTimeoutMs = 60_000L
    var keepaliveMs = 25_000L
    var retryDelayMs = 2_000L
    var loginTimeoutMs = 20_000L
    var maxAttempts = 5      // Abfragen ohne Antwort; Änderungen geben nie auf
    var silentReconnect = 2  // so viele Anfragen ohne jede Antwort -> neu verbinden

    val queue = ArrayDeque<Job>()
    var current: Job? = null
        private set
    var state = "getrennt"
        private set
    var paused = false
        private set
    var authFailed = false
    var connects = 0
        private set
    var blocked: String? = null // Grund, warum ohne Eingriff kein Verbindungsversuch sinnvoll ist

    /** Verspätete Antworten: (Aktion, Anfrage, Ergebnis). */
    var onLate: (String, Map<String, Any?>, Any?) -> Unit = { _, _, _ -> }

    private val acc = Protocol.Accumulator()
    private val pending = HashMap<String, CompletableDeferred<List<Any?>>>()
    private val boxWaiters = HashMap<String, CompletableDeferred<String>>()
    private val ids = AtomicLong(System.currentTimeMillis())
    private var lost = CompletableDeferred<Unit>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var lastIo = 0L
    private val sendLock = Mutex()
    private var nextTransport: Transport? = null
    private val expired = LinkedHashMap<String, Pair<String, Map<String, Any?>>>()
    private var silent = 0

    init {
        journal?.addSecret(code)
    }

    val online get() = state == "angemeldet"

    private fun now() = System.nanoTime() / 1_000_000

    // ---------- Aufträge ----------
    fun submit(job: Job) {
        queue.removeAll { it.key == job.key }
        if (job.write) { // Änderungen vor reinen Abfragen, in Eingabereihenfolge, Neustart zuletzt
            val pos = queue.indexOfFirst { !it.write || it.key == "reboot" }
            queue.add(if (pos < 0) queue.size else pos, job)
        } else {
            queue.addLast(job)
        }
        wake.trySend(Unit)
        changed()
    }

    fun cancelWrites(): Int {
        val gone = queue.filter { it.write }
        queue.removeAll(gone.toSet())
        current?.takeIf { it.write }?.cancelled = true
        changed()
        return gone.size
    }

    fun pendingWrites(): List<Job> =
        (listOfNotNull(current) + queue).filter { it.write && !it.cancelled }

    fun setPaused(value: Boolean) {
        paused = value
        if (!value) blocked = null
        if (value) onLost()
        wake.trySend(Unit)
    }

    /** Andere Box: laufende Verbindung beenden, danach mit der neuen weitermachen. */
    fun switchTransport(t: Transport) {
        if (transport == null) {
            transport = t
        } else {
            nextTransport = t
            onLost()
        }
        expired.clear()
        authFailed = false
        blocked = null
        wake.trySend(Unit)
    }

    fun updateCode(value: String) {
        code = value
        journal?.addSecret(value)
        authFailed = false
        wake.trySend(Unit)
    }

    // ---------- Senden / Empfangen ----------
    private fun onData(data: ByteArray) {
        lastIo = now()
        silent = 0
        val messages = acc.feed(data)
        recordDropped(acc.dropped)
        acc.dropped.clear()
        for (m in messages) handle(m)
    }

    private fun record(kind: String, content: Any?, unknown: Boolean = false) {
        journal?.write(kind, content, unknown)
    }

    private fun recordDropped(pieces: List<ByteArray>) {
        for (raw in pieces) record("verworfen", String(raw, Charsets.UTF_8), true)
    }

    private fun handle(msg: List<Any?>) {
        val type = (msg[0] as? Number)?.toInt()
        if (type == 3 || type == 4) {
            val uid = msg[1].toString()
            val fut = pending.remove(uid)
            val late = if (fut == null) expired.remove(uid) else null
            record("empfangen", msg, unknown = fut == null && late == null)
            if (fut != null && !fut.isCompleted) {
                fut.complete(msg)
            } else if (late != null && type == 3) {
                onLate(late.first, late.second, msg[2])
            }
        } else if (type == 2 && msg.size >= 4 && msg[3] is Map<*, *>) {
            val payload = msg[3] as Map<*, *>
            val messageId = (payload["messageId"] ?: msg[2]).toString()
            val data = payload["data"]?.toString() ?: ""
            val unknown = msg[2] != "DataTransfer" || messageId !in KNOWN_BOX_CALLS
            record("empfangen", msg, unknown)
            if (unknown) log("Unbekannte Meldung $messageId (mitgeschrieben)", "warn")
            else log("Box meldet $messageId", "info")
            boxWaiters.remove(messageId)?.takeIf { !it.isCompleted }?.complete(data)
            // Antwortformat der Original-App (mit Aktionsname)
            spawn { send(listOf(3, msg[1], msg[2], mapOf("status" to "Accepted"))) }
        } else {
            record("empfangen", msg, true)
            log("Unbekannte Nachricht der Box (mitgeschrieben)", "warn")
        }
    }

    private fun spawn(block: suspend () -> Unit) {
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun send(msg: Any?) {
        sendLock.withLock { // Stücke zweier Nachrichten nie mischen
            record("gesendet", msg)
            for (chunk in Protocol.chunks(Protocol.encode(msg))) {
                if (lost.isCompleted) throw LinkLost("Verbindung getrennt")
                val t = transport ?: throw LinkLost("Keine Box gewählt")
                try {
                    withTimeout(timeoutMs) { t.write(chunk) }
                } catch (e: LinkLost) {
                    throw e
                } catch (e: TimeoutCancellationException) {
                    throw LinkLost("Senden fehlgeschlagen: Zeitüberschreitung")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw LinkLost("Senden fehlgeschlagen: ${e.message ?: e.javaClass.simpleName}")
                }
            }
        }
        lastIo = now()
    }

    private suspend fun <T> await(fut: CompletableDeferred<T>, timeout: Long): T {
        val lostNow = lost
        withTimeoutOrNull(timeout) {
            select<Unit> {
                fut.onAwait { }
                lostNow.onAwait { }
            }
        }
        if (fut.isCompleted) return fut.await()
        if (lostNow.isCompleted) throw LinkLost("Verbindung getrennt")
        throw NoAnswer()
    }

    suspend fun call(action: String, payload: Map<String, Any?>, timeout: Long? = null): Map<String, Any?> {
        val uid = ids.incrementAndGet().toString()
        val fut = CompletableDeferred<List<Any?>>()
        pending[uid] = fut
        val msg: List<Any?>
        try {
            send(listOf(2, uid, action, payload))
            msg = await(fut, timeout ?: timeoutMs)
        } catch (e: NoAnswer) {
            silent++
            expired[uid] = action to payload
            while (expired.size > 50) expired.remove(expired.keys.first())
            throw e
        } finally {
            pending.remove(uid)
        }
        if ((msg[0] as? Number)?.toInt() == 4) {
            if (msg.getOrNull(2) == "SecurityError") throw LinkLost("Anmeldung abgelaufen")
            throw JobFailed("${msg.getOrNull(2)}: ${msg.getOrNull(3) ?: ""}")
        }
        @Suppress("UNCHECKED_CAST")
        return (msg[2] as? Map<String, Any?>) ?: emptyMap()
    }

    // ---------- Befehle ----------
    suspend fun dataTransfer(messageId: String, data: String = "", timeout: Long? = null): String {
        val res = call("DataTransfer",
            mapOf("messageId" to messageId, "vendorId" to "EV-BOX", "data" to data), timeout)
        if (res["status"] != "Accepted") throw JobFailed("$messageId: ${res["status"]}")
        return res["data"]?.toString() ?: ""
    }

    /** Wert eines Schlüssels, null wenn die Box ihn nicht kennt. */
    suspend fun getConfig(key: String): String? {
        val res = call("GetConfiguration", mapOf("key" to listOf(key)))
        // Die Box schreibt manche Schlüssel anders (evb_ConnectorCcid, evb_APNUser)
        for (item in (res["configurationKey"] as? List<*>) ?: emptyList<Any?>()) {
            if (item is Map<*, *> && item["key"].toString().equals(key, ignoreCase = true)) {
                return item["value"]?.toString() ?: ""
            }
        }
        return null
    }

    suspend fun changeConfig(key: String, value: String): String {
        val res = call("ChangeConfiguration", mapOf("key" to key, "value" to value))
        val status = res["status"]
        if (status != "Accepted" && status != "RebootRequired") throw JobFailed("Box meldet $status")
        return status as String
    }

    /** Anstoßen und auf die Meldung warten, die die Box von sich aus schickt. */
    suspend fun requestBoxCall(messageId: String, timeout: Long, trigger: suspend () -> Unit): String {
        val fut = CompletableDeferred<String>()
        boxWaiters[messageId] = fut
        try {
            try {
                trigger()
            } catch (_: NoAnswer) {
                // manche Anfragen werden nur durch die Meldung selbst beantwortet
            }
            return await(fut, timeout)
        } finally {
            boxWaiters.remove(messageId)
        }
    }

    // ---------- Hauptschleife ----------
    private fun onLost() {
        lost.complete(Unit)
        wake.trySend(Unit)
    }

    private fun setState(s: String) {
        state = s
        changed()
    }

    private suspend fun idle(ms: Long) {
        withTimeoutOrNull(ms) { wake.receive() }
    }

    suspend fun run() {
        try {
            while (true) {
                nextTransport?.let {
                    transport?.close()
                    transport = it
                    nextTransport = null
                }
                if (paused || authFailed || blocked != null || code.isEmpty() || transport == null) {
                    setState(when {
                        paused -> "pausiert"
                        blocked != null -> "angehalten – siehe Protokoll"
                        transport == null -> "keine Box gewählt"
                        authFailed -> "Kennung falsch"
                        else -> "Kennung fehlt"
                    })
                    idle(1000)
                    continue
                }
                try {
                    session()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: SetupNeeded) {
                    blocked = e.message
                    log(e.message ?: "Einrichtung nötig", "error")
                } catch (e: Exception) {
                    if (!paused) log("Verbindung: ${e.message ?: e.javaClass.simpleName}", "warn")
                }
                transport?.close()
                if (!(paused || authFailed || blocked != null || nextTransport != null)) {
                    setState("getrennt")
                    idle(retryDelayMs)
                }
            }
        } finally {
            withContext(NonCancellable) { transport?.close() }
        }
    }

    private suspend fun session() {
        val t = transport ?: return
        val myLost = CompletableDeferred<Unit>()
        lost = myLost
        silent = 0
        recordDropped(acc.clear()) // Reste der abgerissenen Verbindung
        setState("verbinde …")
        try {
            withTimeout(connectTimeoutMs) {
                t.connect(
                    onData = { if (lost === myLost) onData(it) },
                    onLost = { if (lost === myLost) onLost() },
                )
            }
        } catch (e: TimeoutCancellationException) {
            throw LinkLost("Zeitüberschreitung beim Verbinden")
        }
        if (lost.isCompleted) throw LinkLost("Verbindung sofort wieder getrennt")
        setState("melde an …")
        try {
            dataTransfer("evbBTConnect", "Android,$code", loginTimeoutMs)
        } catch (e: JobFailed) {
            authFailed = true
            log("Anmeldung abgelehnt - Kennung prüfen", "error")
            return
        }
        connects++
        setState("angemeldet")
        log("Verbunden und angemeldet", "ok")

        while (!lost.isCompleted) {
            if (queue.isNotEmpty()) {
                runNext()
            } else if (now() - lastIo >= keepaliveMs) {
                getConfig("evb_UseBackend")
            } else {
                idle(1000)
            }
        }
        if (!(paused || nextTransport != null)) throw LinkLost("Verbindung getrennt")
    }

    private suspend fun runNext() {
        val job = queue.removeFirst()
        current = job
        changed()
        var retry = false
        var reconnect = false
        try {
            job.run(job, this)
        } catch (e: JobFailed) {
            log("${job.label}: ${e.message}", "error")
        } catch (e: NoAnswer) {
            job.attempts++
            retry = job.write || job.attempts < maxAttempts
            reconnect = silent >= silentReconnect
            log("${job.label}: keine Antwort" + when {
                reconnect && retry -> " - Box reagiert nicht, verbinde neu"
                retry -> ""
                else -> " - aufgegeben"
            }, if (retry) "warn" else "error")
        } catch (e: LinkLost) {
            retry = true
            throw e
        } catch (e: CancellationException) {
            retry = true
            throw e
        } catch (e: Exception) { // unerwartetes Antwortformat o. ä.
            log("${job.label}: ${e.javaClass.simpleName}: ${e.message}", "error")
        } finally {
            current = null
            if (retry && job.once && job.sent) {
                log("${job.label}: gesendet, Bestätigung fehlt - wird nicht wiederholt", "warn")
                retry = false
            }
            val replaced = queue.any { it.key == job.key }
            if (retry && !job.cancelled && !replaced) queue.addFirst(job)
            changed()
        }
        if (reconnect) {
            silent = 0
            throw LinkLost("Box antwortet nicht mehr")
        }
    }

    companion object {
        /** Meldungen der Box, die das Programm auswertet. Alles andere gilt als unbekannt. */
        val KNOWN_BOX_CALLS = setOf("evbConnectionInfo", "evbWifiScan")
    }
}
