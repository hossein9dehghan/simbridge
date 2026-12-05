package dev.simbridge.protocol.crypto

import dev.simbridge.protocol.crypto.RecordException.Reason
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.function.Executable

class RecordTest {
    private val key = ByteArray(32) { it.toByte() }

    private fun sealer(channel: Channel = Channel.CONTROL, start: Long = 0) = RecordSealer(channel, key, start)

    private fun opener(channel: Channel = Channel.CONTROL, start: Long = 0) = RecordOpener(channel, key, start)

    private fun assertRejected(reason: Reason, block: () -> Unit) {
        val e = assertThrows(RecordException::class.java, Executable(block))
        assertEquals(reason, e.reason)
    }

    @Test
    fun `record layout and round trip`() {
        val s = sealer()
        val o = opener()
        for (counter in 0L until 3L) {
            val plaintext = "message $counter".toByteArray()
            val record = s.seal(plaintext)
            assertEquals(Records.OVERHEAD + plaintext.size, record.size)
            assertEquals(0x10.toByte(), record[0])
            assertEquals("%016x".format(counter), record.copyOfRange(1, 9).hex())
            assertArrayEquals(plaintext, o.open(record))
        }
        assertArrayEquals(ByteArray(0), opener(Channel.AUDIO).open(sealer(Channel.AUDIO).seal(ByteArray(0))))
    }

    @Test
    fun `tampering anywhere is rejected`() {
        val record = sealer().seal("attack at dawn".toByteArray())
        assertRejected(Reason.BAD_TYPE) { opener().open(record.flip(0)) }
        assertRejected(Reason.BAD_COUNTER) { opener().open(record.flip(8)) }
        assertRejected(Reason.BAD_TAG) { opener().open(record.flip(9)) }
        assertRejected(Reason.BAD_TAG) { opener().open(record.flip(record.size - 1)) }
        assertRejected(Reason.BAD_TAG) { RecordOpener(Channel.CONTROL, key.flip(0)).open(record) }
        assertRejected(Reason.MALFORMED) { opener().open(record.copyOf(Records.OVERHEAD - 1)) }
    }

    @Test
    fun `replayed counter is rejected`() {
        val s = sealer()
        val o = opener()
        val first = s.seal("one".toByteArray())
        o.open(first)
        assertRejected(Reason.BAD_COUNTER) { o.open(first) }
    }

    @Test
    fun `skipped counter is rejected`() {
        val s = sealer()
        s.seal("lost".toByteArray())
        val second = s.seal("two".toByteArray())
        assertRejected(Reason.BAD_COUNTER) { opener().open(second) }
    }

    @Test
    fun `wrong record type for channel is rejected`() {
        // Correctly encrypted under the control key, but carrying the audio type.
        val audioTyped = sealer(Channel.CONTROL).seal(Channel.AUDIO.recordType, "x".toByteArray())
        assertRejected(Reason.BAD_TYPE) { opener(Channel.CONTROL).open(audioTyped) }
        val controlTyped = sealer(Channel.AUDIO).seal(Channel.CONTROL.recordType, "x".toByteArray())
        assertRejected(Reason.BAD_TYPE) { opener(Channel.AUDIO).open(controlTyped) }
    }

    @Test
    fun `first failure closes the opener`() {
        val s = sealer()
        val o = opener()
        val r0 = s.seal("zero".toByteArray())
        assertRejected(Reason.BAD_TAG) { o.open(r0.flip(20)) }
        assertRejected(Reason.CLOSED) { o.open(r0) }
    }

    @Test
    fun `counter never wraps`() {
        val s = sealer(start = -1L) // 0xffffffffffffffff, the last usable value
        val last = s.seal("last".toByteArray())
        assertEquals("ffffffffffffffff", last.copyOfRange(1, 9).hex())
        assertRejected(Reason.COUNTER_EXHAUSTED) { s.seal("wrapped".toByteArray()) }

        val o = opener(start = -1L)
        assertArrayEquals("last".toByteArray(), o.open(last))
        val wrapped = sealer(start = 0).seal("wrapped".toByteArray())
        assertRejected(Reason.BAD_COUNTER) { o.open(wrapped) }
    }

    @Test
    fun `size limits`() {
        val max = ByteArray(Records.MAX_PLAINTEXT_SIZE)
        val record = sealer().seal(max)
        assertEquals(Records.MAX_SIZE, record.size)
        assertEquals(max.size, opener().open(record).size)
        assertThrows(IllegalArgumentException::class.java) { sealer().seal(ByteArray(Records.MAX_PLAINTEXT_SIZE + 1)) }
        assertRejected(Reason.MALFORMED) { opener().open(record + 0.toByte()) }
    }

    @Test
    fun `directions and channels use separate keys`() {
        val (i, r) = establishedSessions()
        // A record reflected back to its sender fails: i2r and r2i keys differ.
        val up = i.sealer(Channel.CONTROL).seal("ping".toByteArray())
        assertRejected(Reason.BAD_TAG) { i.opener(Channel.CONTROL).open(up) }
        // Each channel counts independently: audio still starts at 0.
        assertArrayEquals("a".toByteArray(), r.opener(Channel.AUDIO).open(i.sealer(Channel.AUDIO).seal("a".toByteArray())))
        // Control type byte and expected counter, but sealed with the i2r audio key.
        val crossChannel = i.sealer(Channel.AUDIO).seal(Channel.CONTROL.recordType, ByteArray(4))
        assertEquals("0000000000000001", crossChannel.copyOfRange(1, 9).hex())
        r.opener(Channel.CONTROL).open(up) // control now expects 1
        assertRejected(Reason.BAD_TAG) { r.opener(Channel.CONTROL).open(crossChannel) }
    }

    private fun establishedSessions(): Pair<Session, Session> {
        val iStatic = SoftwareKeyAgreement.generate()
        val rStatic = SoftwareKeyAgreement.generate()
        val initiator = Initiator(iStatic, rStatic.publicKey, HandshakeMode.RESUME)
        val responder = Responder(rStatic, FakePairing(paired = listOf(iStatic.publicKey)))
        val flight = responder.readClientHello(initiator.clientHello())
        initiator.readServerHello(flight.serverHello)
        val finished = initiator.readServerFinished(flight.serverFinished)
        return finished.session to responder.readClientFinished(finished.clientFinished)
    }
}
