package dev.simbridge.protocol.crypto

import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.envelope
import dev.simbridge.protocol.v1.sendSms
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

/** A protobuf Envelope built with the generated kotlin-lite DSL survives a control record round trip. */
class EnvelopeRecordTest {
    @Test
    fun `envelope round trip through a control record`() {
        val iStatic = SoftwareKeyAgreement.generate()
        val rStatic = SoftwareKeyAgreement.generate()
        val initiator = Initiator(iStatic, rStatic.publicKey, HandshakeMode.RESUME)
        val responder = Responder(rStatic, FakePairing(paired = listOf(iStatic.publicKey)))
        val flight = responder.readClientHello(initiator.clientHello())
        initiator.readServerHello(flight.serverHello)
        val finished = initiator.readServerFinished(flight.serverFinished)
        val rSession = responder.readClientFinished(finished.clientFinished)

        val sent = envelope {
            requestId = 42L
            sendSms = sendSms {
                address = "+15551234567"
                body = "سلام, hello"
                subscriptionId = 3
                clientMessageId = "c-1"
            }
        }
        val record = finished.session.sealer(Channel.CONTROL).seal(sent.toByteArray())
        assertEquals(Channel.CONTROL.recordType, record[0])

        val received = Envelope.parseFrom(rSession.opener(Channel.CONTROL).open(record))
        assertEquals(sent, received)
        assertEquals(Envelope.PayloadCase.SEND_SMS, received.payloadCase)
        assertEquals(42L, received.requestId)
        assertEquals("سلام, hello", received.sendSms.body)
        assertEquals(3, received.sendSms.subscriptionId)
    }
}
