package dev.simbridge.link.audio

/**
 * How many messages of a connection are not yet with the operating system. A record must be sent once it is sealed, so
 * the only place to drop old audio is before that, and this says when to wait.
 */
internal interface Backlog {
    val waiting: Int

    /** The longest time that the operating system took for one write since it was last asked. */
    fun slowestWriteMs(): Long = 0

    /** With this many waiting, new audio is held back. */
    val limit: Int get() = 2

    companion object {
        private val asking = ThreadLocal<Array<Backlog?>>()

        /** Runs [send] and finds out which transport it ended at; [LinkTransport.send] is called on the same thread. */
        fun find(send: () -> Boolean): Pair<Boolean, Backlog?> {
            val answer = arrayOfNulls<Backlog>(1)
            asking.set(answer)
            return try {
                send() to answer[0]
            } finally {
                asking.remove()
            }
        }

        /** For transports: "it is me". */
        fun tell(backlog: Backlog) {
            asking.get()?.set(0, backlog)
        }
    }
}
