package dev.simbridge.link.checkup

import dev.simbridge.link.FakeSession
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.ProblemReportRequest
import dev.simbridge.protocol.v1.SoundTestRequest
import dev.simbridge.protocol.v1.SoundTestRequest.Action
import dev.simbridge.protocol.v1.SoundTestState
import dev.simbridge.protocol.v1.SoundTestState.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReportDeskTest {
    private class FakePort : ReportPort {
        override var allowed = false
        val waiting = ArrayList<(String?) -> Unit>()
        override fun make(then: (String?) -> Unit) {
            waiting += then
        }
    }

    private val port = FakePort()
    private var there = true
    private val desk = ReportDesk({ port.takeIf { there } }) { it.run() }
    private val ip = FakeSession()

    private fun ask(): Envelope? {
        val before = ip.sent.size
        desk.onRequest(ip.request(5) { problemReportRequest = ProblemReportRequest.getDefaultInstance() })
        return ip.sent.drop(before).singleOrNull()
    }

    @Test
    fun `nothing is made where the user of this phone did not want it`() {
        val answer = checkNotNull(ask()).problemReport
        assertFalse(answer.allowed)
        assertEquals("", answer.text)
        assertTrue(port.waiting.isEmpty())
    }

    @Test
    fun `made once at a time, and not sent when the user changed their mind`() {
        port.allowed = true
        assertEquals(null, ask())
        assertEquals(Code.BUSY, ask()?.error?.code)
        port.waiting.removeAt(0)("text")
        assertEquals("text", ip.sent.last().problemReport.text)
        assertTrue(ip.sent.last().problemReport.allowed)
        ask()
        port.allowed = false
        port.waiting.removeAt(0)("text")
        assertFalse(ip.sent.last().problemReport.allowed)
        assertEquals("", ip.sent.last().problemReport.text)
    }

    @Test
    fun `failures and an old app`() {
        port.allowed = true
        ask()
        port.waiting.removeAt(0)(null)
        assertEquals(Code.INTERNAL, ip.sent.last().error.code)
        ask()
        port.waiting.removeAt(0)("x".repeat(20_000))
        assertEquals(ReportDesk.MOST, ip.sent.last().problemReport.text.length)
        there = false
        assertEquals(Code.UNSUPPORTED, ask()?.error?.code)
    }
}

class SoundTestDeskTest {
    private class FakePort : SoundTestPort {
        val log = ArrayList<String>()
        override fun state(): SoundTestState = SoundTestState.newBuilder().setPhase(SoundTestState.Phase.RUNNING).setLeftS(12).build()
        override fun start() {
            log += "start"
        }

        override fun stop() {
            log += "stop"
        }

        override fun listened(step: Step, silent: Boolean) {
            log += "$step $silent"
        }
    }

    private val port = FakePort()
    private var there = true
    private val desk = SoundTestDesk { port.takeIf { there } }
    private val ip = FakeSession()

    private fun ask(action: Action, step: Step = Step.STEP_UNSPECIFIED, silent: Boolean = false): Envelope {
        desk.onRequest(ip.request(5) { soundTestRequest = SoundTestRequest.newBuilder().setAction(action).setStep(step).setSilent(silent).build() })
        return ip.sent.last().also { assertEquals(5L, it.inReplyTo) }
    }

    @Test
    fun `every answer is the state`() {
        for (action in listOf(Action.GET, Action.START, Action.STOP)) assertEquals(12, ask(action).soundTestState.leftS)
        ask(Action.LISTENED, Step.MUTE, silent = true)
        assertEquals(listOf("start", "stop", "MUTE true"), port.log)
    }

    @Test
    fun `nonsense and an old app`() {
        assertEquals(Code.INVALID_ARGUMENT, ask(Action.ACTION_UNSPECIFIED).error.code)
        assertEquals(Code.INVALID_ARGUMENT, ask(Action.LISTENED, Step.PLAIN).error.code)
        assertTrue(port.log.isEmpty())
        there = false
        assertEquals(Code.UNSUPPORTED, ask(Action.GET).error.code)
    }
}
