package dev.simbridge.link.ask

import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.v1.Envelope

/** Answers some kinds of request (`device.md` and others). Used from the hub's thread only. */
internal interface RequestDesk {
    val kind: Envelope.PayloadCase
    val kinds: Set<Envelope.PayloadCase> get() = setOf(kind)

    fun onRequest(request: LinkRequest)
    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?)
    fun onClosed(session: ControlSession)
    /** The answer to something this desk sent. False: not its own. */
    fun onResponse(session: ControlSession, envelope: Envelope): Boolean = false
    fun onPaired(peerStaticKey: ByteArray) = Unit
    fun onUnpaired(peerStaticKey: ByteArray) = Unit

    /** A call rings, is dialled or goes on. */
    fun onCalls(live: Boolean) = Unit
}
