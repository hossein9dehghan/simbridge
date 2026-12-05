package dev.simbridge.server

import dev.simbridge.adb.AdbEndpoint
import dev.simbridge.server.FakeRenewWorld.Companion.KEY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import kotlin.concurrent.thread

class RenewTest {
    // --- The helper ---

    private val phone = FakeRenewWorld()
    private val engine = RenewEngine(phone, { _, action -> phone.queued += action }, { phone.now }, { phone.wall })
    private fun refused(why: String, key: String = KEY) = assertEquals(why, assertThrows(IOException::class.java) { engine.open(key) }.message)

    @Test fun opensForAKeyThatAndroidKnowsAndClosesAgain() {
        val ticket = engine.open(KEY)
        assertEquals(ticket.name to ticket.password, phone.ticket)
        assertTrue(ticket.name.startsWith("simbridge-") && ticket.password.length == 24)
        assertFalse(ticket.password in ticket.toString())
        engine.close(paired = true)
        engine.close(paired = true)
        assertEquals(listOf("open", "close"), phone.log)
    }

    @Test fun everyTicketIsANewOne() {
        val seen = HashSet<String>()
        repeat(20) {
            val e = RenewEngine(phone, { _, _ -> }, { phone.now })
            seen += e.open(KEY).run { name + password }
        }
        assertEquals(20, seen.size)
    }

    @Test fun neverForAKeyThatIsGone() {
        phone.known = setOf("QAAAA" + "c".repeat(690))
        refused(RenewEngine.UNKNOWN)
        phone.known = emptySet()
        refused(RenewEngine.UNKNOWN)
        phone.known = null
        refused(RenewEngine.UNREADABLE)
        for (bad in listOf("", "x", "QAAAA; rm", "a".repeat(199), "a".repeat(1_600))) refused(RenewEngine.UNKNOWN, bad)
        assertTrue(phone.log.isEmpty())
    }

    /** The test phone with Android 17: the keys are listed, the ages are not text. The app's own date has decided that it is time. */
    @Test fun aListedKeyWithoutAnAgeIsRenewedByTheAppsOwnDate() {
        val binary = "debugging_manager={\n user_keys=$KEY SimBridge@X\n keystore=ABX\u0000\u0001\uFFFD\u0002lastConnection\uFFFD\uFFFD\n}"
        assertEquals(mapOf(KEY to null), AdbDump.known(binary))
        engine.open(KEY)
        assertEquals(listOf("open"), phone.log)
    }

    @Test fun ourOwnDateNeverStandsForAKeyThatIsNotListed() {
        phone.ages = mapOf(KEY to phone.wall - 5 * RenewEngine.DAY_MS)
        phone.known = setOf("QAAAA" + "c".repeat(690))
        refused(RenewEngine.UNKNOWN)
        assertTrue(phone.log.isEmpty())
        assertNull(AdbDump.known("Can't find service: adb"))
    }

    @Test fun whereAndroidTellsTheAgeItCounts() {
        phone.ages = mapOf(KEY to phone.wall - RenewEngine.YOUNG_MS + 1)
        refused(RenewEngine.TOO_SOON)
        for (age in listOf(phone.wall - RenewEngine.YOUNG_MS, phone.wall + 1)) { // old enough; a clock that was set back
            phone.ages = mapOf(KEY to age)
            RenewEngine(phone, { _, _ -> }, { phone.now }, { phone.wall }).open(KEY)
        }
        phone.ages = mapOf("QAAAA" + "c".repeat(690) to phone.wall) // of somebody else
        engine.open(KEY)
        assertEquals(3, phone.log.count { it == "open" })
    }

    @Test fun neverSwitchesAnythingOnNorDisturbsAnybody() {
        phone.wireless = false
        refused(RenewEngine.OFF)
        phone.wireless = true
        phone.screen = true
        refused(RenewEngine.IN_USE)
        assertTrue(phone.log.isEmpty())
    }

    @Test fun onceADayAndThreeTriesAtMost() {
        engine.open(KEY)
        refused(RenewEngine.TOO_SOON)
        engine.close(paired = true)
        refused(RenewEngine.TOO_SOON)
        phone.now += RenewEngine.PERIOD_MS
        repeat(2) {
            engine.open(KEY)
            engine.close(paired = false)
        }
        refused(RenewEngine.TOO_SOON)
        phone.now += RenewEngine.DAY_MS
        engine.open(KEY)
    }

    @Test fun itClosesByItselfAndWhenTheAppIsGone() {
        engine.open(KEY)
        phone.queued.single()()
        assertEquals("close", phone.log.last())
        engine.close(paired = true)
        phone.now += 1
        engine.open(KEY)
        phone.queued[0]() // the timer of the first one
        assertEquals("the second stays open", "open", phone.log.last())
        engine.stop()
        assertEquals("close", phone.log.last())
        phone.queued[1]()
        assertEquals(4, phone.log.size)
    }

    @Test fun whatAndroidDoesNotOpenIsClosed() {
        phone.refuses = true
        refused(RenewEngine.REFUSED)
        assertEquals(listOf("open", "close"), phone.log)
    }

    @Test fun throughTheSession() {
        val token = Handshake.randomBytes(32)
        val actions = FakeActions()
        val (a, b) = MemoryLink.pair(300)
        val server = thread(isDaemon = true) { ServerSession(token, actions).run(FrameIo(b)) }
        val client = ClientSession.open(FrameIo(a), token)
        assertTrue(client.canRenew)
        val ticket = client.renewOpen(KEY)
        assertEquals(ticket.name to ticket.password, actions.renewWorld.ticket)
        client.renewClose(true)
        val again = assertThrows(RemoteError::class.java) { client.renewOpen(KEY) }
        assertTrue(RenewEngine.TOO_SOON in again.message!!)
        client.ping()
        actions.renewWorld.now += RenewEngine.DAY_MS
        client.renewOpen(KEY)
        client.close()
        server.join(5_000)
        assertEquals("the end of the session closes it", "close", actions.renewWorld.log.last())
    }

    @Test fun anOlderHelperIsNotAsked() {
        val s = ServerSession(ByteArray(32), FakeActions())
        val h = Frame(MsgType.HELLO, 0, Handshake.helloPayload(1, 4, ByteArray(32)))
        val ok = s.onFrame(h)
        s.onFrame(Frame(MsgType.PROOF, 0, Handshake.appProof(ByteArray(32), h.payload, 4, ok.payload.copyOfRange(1, 33))))
        assertEquals(ErrorCode.BAD_FRAME, RemoteError.of(s.onFrame(Frame(MsgType.RENEW_CLOSE, 1, byteArrayOf(0)))).code)
    }

    @Test fun whatDumpsysPrints() {
        val other = "QAAAA" + "z".repeat(690) + "=="
        val text = "ADB MANAGER STATE (dumpsys adb):\n{\n  debugging_manager={\n    connected_to_adb=true\n    user_keys=$KEY SimBridge@X\n$other me@mac\n    keystore=<adbKey key=\"$KEY SimBridge@X\" lastConnection=\"1795400000000\" /><adbKey lastConnection=\"1795400000001\" key=\"$other me@mac\" />\n  }\n}"
        assertEquals(setOf(KEY, other), AdbDump.keys(text))
        assertEquals(1_795_400_000_000, AdbDump.lastMs(text, KEY))
        assertEquals(1_795_400_000_001, AdbDump.lastMs(text, other))
        assertNull(AdbDump.lastMs("user_keys=$KEY SimBridge@X", KEY))
        assertNull("not what we know", AdbDump.keys("Can't find service: adb"))
        assertEquals(emptySet<String>(), AdbDump.keys("debugging_manager={ connected_to_adb=false }"))
        assertFalse(KEY.take(20) in AdbDump.short(KEY))
    }

    // --- The app ---

    private class World : KeyRenewal.World {
        override var on = true
        override var lastTryMs = 0L
        override var wallMs = 100 * KeyRenewal.DAY_MS
        override var ready = true
        override var inCall = false
        override var pairedAtMs = wallMs - 4 * KeyRenewal.DAY_MS
        override var expires: Boolean? = true
        override var wirelessOn = true
        override var screenOn = false
        override var pairing = false
        var phones: Boolean? = true
        var dialog = false
        var ticket: RenewTicket? = RenewTicket("simbridge-x", "secret")
        var why: String? = null
        var found: AdbEndpoint? = AdbEndpoint(InetAddress.getLoopbackAddress(), 4_000)
        var pairs = true
        var closes = true
        val log = ArrayList<String>()
        val due = ArrayList<Pair<Long, () -> Unit>>()
        var atScreenOff: (() -> Unit)? = null

        /** Held back answers, by what was asked. */
        val hold = HashSet<String>()
        val held = HashMap<String, () -> Unit>()
        private fun answer(what: String, action: () -> Unit) {
            if (what in hold) held[what] = action else action()
        }

        override fun afterScreenOff(action: () -> Unit) {
            atScreenOff = action
        }
        override fun phonesPaired(then: (Boolean?) -> Unit) = answer("phones") { then(phones) }
        override fun dialogOpen(then: (Boolean) -> Unit) = answer("dialog") { then(dialog) }
        override fun open(then: (RenewTicket?, String?) -> Unit) {
            log += "open"
            answer("open") { then(ticket, why) }
        }
        override fun find(name: String, then: (AdbEndpoint?) -> Unit) = answer("find") { then(found) }
        override fun pair(endpoint: AdbEndpoint, password: String, then: (Boolean) -> Unit) {
            log += "pair"
            answer("pair") { then(pairs) }
        }
        override fun close(paired: Boolean, then: (Boolean) -> Unit) {
            log += "close $paired"
            then(closes)
        }
        var overs = 0
        override fun over() {
            overs++
        }
        override fun renewed() {
            log += "renewed"
            pairedAtMs = wallMs
        }
        override fun failed() {
            log += "failed"
        }
        override fun later(delayMs: Long, action: () -> Unit) {
            due += delayMs to action
        }

        fun run(ms: Long) = due.filter { it.first == ms }.also { due.removeAll(it) }.forEach { it.second() }
    }

    private val w = World()
    private val renewal = KeyRenewal(w)

    @Test fun renewsOnceAndThenNotForDays() {
        renewal.look()
        assertEquals("Android's side must come to its end", listOf("open", "pair"), w.log)
        w.run(KeyRenewal.SETTLE_MS)
        assertEquals(listOf("open", "pair", "close true", "renewed"), w.log)
        w.run(KeyRenewal.LIMIT_MS)
        repeat(60) {
            w.wallMs += KeyRenewal.DAY_MS / 24
            renewal.look()
        }
        assertEquals(4, w.log.size)
        w.wallMs += KeyRenewal.DAY_MS
        renewal.look()
        assertEquals("the fourth day", "pair", w.log.last())
    }

    @Test fun whenItDoesNothing() {
        val reasons = listOf<(World) -> Unit>(
            { it.on = false }, { it.ready = false }, { it.expires = false }, { it.wirelessOn = false }, { it.inCall = true }, { it.pairing = true }, { it.dialog = true },
            { it.pairedAtMs = it.wallMs - 2 * KeyRenewal.DAY_MS }, { it.lastTryMs = it.wallMs - KeyRenewal.DAY_MS + 1 }, { it.phones = null },
        )
        for ((n, reason) in reasons.withIndex()) {
            val world = World().also(reason)
            KeyRenewal(world).look()
            assertTrue("$n", world.log.isEmpty())
            assertEquals("$n: nothing stays registered", if (world.dialog || world.phones == null) 1 else 0, world.overs)
        }
        for (more in listOf<(World) -> Unit>({ it.pairedAtMs = 0 }, { it.expires = null }, { it.lastTryMs = it.wallMs + 5 })) {
            val world = World().also(more)
            KeyRenewal(world).look()
            assertEquals("unknown, or a clock that was set back, is not a reason", "open", world.log.first())
        }
    }

    @Test fun onlyWithTheScreenOff() {
        w.screenOn = true
        renewal.look()
        renewal.look()
        assertTrue(w.log.isEmpty())
        val later = w.atScreenOff!!
        later() // on again already
        assertTrue(w.log.isEmpty())
        w.screenOn = false
        renewal.look()
        assertEquals("open", w.log.first())
    }

    @Test fun whoTakesThePhoneIsNotInTheWayOfAPairing() {
        for (moment in listOf("phones", "dialog", "open", "find", "pair")) {
            val world = World().apply { hold += moment }
            val r = KeyRenewal(world)
            r.look()
            r.interrupt()
            world.held.getValue(moment)()
            world.due.toList().forEach { it.second() }
            assertFalse(moment, "renewed" in world.log || "failed" in world.log)
            assertEquals(moment, world.log.count { it == "open" }, world.log.count { it.startsWith("close") })
            assertFalse(moment, "close true" in world.log)
            if (moment in setOf("find", "pair")) assertEquals("tried again", 0L, world.lastTryMs)
        }
        renewal.look()
        renewal.interrupt() // while Android's side settles
        w.run(KeyRenewal.SETTLE_MS)
        assertEquals(listOf("open", "pair", "close false"), w.log)
    }

    @Test fun whatTheUserTookAwayIsNotBroughtBack() {
        w.ticket = null
        w.why = RenewEngine.UNKNOWN
        renewal.look()
        assertFalse("switched off", w.on)
        assertEquals("the warnings go on", "failed", w.log.last())
        val alone = World().apply { phones = false }
        KeyRenewal(alone).look()
        assertFalse(alone.on)
        assertTrue(alone.log.isEmpty())
    }

    @Test fun failuresAreToldOnceADay() {
        val bad = listOf<(World) -> Unit>({ it.found = null }, { it.pairs = false }, { it.closes = false }, { it.ticket = null; it.why = RenewEngine.UNREADABLE }, { it.ticket = null })
        for ((n, make) in bad.withIndex()) {
            val world = World().also(make)
            val r = KeyRenewal(world)
            r.look()
            world.due.toList().forEach { it.second() }
            assertEquals("$n", 1, world.log.count { it == "failed" })
            assertFalse("renewed" in world.log)
            r.look()
            assertEquals("$n: not again today", 1, world.log.count { it == "open" })
            assertTrue(world.on)
            world.wallMs += KeyRenewal.DAY_MS
            r.look()
            assertEquals("$n: but tomorrow", 2, world.log.count { it == "open" })
        }
        for (why in listOf(RenewEngine.IN_USE, RenewEngine.OFF, RenewEngine.TOO_SOON)) {
            val world = World().apply { ticket = null; this.why = why }
            KeyRenewal(world).look()
            assertFalse(why, "failed" in world.log)
        }
    }

    @Test fun aTryThatHangsEnds() {
        w.hold += "pair"
        renewal.look()
        w.run(KeyRenewal.LIMIT_MS)
        assertEquals(listOf("open", "pair", "close false", "failed"), w.log)
        w.held.getValue("pair")()
        w.run(KeyRenewal.SETTLE_MS)
        assertEquals(4, w.log.size)
    }
}
