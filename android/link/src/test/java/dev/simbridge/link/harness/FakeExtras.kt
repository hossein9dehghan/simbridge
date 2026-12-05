package dev.simbridge.link.harness

import dev.simbridge.link.files.FileCenter
import dev.simbridge.link.files.FileSink
import dev.simbridge.link.mirror.MirrorChoice
import dev.simbridge.link.mirror.MirrorDesk
import dev.simbridge.link.mirror.Seen
import dev.simbridge.link.scheduled.SendAlarm
import dev.simbridge.protocol.v1.BlockState.Screening
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/** A Downloads folder that only counts what comes. */
internal class FakeSink(private val out: (String) -> Unit) : FileSink {
    @Volatile var full = false
    @Volatile var broken = false
    val kept = ArrayList<ByteArray>()
    override fun freeBytes() = if (full) 1_000L else 1L shl 40

    override fun publish(file: File, name: String, contentType: String) {
        if (broken) throw IOException("harness")
        synchronized(kept) { if (file.length() < 8_000_000) kept += file.readBytes() }
        out("FILE stored bytes=${file.length()}")
    }
}

/** The user of the phone and what is shared to SimBridge there. On the files' thread. */
internal class FakeFiles(private val center: () -> FileCenter, private val phones: () -> List<String>, private val sink: FakeSink, private val out: (String) -> Unit) {
    @Volatile var auto = false

    fun command(words: List<String>) {
        val files = center()
        when (words.getOrNull(0)) {
            "accept" -> files.answerAll(true)
            "refuse" -> files.answerAll(false)
            "cancel" -> files.list().filter { !it.over }.forEach { files.cancel(it.phone, it.id) }
            "auto" -> auto = words.getOrNull(1) != "off"
            "full" -> sink.full = words.getOrNull(1) != "off"
            "broken" -> sink.broken = words.getOrNull(1) != "off"
            "send" -> {
                val size = words.getOrNull(1)?.toIntOrNull() ?: 100_000
                val bytes = ByteArray(size) { (it * 31 + it / 251).toByte() }
                for (phone in phones()) out("FILE share ${files.send(phone, words.getOrElse(2) { "harness.bin" }, "application/octet-stream", bytes.inputStream())}")
            }
        }
        show()
    }

    fun show() = out("FILE " + center().list().joinToString(" ") { "${if (it.incoming) "in" else "out"}:${it.state}:${it.moved}/${it.size}" }.ifEmpty { "none" })
}

/** Android's alarm, on the harness' clock, which can jump. */
internal class FakeAlarm(private val after: (Long, () -> Unit) -> Unit, private val ring: () -> Unit) : SendAlarm {
    override var exact = true

    @Volatile var skewMs = 0L
    private val round = AtomicInteger()
    fun now() = System.currentTimeMillis() + skewMs

    override fun set(atMs: Long?) {
        val mine = round.incrementAndGet()
        if (atMs != null) after(maxOf(0, atMs - now())) { if (mine == round.get()) ring() }
    }
}

internal class FakeScreening(private val changed: () -> Unit, private val out: (String) -> Unit) {
    var state = Screening.NOT_ALLOWED

    fun command(words: List<String>) {
        when (words.getOrNull(0)) {
            "active" -> state = Screening.ACTIVE
            "not-allowed" -> state = Screening.NOT_ALLOWED
            "unavailable" -> state = Screening.NOT_AVAILABLE
        }
        out("BLOCK screening=$state")
        changed()
    }
}

/** Notifications of two invented apps. On the hub's thread. */
internal class FakeNotifications(private val desk: () -> MirrorDesk, private val out: (String) -> Unit) : MirrorChoice {
    override var on = false
    override var apps = setOf<String>()
    override var codes = setOf<String>()
    private var allowed = false
    private val shown = LinkedHashMap<String, Seen>()
    private var ids = 0

    fun command(words: List<String>) {
        val rest = words.drop(2).joinToString(" ")
        when (words.getOrNull(0)) {
            "on", "off" -> on = words[0] == "on"
            "allowed", "denied" -> allowed = words[0] == "allowed"
            "app" -> apps = if (words.getOrNull(2) == "off") apps - words[1] else apps + words.getOrElse(1) { "chat" }
            "codes" -> codes = if (words.getOrNull(2) == "off") codes - words[1] else codes + words.getOrElse(1) { "chat" }
            "post" -> post(words.getOrElse(1) { "chat" }, rest.ifEmpty { "Harness notification" })
            "code" -> post(words.getOrElse(1) { "chat" }, "Your code is 482913")
            "remove" -> shown.keys.lastOrNull()?.let {
                shown.remove(it)
                if (on && allowed) desk().onRemoved(it)
            }
        }
        if (words.getOrNull(0) !in setOf("post", "code", "remove")) desk().onAll(if (on && allowed) shown.values.toList() else null)
        out("MIRROR on=$on allowed=$allowed apps=${apps.size} shown=${shown.size}")
    }

    private fun post(app: String, text: String) {
        val seen = Seen("harness-${++ids}", app, "Harness $app", "Harness sender", text, System.currentTimeMillis())
        shown[seen.key] = seen
        if (on && allowed) desk().onPosted(seen)
    }

    fun icon(): ByteArray = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
}
