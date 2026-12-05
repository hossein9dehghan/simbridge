package dev.simbridge.protocol.link

import dev.simbridge.protocol.link.PairingSecrets.Ended
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class PairingSecretsTest {
    private val clock = FakeClock()
    private val secrets = PairingSecrets(clock, wallClockMs = { 1_800_000_000_999 })

    @Test
    fun `closed until opened, random, 16 bytes, expiry in the QR`() {
        assertNull(secrets.attempt())
        assertEquals(Ended.NEVER_OPENED, secrets.endedBecause())
        val a = secrets.open()
        assertEquals(16, a.secret.size)
        assertEquals(1_800_000_300, a.expiresAtUnixSeconds)
        assertArrayEquals(a.secret, secrets.attempt()!!.secret)
        assertNull(secrets.endedBecause())
        assertFalse(a.secret.contentEquals(secrets.open().secret))
    }

    @Test
    fun `expires after exactly five minutes`() {
        secrets.open()
        val attempt = secrets.attempt()!!
        clock.ms += 299_999
        assertNotNull(secrets.attempt())
        clock.ms += 1
        assertNull(secrets.attempt())
        assertEquals(Ended.EXPIRED, secrets.endedBecause())
        assertFalse(secrets.consume(attempt.id), "a handshake that began in time may not finish after expiry")
    }

    @Test
    fun `single use`() {
        secrets.open()
        val a = secrets.attempt()!!
        val b = secrets.attempt()!!
        assertTrue(secrets.consume(a.id))
        assertFalse(secrets.consume(b.id))
        assertNull(secrets.attempt())
        assertEquals(Ended.USED, secrets.endedBecause())
    }

    @Test
    fun `five failures burn it, four do not`() {
        secrets.open()
        val a = secrets.attempt()!!
        repeat(4) { secrets.recordFailure(a.id) }
        assertNotNull(secrets.attempt())
        secrets.recordFailure(a.id)
        assertNull(secrets.attempt())
        assertEquals(Ended.TOO_MANY_FAILURES, secrets.endedBecause())
        assertFalse(secrets.consume(a.id))
    }

    @Test
    fun `outcomes of an old secret do not touch a new one`() {
        secrets.open()
        val old = secrets.attempt()!!
        repeat(4) { secrets.recordFailure(old.id) }
        secrets.open()
        repeat(10) { secrets.recordFailure(old.id) }
        assertFalse(secrets.consume(old.id))
        val fresh = secrets.attempt()!!
        repeat(4) { secrets.recordFailure(fresh.id) }
        assertTrue(secrets.consume(fresh.id), "the failure counter restarts with each secret")
    }

    @Test
    fun `close discards`() {
        secrets.open()
        val a = secrets.attempt()!!
        secrets.close()
        assertNull(secrets.attempt())
        assertFalse(secrets.consume(a.id))
        assertEquals(Ended.CLOSED, secrets.endedBecause())
    }
}
