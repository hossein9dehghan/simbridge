package dev.simbridge.vpn

import dev.simbridge.protocol.v1.VpnSharing

/**
 * The VPN of this phone for the devices that share its internet: when the proxy listens, and what it may go out through. Off until the user
 * wants it. Any thread; Android is behind [world].
 */
internal class VpnShare(private val world: World, private val proxy: Proxy) {
    /** Nothing here may wait, or call back before it returns. */
    interface World {
        /** The user's switch. Kept. */
        var allowed: Boolean

        /** The link is on, so Android lets SimBridge work on in the background. */
        val kept: Boolean

        /** The networks that this phone shares now and that have an address. */
        fun shared(): List<Shared>

        /** Something is shared; its address may come a moment later. */
        fun sharing(): Boolean

        /** The VPN, if SimBridge's own connections go through it. */
        fun vpn(): Exit?

        /** Tell [VpnShare.onHint] when one of these may be different. */
        fun watch(on: Boolean)
        fun later(delayMs: Long, action: () -> Unit)

        /** [VpnShare.state] answers differently. */
        fun changed()
    }

    enum class Kind { WIFI, BLUETOOTH }
    data class Shared(val kind: Kind, val lan: Lan)

    /** [VpnProxy], or a test's. */
    interface Proxy {
        var exit: Exit?
        fun listen(lans: Set<Lan>): Boolean
        fun pacUrl(lan: Lan): String?
    }

    private var now: VpnSharing = NOT_ALLOWED
    private var waits = 0
    private var round = 0

    @Synchronized
    fun state(): VpnSharing = now

    /** Once, when the process starts. */
    @Synchronized
    fun begin() {
        if (world.allowed) world.watch(true)
        update()
    }

    /** The user of this phone. */
    @Synchronized
    fun allow(on: Boolean) {
        world.allowed = on
        world.watch(on)
        update()
    }

    @Synchronized
    fun onHint() {
        waits = 0
        update()
    }

    private fun update() {
        val allowed = world.allowed
        val shared = if (allowed && world.kept) world.shared() else emptyList()
        // The way out first: what was open ends before anything else can begin.
        proxy.exit = if (shared.isEmpty()) null else world.vpn()
        val listens = proxy.listen(shared.map { it.lan }.toSet())
        val urls = shared.mapNotNull { s -> proxy.pacUrl(s.lan)?.let { s.kind to it } }
        val next = VpnSharing.newBuilder().setState(
            when {
                !allowed -> VpnSharing.State.NOT_ALLOWED
                shared.isEmpty() -> VpnSharing.State.NOT_SHARED
                urls.isEmpty() -> VpnSharing.State.FAILED
                proxy.exit == null -> VpnSharing.State.NO_VPN
                else -> VpnSharing.State.ON
            },
        )
        urls.firstOrNull { it.first == Kind.WIFI }?.let { next.setPacUrl(it.second) }
        urls.firstOrNull { it.first == Kind.BLUETOOTH }?.let { next.setBluetoothPacUrl(it.second) }
        if (allowed && world.kept && (!listens || (shared.isEmpty() && world.sharing()))) again()
        val state = next.build()
        if (state == now) return
        now = state
        world.changed()
    }

    private fun again() {
        if (waits >= WAITS) return
        waits++
        val mine = ++round
        world.later(WAIT_MS) { synchronized(this) { if (mine == round) update() } }
    }

    companion object {
        const val WAIT_MS = 2_000L
        const val WAITS = 10
        private val NOT_ALLOWED: VpnSharing = VpnSharing.newBuilder().setState(VpnSharing.State.NOT_ALLOWED).build()
    }
}
