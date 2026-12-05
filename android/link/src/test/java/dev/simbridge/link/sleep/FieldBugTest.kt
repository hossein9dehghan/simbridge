package dev.simbridge.link.sleep

import dev.simbridge.link.FakeSender
import dev.simbridge.link.FakeStore
import dev.simbridge.link.LinkHub
import dev.simbridge.link.MapWatermarks
import dev.simbridge.link.call.CallCenter
import dev.simbridge.link.device.DeviceStatusSource
import dev.simbridge.link.device.SimSource
import dev.simbridge.link.harness.FakePhone
import dev.simbridge.link.sms
import dev.simbridge.link.sms.IncomingSms
import dev.simbridge.link.sms.OutgoingSms
import dev.simbridge.link.store.PairedKeyFile
import dev.simbridge.link.store.peerTag
import dev.simbridge.link.tempDir
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.GattLink
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkServer
import dev.simbridge.protocol.link.LinkTimer
import dev.simbridge.protocol.link.PairingSecrets
import dev.simbridge.protocol.v1.DeviceStatus
import dev.simbridge.protocol.v1.SimList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The field bug of 2026-11-23: the phone slept, the radio link stayed up, the session was closed on wake and the iPhone
 * was neither told nor disconnected. Uses only what the code of that day had, and a stack whose cancelConnection does nothing.
 */
class FieldBugTest {
    private val cpu = SimCpu()
    private val hubExecutor = cpu.executor()
    private val clock = LinkClock { cpu.elapsed }
    private val rKey = SoftwareKeyAgreement.generate()
    private val key = SoftwareKeyAgreement.generate()
    private val dir = tempDir()
    private val paired = PairedKeyFile(File(dir, "paired")).apply { add(key.publicKey) }
    private val store = FakeStore()
    private val hub = LinkHub(
        hubExecutor, store, IncomingSms(store, MapWatermarks().apply { map[peerTag(key.publicKey)] = 0 }), OutgoingSms(FakeSender(), File(dir, "outgoing")),
        object : SimSource { override fun current(): SimList = SimList.getDefaultInstance() },
        object : DeviceStatusSource { override fun current(): DeviceStatus = DeviceStatus.getDefaultInstance() },
        CallCenter(FakePhone({ _, _ -> }, {}), clock, { 0 }, { _, _ -> }),
    )
    private val server = LinkServer(rKey, paired, PairingSecrets(clock), clock, hub, eventExecutor = hubExecutor)
    private val timer = LinkTimer(server, cpu.executor())
    private var cancelled = 0

    private fun connect(): SimIphone {
        lateinit var link: GattLink
        lateinit var iphone: SimIphone
        link = checkNotNull(
            GattLink.open(
                server,
                notify = { value ->
                    cpu.outside(30) {
                        iphone.onNotification(value)
                        cpu.wakeUp { link.onNotificationSent(true) }
                    }
                    true
                },
                disconnect = { cancelled++ }, // the link stays up
            ),
        )
        iphone = SimIphone(key, rKey.publicKey) { value ->
            cpu.outside(30) {
                var ok = false
                cpu.wakeUp { ok = link.onWrite(value) }
                iphone.onWritten(ok)
            }
        }
        link.onMtu(185)
        link.onNotificationsEnabled(true)
        iphone.hello()
        return iphone
    }

    /** Ten minutes of sleep, of which the phone wakes for a moment every [everyMs], as phones do; then an SMS. */
    private fun smsAfterSleep(everyMs: Long, forMs: Long) {
        cpu.screenOn(3_000)
        val iphone = connect()
        cpu.pass(2_000)
        assertTrue("connected", iphone.open)
        val end = cpu.elapsed + 600_000
        while (cpu.elapsed < end) {
            cpu.pass(everyMs)
            cpu.screenOn(forMs)
        }
        cpu.pass(30_000) // asleep again
        store.rows += sms(1)
        cpu.screenOn(10_000) // the broadcast wakes the phone
        hub.onSmsBroadcast {}
        cpu.pass(10_000)
        assertEquals(listOf(1L), iphone.sms)
        assertEquals("the iPhone was not disturbed", 0, cancelled)
        timer.close()
    }

    /** Failed until 2026-11-23: the timer, held up by sleep, found the session silent for minutes and closed it. */
    @Test
    fun `an SMS reaches a silent iPhone after ten minutes with short wake-ups`() = smsAfterSleep(60_000, 2_000)

    /** Never failed: the timer had no chance to run before the SMS. */
    @Test
    fun `an SMS reaches a silent iPhone after ten minutes without any`() = smsAfterSleep(600_000, 1)
}
