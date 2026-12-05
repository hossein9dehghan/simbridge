package dev.simbridge.link.audio

import dev.simbridge.protocol.link.AudioSession

/**
 * Sends the newest audio: never blocks the caller and keeps few frames, the oldest are dropped. It keeps sound and not
 * packets: what is dropped was never encoded, so the encoder stays in step with the other side's decoder.
 */
internal class AudioSender(
    private val session: AudioSession,
    private val backlog: Backlog?,
    private val encoder: AudioCodec.Encoder,
    private val capacity: Int = 5,
    private val meter: SoundMeter? = null,
) {
    private class Frame(val index: Long, val pcm: ByteArray, val atNs: Long)

    private val lock = Object()
    private val queue = ArrayDeque<Frame>()
    private var stopping = false
    private var last = -1L

    /** Beyond [capacity], until it was sent. */
    private var extra = 0

    @Volatile
    var dropped = 0L
        private set

    init {
        Thread(::loop, "simbridge-audio-send").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /** [pcm] must not be changed afterwards. [more]: one of those that a way gets first, when it begins to carry. */
    fun offer(index: Long, pcm: ByteArray, more: Int = 0) = synchronized(lock) {
        if (stopping) return
        extra = if (more > 0) more else minOf(extra, maxOf(0, queue.size - capacity + 1))
        while (queue.size >= capacity + extra) {
            queue.removeFirst()
            dropped++
            meter?.count("dropped")
        }
        queue.addLast(Frame(index, pcm, System.nanoTime()))
        meter?.max("queued", queue.size.toLong())
        lock.notifyAll()
    }

    /** Sends STOP instead of what is still queued and closes the session soon. */
    fun stop() = synchronized(lock) {
        stopping = true
        queue.clear()
        lock.notifyAll()
    }

    private fun loop() {
        try {
            while (session.isOpen) {
                // First room, then the frame: it must still be possible to drop it while we wait.
                if (!room(backlog?.limit ?: 1)) continue
                val frame = synchronized(lock) {
                    if (queue.isEmpty() && !stopping) lock.wait(IDLE_MS)
                    if (stopping) return@synchronized null
                    queue.removeFirstOrNull() ?: EMPTY
                }
                if (frame === EMPTY) continue
                if (frame == null) return finish()
                val packet = pack(frame) ?: continue
                if (!session.send(AudioMessage.media(frame.index, packet))) return
                meter?.let { sent(it, frame) }
            }
        } catch (_: InterruptedException) {
            session.close()
        }
    }

    private fun sent(meter: SoundMeter, frame: Frame) {
        val waited = (System.nanoTime() - frame.atNs) / 1_000_000
        meter.count("sent")
        meter.count("late", if (waited > LATE_MS) 1 else 0)
        meter.max("waited_ms", waited)
        meter.max("unsent", (backlog?.waiting ?: 0).toLong())
    }

    private fun pack(frame: Frame): ByteArray? {
        if (last >= 0 && frame.index - last > LONG_PAUSE) encoder.reset()
        last = frame.index
        return encoder.encode(frame.pcm)
    }

    private fun finish() {
        if (session.send(AudioMessage.stop())) {
            val end = System.nanoTime() + FLUSH_MS * 1_000_000
            while (System.nanoTime() < end && !room(1)) Unit
        }
        session.close()
    }

    /** Waits a little for fewer than [limit] messages to be on their way. */
    private fun room(limit: Int): Boolean {
        if (backlog == null || backlog.waiting < limit) return true
        Thread.sleep(POLL_MS)
        synchronized(lock) { if (stopping && limit != 1) return true }
        return backlog.waiting < limit
    }

    private companion object {
        const val POLL_MS = 3L
        const val IDLE_MS = 1_000L
        const val FLUSH_MS = 300L

        /** One piece of the test phone's sound. */
        const val LATE_MS = 60L

        /** 200 ms: the other side has stopped concealing. */
        const val LONG_PAUSE = OpusDecoder.LONGEST
        val EMPTY = Frame(-1, ByteArray(0), 0)
    }
}
