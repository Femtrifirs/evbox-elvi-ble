package elvi.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.random.Random

/** Simulierte Elvi mit wackeliger Verbindung. Zustand lebt nur im Speicher. */
class DemoBox(
    private val scope: CoroutineScope,
    var dropRate: Double = 0.01,
    var delayMs: Long = 10,
    val code: String = "0000000000",
    var settleMs: Long = 300,
) : Transport {
    var connected = false
        private set
    var authed = false
        private set
    private var onData: (ByteArray) -> Unit = {}
    private var onLost: () -> Unit = {}
    private val acc = Protocol.Accumulator()
    private val txLock = Mutex()
    val received = ArrayList<List<Any?>>()
    val config = linkedMapOf(
        "evb_ServerURL" to "ws://everon.io/ocpp/", "evb_UseBackend" to "false",
        "evb_MaximumStationCurrent" to "320", "evb_MinimumChargeCurrent" to "60",
        "ConnectorPhaseRotation" to "0.Unknown,12345678.RST", "evb_AutoStart" to "999999",
        "evb_BootInfo" to "EV-BOX,G4-DEMO,12345678,P0420B0420v1.demo_U6.0.0,,",
        "evb_ConnectorKWhMeterAddress" to "12345678.0",
        "evb_ConnectorCCID" to "12345678.CCID V2 Trip EU", "evb_ConnectorCCIDAC" to "12345678.0",
        "evb_APNName" to "m2m.example", "evb_APNuser" to "", "LocalAuthListEnabled" to "false",
    )
    var wifi = "7,DemoNetz,AABBCCDDEEFF,1,-46,192.168.1.50,255.255.255.0,192.168.1.1,192.168.1.1,0.0.0.0,"
    var led = "On,19:00:00Z,05:00:00Z,50"
    val cards = ArrayList<String>()
    private var listVersion = 0

    // wie die echte Box: manche Schlüssel kommen anders geschrieben zurück
    private val keyAlias = mapOf("evb_ConnectorCCID" to "evb_ConnectorCcid",
        "evb_ConnectorCCIDAC" to "evb_ConnectorCcidAC", "evb_APNuser" to "evb_APNUser")
    var ignoreNext = 0  // so viele Anfragen unbeantwortet lassen (Hänger)
    var answerDelayMs = 0L

    override suspend fun connect(onData: (ByteArray) -> Unit, onLost: () -> Unit) {
        delay(delayMs * 20)
        this.onData = onData
        this.onLost = onLost
        connected = true
        authed = false
        acc.clear()
        delay(settleMs)
    }

    fun drop() {
        if (connected) {
            connected = false
            onLost()
        }
    }

    override suspend fun write(chunk: ByteArray) {
        delay(delayMs)
        if (connected && Random.nextDouble() < dropRate) drop()
        if (!connected) throw LinkLost("Verbindung getrennt (Demo)")
        check(chunk.size <= Protocol.CHUNK)
        for (msg in acc.feed(chunk)) {
            received.add(msg)
            if ((msg[0] as Number).toInt() == 2) handle(msg[1].toString(), msg[2].toString(), msg[3] as Map<*, *>)
        }
    }

    override suspend fun close() {
        connected = false
    }

    private fun send(msg: List<Any?>) {
        scope.launch {
            if (answerDelayMs > 0 && (msg[0] as Number).toInt() in 3..4) delay(answerDelayMs)
            txLock.withLock { // wie die echte Box: eine Nachricht nach der anderen
                for (c in Protocol.chunks(Protocol.encode(msg))) {
                    delay(maxOf(1, delayMs / 4))
                    if (!connected) return@launch
                    onData(c)
                }
            }
        }
    }

    private fun call(messageId: String, data: String) =
        send(listOf(2, "box-$messageId", "DataTransfer",
            mapOf("messageId" to messageId, "vendorId" to "EV-BOX", "data" to data)))

    private fun handle(uid: String, action: String, payload: Map<*, *>) {
        fun ok(vararg extra: Pair<String, Any?>) = send(listOf(3, uid, mapOf("status" to "Accepted") + extra))

        val mid = payload["messageId"]
        val data = payload["data"]?.toString() ?: ""
        if (ignoreNext > 0 && mid != "evbBTConnect") {
            ignoreNext--
            return
        }
        if (mid == "evbBTConnect") {
            authed = data == "Android,$code"
            return send(listOf(3, uid, mapOf("status" to if (authed) "Accepted" else "Rejected")))
        }
        if (!authed) return send(listOf(4, uid, "SecurityError", "not authorized", emptyMap<String, Any?>()))
        when {
            action == "GetConfiguration" -> {
                val key = (payload["key"] as List<*>)[0].toString()
                if (key in config) {
                    send(listOf(3, uid, mapOf("configurationKey" to listOf(
                        mapOf("key" to (keyAlias[key] ?: key), "readonly" to false, "value" to config[key])))))
                } else {
                    send(listOf(3, uid, mapOf("unknownKey" to listOf(key))))
                }
            }
            action == "ChangeConfiguration" -> {
                val key = payload["key"].toString()
                val value = payload["value"].toString()
                if (key == "evb_Trigger") {
                    ok()
                    call("evbConnectionInfo", "Wi-Fi,{1,1,0,-47,},{0,0,1,0,3,}")
                } else {
                    config[key] = value
                    if (key == "evb_ServerURL") send(listOf(3, uid, mapOf("status" to "RebootRequired"))) else ok()
                }
            }
            action == "Reset" -> {
                ok()
                scope.launch { delay(delayMs * 30); drop() }
            }
            action == "UpdateFirmware" -> {
                send(listOf(3, uid, emptyMap<String, Any?>()))
                config["evb_BootInfo"] = config.getValue("evb_BootInfo").replace("0420", "0425")
                scope.launch { delay(delayMs * 30); drop() }
            }
            action == "SendLocalList" -> {
                for (entry in payload["localAuthorizationList"] as List<*>) {
                    entry as Map<*, *>
                    val tag = entry["idTag"].toString()
                    cards.remove(tag)
                    if ("idTagInfo" in entry) cards.add(tag)
                }
                listVersion = (payload["listVersion"] as Number).toInt()
                ok()
            }
            mid == "evbWifiStatusGet" -> ok("data" to wifi)
            mid == "evbWifiScan" -> {
                ok()
                call("evbWifiScan", "{DemoNetz,AABBCCDDEEFF,1,6,-46,[WPA2,PSK]},{Gast,001122334455,1,11,-70,Open}")
            }
            mid == "evbWifiSet" -> {
                val f = data.split(",")
                wifi = "7,${f[0]},${f[1]},1,-50,192.168.1.51,255.255.255.0,192.168.1.1,192.168.1.1,0.0.0.0,"
                ok()
            }
            mid == "evbWifiClear" -> {
                wifi = "0,,,0,0,,,,,,"
                ok()
            }
            mid == "evbWhiteListGet" -> ok("data" to "$listVersion,250," + cards.joinToString("") { "{$it,}" })
            mid == "evbLEDsIdleGet" -> ok("data" to led)
            mid == "evbLEDsIdleSet" -> {
                led = data
                ok()
            }
            mid == "evbBTShow" -> ok()
            else -> send(listOf(4, uid, "NotImplemented", Json.encode(payload), emptyMap<String, Any?>()))
        }
    }
}

/** Demo-Geräte für die Suche ohne echte Box. */
fun demoScan(): List<Device> = sortDevices(listOf(
    Device("AA:BB:CC:00:00:01", "", -80, false),
    Device("AA:BB:CC:00:00:02", "Kopfhörer", -60, false),
    Device(DEMO_ADDRESS, "EVB-P12345678 (Demo)", -55, true),
))

const val DEMO_ADDRESS = "DE:MO:00:00:00:01"
