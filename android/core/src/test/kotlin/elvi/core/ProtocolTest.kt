package elvi.core

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ProtocolTest {
    private val real = """41[3,"1700000000000",{"status":"Accepted"}]""".toByteArray()
    private val msg = listOf(3L, "1700000000000", mapOf("status" to "Accepted"))

    @Test fun realFrame() {
        assertContentEquals(real, Protocol.encode(msg))
        assertEquals(listOf(msg), Protocol.Accumulator().feed(real))
    }

    @Test fun splitAndJoined() {
        val acc = Protocol.Accumulator()
        val out = ArrayList<List<Any?>>()
        for (c in Protocol.chunks(real + real + real, 7)) out.addAll(acc.feed(c))
        assertEquals(3, out.size)
    }

    @Test fun recoversAfterGarbage() {
        assertEquals(1, Protocol.Accumulator().feed("""tus":"x"}]""".toByteArray() + real).size)
    }

    @Test fun lengthCountsBytes() {
        val m = listOf(2, "1", "DataTransfer", mapOf("data" to "Küche"))
        val enc = Protocol.encode(m)
        val out = Protocol.Accumulator().feed(enc)
        assertEquals(1, out.size)
        assertEquals("Küche", (out[0][3] as Map<*, *>)["data"])
    }

    @Test fun chunksNeverExceedLimit() {
        assertTrue(Protocol.chunks(Protocol.encode(msg) + real).all { it.size <= Protocol.CHUNK })
    }

    @Test fun parsers() {
        val w = Protocol.parseWifiStatus("7,Heimnetz,AABBCCDDEEFF,1,-46,192.168.1.50,255.255.255.0,192.168.1.1,192.168.1.1,0.0.0.0,FE80::1")
        assertEquals(listOf("verbunden", "Heimnetz", "-46", "192.168.1.50"), listOf(w.state, w.ssid, w.rssi.toString(), w.ip))
        val c = Protocol.parseConnectionInfo("none,{1,1,0,-47,},{0,0,1,0,3,}")
        assertEquals(listOf("none", -47, false), listOf(c.active, c.wifiRssi, c.sim))
        val wl = Protocol.parseWhitelist("0,250,")
        assertEquals(listOf(0, 250, 0), listOf(wl.version, wl.max, wl.cards.size))
        assertEquals("FW", Protocol.parseBootInfo("EV-BOX,G4,1,FW,,").firmware)
        val nets = Protocol.parseWifiScan("{A,01,1,1,-80,[WPA2,PSK]},{B,02,1,1,-40,Open}")
        assertEquals(listOf("B" to true, "A" to false), nets.map { it.ssid to it.open })
        val led = Protocol.parseLed("On,19:00:00Z,05:00:00Z,50")
        assertEquals(listOf(true, "19:00:00Z", 50), listOf(led.on, led.start, led.level))
        assertEquals("19:00:00Z" to "05:00:00Z", Protocol.parseLedWindow("19:00-05:00"))
        assertFailsWith<IllegalArgumentException> { Protocol.parseLedWindow("25:00-05:00") }
    }

    @Test fun currentLimits() {
        assertEquals("160", Protocol.currentToValue("16", "60"))
        assertEquals("65", Protocol.currentToValue("6,5", "320", isMax = false))
        for (bad in listOf("5", "33", "abc", "nan")) assertFailsWith<IllegalArgumentException>(bad) { Protocol.currentToValue(bad) }
        assertFailsWith<IllegalArgumentException> { Protocol.currentToValue("8", "100") }
        assertFailsWith<IllegalArgumentException> { Protocol.currentToValue("20", "160", isMax = false) }
        assertEquals("16 A", Protocol.formatCurrent("160"))
        assertEquals("6.5 A", Protocol.formatCurrent("65"))
    }

    @Test fun formats() {
        assertEquals("0.Unknown,12345678.STR", Protocol.setPhase("0.Unknown, 12345678.RST", "STR"))
        assertEquals("RST", Protocol.connectorPhase("0.Unknown,12345678.RST"))
        assertEquals("12345678.1", Protocol.setKwh("12345678.0", true))
        assertEquals("0,12345678", Protocol.setKwh("1,12345678", false))
        assertTrue(Protocol.kwhPresent("12345678.1"))
        assertFalse(Protocol.kwhPresent("0,1"))
        assertEquals("ws://host:8887/", Protocol.normalizeUrl("ws://host:8887"))
        assertFailsWith<IllegalArgumentException> { Protocol.normalizeUrl("http://host") }
        assertEquals("n,AA,{WPA/WPA2 PSK,,pw,,,},,", Protocol.wifiSetPayload("n", "AA", "pw"))
        assertEquals("n,AA,{Open,,,,,},,", Protocol.wifiSetPayload("n", "AA", ""))
        assertFailsWith<IllegalArgumentException> { Protocol.wifiSetPayload("n", "AA", "a,b") }
        assertEquals("On,00:00:00Z,23:59:59Z,30", Protocol.ledPayload(true, 30))
        assertFailsWith<IllegalArgumentException> { Protocol.ledPayload(true, 40) }
    }

    @Test fun json() {
        val v = Json.parse("""{"a":[1,2.5,"x\nü",true,null],"b":{}}""")
        assertEquals("""{"a":[1,2.5,"x\n${'ü'}",true,null],"b":{}}""", Json.encode(v))
        assertFailsWith<IllegalArgumentException> { Json.parse("[1,") }
    }

    @Test fun journalHidesSecrets() {
        val lines = ArrayList<String>()
        val j = Journal { lines.add(it) }
        j.write("gesendet", listOf(2, "1", "DataTransfer", mapOf("messageId" to "evbBTConnect", "data" to "Android,1234567890")))
        j.write("gesendet", listOf(2, "2", "DataTransfer", mapOf("messageId" to "evbWifiSet", "data" to "n,AA,{WPA/WPA2 PSK,,geheim,,,},,")))
        j.write("ereignis", "Kennung 1234567890 und ftp://u:pw@host")
        assertTrue(lines.none { "1234567890" in it || "geheim" in it || ":pw@" in it }, lines.toString())
    }
}
