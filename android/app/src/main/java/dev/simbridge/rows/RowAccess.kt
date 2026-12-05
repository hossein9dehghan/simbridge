package dev.simbridge.rows

import dev.simbridge.link.rows.RowsPort
import dev.simbridge.protocol.v1.PhoneAccess

/**
 * Whether an iPhone may mark messages read and delete messages and calls here (`rows.md`): the user's two switches, and Android's word for each. For
 * messages the shell server lets this app write; it is asked when the switch changes and when it comes. Android is behind [world].
 */
internal class RowAccess(private val world: World) : RowsPort {
    /** Nothing here may wait, or call back before it returns. */
    interface World {
        /** The user's switches. Kept. */
        var messagesWanted: Boolean
        var callsWanted: Boolean

        /** It was the server that allowed it for us, and not somebody else. Kept. */
        var given: Boolean

        /** A server that can do it is connected. */
        val helper: Boolean

        /** Android lets this app write messages now. */
        val mayWrite: Boolean
        val mayWriteCalls: Boolean

        /** [then] gets whether it is allowed now; null: no answer, or refused. */
        fun allow(on: Boolean, then: (Boolean?) -> Unit)
        fun changed()
    }

    private var asking = false
    private var connected = false

    override val messages: PhoneAccess.State get() = state(world.messagesWanted, world.mayWrite)
    override val calls: PhoneAccess.State get() = state(world.callsWanted, world.mayWriteCalls)

    private fun state(wanted: Boolean, allowed: Boolean) =
        if (!wanted) PhoneAccess.State.OFF else if (allowed) PhoneAccess.State.ON else PhoneAccess.State.NOT_YET

    /** The user of this phone. Counts at once, also before the server heard of it. */
    @Synchronized
    fun allowMessages(on: Boolean) {
        world.messagesWanted = on
        look()
        world.changed()
    }

    @Synchronized
    fun allowCalls(on: Boolean) {
        world.callsWanted = on
        world.changed()
    }

    /** The server came or went, or a permission changed. */
    @Synchronized
    fun onHint() {
        val now = world.helper
        val came = now && !connected
        connected = now
        if (came) look()
        world.changed()
    }

    private fun look() {
        val wanted = world.messagesWanted
        if (asking || !world.helper) return
        if (wanted == world.mayWrite || (!wanted && !world.given)) return
        asking = true
        if (wanted) world.given = true // before: it must be taken back even if this process ends now
        world.allow(wanted) { allowed ->
            synchronized(this) {
                asking = false
                if (!wanted && allowed == false) world.given = false
                // Switched meanwhile.
                if (world.messagesWanted != wanted) look()
                world.changed()
            }
        }
    }
}
