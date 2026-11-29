package elvi.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppTest {
    private suspend fun waitUntil(seconds: Long = 15, cond: () -> Boolean) {
        withTimeout(seconds * 1000) { while (!cond()) delay(10) }
    }

    /** Einthreadig wie die Main-Schleife unter Android. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))

    private fun make(scope: CoroutineScope, box: DemoBox, code: String = "0000000000", store: MemoryStore = MemoryStore()): ElviApp {
        val app = ElviApp(box, "DE:MO:00:00:00:01", code, store, scope, makeTransport = { box })
        app.link.retryDelayMs = 50
        app.link.timeoutMs = 2000
        app.start()
        return app
    }

    @Test fun readsAllValues() = runBlocking {
        val s = scope()
        val box = DemoBox(s, dropRate = 0.0, delayMs = 1, settleMs = 10)
        val app = make(s, box)
        app.refreshAll()
        waitUntil { app.fresh.containsAll(listOf("evb_ServerURL", "wifi", "led", "cards", "conninfo", "evb_APNuser")) }
        assertEquals("ws://everon.io/ocpp/", app.value("evb_ServerURL"))
        assertEquals("320", app.value("evb_MaximumStationCurrent"))
        assertEquals("12345678.CCID V2 Trip EU", app.value("evb_ConnectorCCID")) // trotz abweichender Schreibweise
        assertEquals("online", if (app.link.online) "online" else app.link.state)
        s.cancel()
    }

    @Test fun wrongCodeStopsRetrying() = runBlocking {
        val s = scope()
        val box = DemoBox(s, dropRate = 0.0, delayMs = 1, settleMs = 10)
        val app = make(s, box, code = "9999999999")
        waitUntil { app.link.authFailed }
        assertTrue(app.link.state.contains("Kennung"))
        s.cancel()
    }

    @Test fun writesBackUpAndVerify() = runBlocking {
        val s = scope()
        val store = MemoryStore()
        val box = DemoBox(s, dropRate = 0.0, delayMs = 1, settleMs = 10)
        val app = make(s, box, store = store)
        app.setKey("evb_MaximumStationCurrent", "160")
        app.setKey("evb_ServerURL", "ws://192.168.1.10:8887/")
        assertEquals("160", app.effective("evb_MaximumStationCurrent")) // vorgemerkt, schon sichtbar
        waitUntil { app.link.pendingWrites().isEmpty() && app.link.queue.isEmpty() && app.link.current == null && box.config["evb_ServerURL"] == "ws://192.168.1.10:8887/" }
        assertEquals("160", box.config["evb_MaximumStationCurrent"])
        assertTrue(app.rebootNeeded)
        assertEquals("320", store.backups.first { it.first == "evb_MaximumStationCurrent" }.second)
        s.cancel()
    }

    @Test fun survivesFlakyConnection() = runBlocking {
        val s = scope()
        val box = DemoBox(s, dropRate = 0.03, delayMs = 1, settleMs = 10)
        val app = make(s, box)
        app.setKey("evb_MinimumChargeCurrent", "80")
        app.setLed(true, 100, "18:00:00Z", "04:00:00Z")
        app.card("ABC123", true)
        waitUntil(60) { box.config["evb_MinimumChargeCurrent"] == "80" && box.led == "On,18:00:00Z,04:00:00Z,100" && "ABC123" in box.cards }
        assertTrue(box.config["LocalAuthListEnabled"] == "true")
        s.cancel()
    }

    @Test fun cardsWifiAndReboot() = runBlocking {
        val s = scope()
        val box = DemoBox(s, dropRate = 0.0, delayMs = 1, settleMs = 10)
        val app = make(s, box)
        app.wifiPollMs = 20
        app.card("KARTE1", true)
        app.card("KARTE1", false)
        app.wifiSet("Neu", "112233445566", "pw")
        app.reboot()
        waitUntil { box.wifi.startsWith("7,Neu,") && box.received.any { it.getOrNull(2) == "Reset" } }
        assertTrue(box.cards.isEmpty())
        // nach dem Neustart verbindet sich die App von selbst wieder
        waitUntil { app.link.online && app.link.connects >= 2 }
        s.cancel()
    }

    @Test fun lateAnswersAreStillUsed() = runBlocking {
        val s = scope()
        val box = DemoBox(s, dropRate = 0.0, delayMs = 1, settleMs = 10)
        box.answerDelayMs = 400
        val app = make(s, box)
        app.link.timeoutMs = 150
        app.readKey("evb_ServerURL")
        waitUntil(15) { "evb_ServerURL" in app.fresh }
        assertEquals("ws://everon.io/ocpp/", app.value("evb_ServerURL"))
        s.cancel()
    }
}
