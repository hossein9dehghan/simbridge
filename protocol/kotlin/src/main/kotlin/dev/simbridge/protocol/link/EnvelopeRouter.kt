package dev.simbridge.protocol.link

import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError

/** Routes requests to handlers by payload kind and answers everything else with an Error. */
class EnvelopeRouter(private val handlers: Map<Envelope.PayloadCase, (LinkRequest) -> Unit>) {
    fun route(request: LinkRequest) {
        val handler = handlers[request.envelope.payloadCase]
        if (handler == null) {
            request.error(ProtoError.Code.UNSUPPORTED)
            return
        }
        try {
            handler(request)
        } catch (_: Exception) {
            // The exception may quote user data; the peer and the log get only the fact.
            request.error(ProtoError.Code.INTERNAL)
        }
    }
}
