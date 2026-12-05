package dev.simbridge.link.checkup

import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.harness.FakeCheckup
import dev.simbridge.protocol.v1.CheckupItem.Check
import dev.simbridge.protocol.v1.CheckupItem.Reason
import dev.simbridge.protocol.v1.CheckupItem.Severity
import dev.simbridge.protocol.v1.CheckupReport
import dev.simbridge.protocol.v1.CheckupRequest
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckupDeskTest {
    private val time = FakeTime()
    private val phone = FakeCheckup()
    private var there = true
    private val desk = CheckupDesk({ phone.takeIf { there } }, { time.now }, time::later)
    private val ip = FakeSession()

    init {
        desk.onActiveChanged(ip.peerStaticKey, ip)
    }

    private fun ask(s: FakeSession = ip): Envelope {
        desk.onRequest(s.request(5) { checkupRequest = CheckupRequest.getDefaultInstance() })
        return s.sent.last().also { assertEquals(5L, it.inReplyTo) }
    }

    private fun FakeSession.pushed(): List<CheckupReport> = sent.filter { it.hasCheckupReport() && it.inReplyTo == 0L }.map { it.checkupReport }

    private fun days(n: Int) {
        phone.set(Check.HELPER_KEY, Severity.WARNING, Reason.EXPIRES_SOON, n)
        desk.onChanged()
    }

    @Test
    fun `the whole report, with everything that is fine`() {
        val report = ask().checkupReport
        assertEquals(Check.values().size - 2, report.itemsCount)
        assertEquals(37, report.androidSdk)
    }

    @Test
    fun `a change is told at most every two seconds, and the last one always`() {
        ask()
        time.advance(10_000)
        for (n in 1..20) {
            days(n)
            time.advance(500)
        }
        time.advance(5_000)
        assertTrue("${ip.pushed().size}", ip.pushed().size in 4..7)
        assertEquals(20, ip.pushed().last().itemsList.single { it.check == Check.HELPER_KEY }.value)
        desk.onChanged()
        time.advance(5_000)
        assertEquals("no news is not told", ip.pushed().distinct(), ip.pushed())
        assertEquals(0, time.waiting)
    }

    @Test
    fun `what waits is not sent to a session that is not the active one any more`() {
        ask()
        days(3) // within the two seconds
        desk.onActiveChanged(ip.peerStaticKey, FakeSession(key = ip.peerStaticKey))
        time.advance(5_000)
        assertEquals(emptyList<CheckupReport>(), ip.pushed())
    }

    @Test
    fun `nobody asked - nothing is looked at`() {
        days(6)
        assertEquals(0, phone.asked)
        assertEquals(emptyList<Envelope>(), ip.sent)
        ask()
        desk.onClosed(ip)
        val looked = phone.asked
        days(7)
        assertEquals(looked, phone.asked)
        assertEquals(emptyList<CheckupReport>(), ip.pushed())
    }

    @Test
    fun `a phone without it`() {
        there = false
        assertEquals(Code.UNSUPPORTED, ask().error.code)
    }
}
