package dev.simbridge.shell

import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.Writer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Puts phone settings back when the probe ends in any way, also by SIGKILL: ART gives a process no
 * chance to react to a signal, so a second process holds the original values. It sees the end of
 * its input when the probe is gone.
 *
 * Protocol, one line each: "keep <setting> <original> [<value>][;<setting> ...]", "clear <setting>" and "here", all answered by "ok".
 * Everything else, and the end of the input, means: put back what is still kept, then leave. What is no longer at the
 * value that it was given was changed by somebody else, and stays.
 *
 * No Android classes here.
 */
internal enum class Setting {
    MIC_MUTE, VOICE_VOLUME, VOICE_MUTE, MIC_PRIVACY, FAKE_HEADSET,

    // The volume of calls on one device, also on one that is not in use.
    VOICE_VOLUME_EARPIECE, VOICE_VOLUME_SPEAKER, VOICE_VOLUME_HEADSET, VOICE_VOLUME_HEADPHONES, VOICE_VOLUME_USB_HEADSET, VOICE_VOLUME_USB,
    ;

    companion object {
        val DEVICE_VOLUMES = setOf(
            VOICE_VOLUME_EARPIECE, VOICE_VOLUME_SPEAKER, VOICE_VOLUME_HEADSET, VOICE_VOLUME_HEADPHONES, VOICE_VOLUME_USB_HEADSET, VOICE_VOLUME_USB,
        )
    }
}

internal class RestoreGuard(
    private val apply: (Setting, Int) -> Boolean,
    private val read: (Setting) -> Int? = { null },
    /** Gets everything that is kept before the change is allowed, and again whenever that changes. May throw IOException. */
    private val record: (Map<Setting, Kept>) -> Unit = {},
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    /** [value]: what it is changed to, if known. */
    data class Kept(val original: Int, val value: Int?)

    private val kept = LinkedHashMap<Setting, Kept>()
    private var finished = false

    /** Anything heard from the other process raises it. */
    @Volatile
    var heard = 0L
        private set

    /** Returns the settings that could not be put back. */
    fun serve(input: BufferedReader, out: Writer): List<Setting> {
        try {
            out.write("$READY\n")
            out.flush()
            while (true) {
                val line = input.readLine() ?: break
                if (!accept(line)) break
                out.write("ok\n")
                out.flush()
            }
        } catch (_: IOException) {
            // The probe is gone; what matters comes now.
        }
        return restore()
    }

    @Synchronized
    private fun accept(line: String): Boolean {
        if (finished) return false
        heard++
        if (line == HERE) return true
        if (line.startsWith(KEEP)) {
            val items = line.removePrefix(KEEP).split(';').map { item(it) ?: return false }
            // The first one is the original.
            for ((setting, new) in items) kept[setting] = Kept(kept[setting]?.original ?: new.original, new.value)
        } else {
            val parts = line.split(' ')
            if (parts.size != 2 || parts[0] != "clear") return false
            kept.remove(setting(parts[1]) ?: return false)
        }
        record(kept.toMap())
        return true
    }

    private fun setting(name: String) = Setting.entries.firstOrNull { it.name == name }

    private fun item(text: String): Pair<Setting, Kept>? {
        val parts = text.split(' ')
        if (parts.size !in 2..3) return null
        val numbers = parts.drop(1).map { it.toIntOrNull() ?: return null }
        return (setting(parts[0]) ?: return null) to Kept(numbers[0], numbers.getOrNull(1))
    }

    /**
     * Volumes while the call is still mute, then the rest, newest first; volumes that could not be read under the mute last. Every
     * setting gets its tries even when another one fails.
     */
    @Synchronized
    fun restore(): List<Setting> {
        if (finished) return emptyList()
        finished = true
        val failed = kept.entries.reversed().sortedBy { (s, was) -> if (s !in Setting.DEVICE_VOLUMES) 1 else if (was.value != null) 0 else 2 }.filterNot { (setting, was) -> putBack(setting, was) }.map { it.key }
        runCatching { record(kept.filterKeys { it in failed }) }
        return failed
    }

    private fun putBack(setting: Setting, was: Kept): Boolean {
        val now = runCatching { read(setting) }.getOrNull()
        if (setting != Setting.FAKE_HEADSET && was.value != null && now != null && now != was.value) return true
        // A volume may have to wait until calls use its device again.
        return (1..if (setting in Setting.DEVICE_VOLUMES) VOLUME_TRIES else TRIES).any { attempt ->
            if (attempt > 1) pause(300)
            runCatching { apply(setting, was.original) }.getOrDefault(false)
        }
    }

    /** What an earlier guard could not put back. The same rules; [sameBoot]: the phone did not restart since. */
    @Synchronized
    fun recover(left: Map<Setting, Kept>, sameBoot: Boolean) {
        // A restart takes the fake headset away; one that is there now is real.
        kept += left.filterKeys { sameBoot || it != Setting.FAKE_HEADSET }
        restore()
        kept.clear()
        finished = false
    }

    companion object {
        const val READY = "guard ready"
        const val BUSY = "guard busy"
        const val HERE = "here"
        const val KEEP = "keep "
        const val TRIES = 5
        const val VOLUME_TRIES = 20
    }
}

/** The probe's side. A setting may only be changed inside [with], which needs a live guard. */
internal class GuardClient(
    private val process: Process,
    private val read: (Setting) -> Int?,
    private val apply: (Setting, Int) -> Boolean,
    private val timeoutMs: Long = 8_000,
) : Closeable, SilenceGuard {
    private val lines = LinkedBlockingQueue<String>()
    private val out = process.outputStream.bufferedWriter()

    init {
        Thread {
            runCatching { process.inputStream.bufferedReader().forEachLine { lines.put(it) } }
            lines.put(END)
        }.apply { isDaemon = true }.start()
        try {
            expect(RestoreGuard.READY)
        } catch (e: IOException) {
            process.destroy()
            throw e
        }
    }

    /**
     * Runs [body] with [setting] = [value], then puts the original back. [body] gets false, and
     * nothing stays changed, when the phone refuses or the original cannot be read.
     */
    fun <T> with(setting: Setting, value: Int, body: (changed: Boolean) -> T): T {
        val original = read(setting) ?: return body(false)
        if (original == value) return body(true)
        keep(setting, original, value)
        try {
            return body(runCatching { apply(setting, value) }.getOrDefault(false))
        } finally {
            val back = (1..RestoreGuard.TRIES).any {
                if (it > 1) Thread.sleep(200)
                runCatching { apply(setting, original) }.getOrDefault(false)
            }
            // Not restored: the guard keeps it and tries again at the end.
            if (back) clear(setting)
        }
    }

    /** Must come before the change. Throws when the guard is gone. */
    override fun keep(setting: Setting, original: Int, value: Int?) = send(RestoreGuard.KEEP + item(setting, original, value))

    override fun keepAll(all: List<Change>) {
        if (all.isNotEmpty()) send(RestoreGuard.KEEP + all.joinToString(";") { item(it.setting, it.original, it.value) })
    }

    private fun item(setting: Setting, original: Int, value: Int?) = "${setting.name} $original${value?.let { " $it" }.orEmpty()}"

    /** [setting] is back, or somebody else's now. */
    override fun clear(setting: Setting) = send("clear ${setting.name}")

    /** We are alive. Throws when the guard is gone. */
    override fun here() = send(RestoreGuard.HERE)

    /** True when the guard left and everything is as it was. */
    override fun finish(): Boolean {
        close()
        return process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) && process.exitValue() == 0
    }

    override fun close() {
        runCatching { out.close() }
    }

    private fun send(line: String) {
        out.write("$line\n")
        out.flush()
        expect("ok")
    }

    private fun expect(want: String) {
        while (true) { // the platform may print lines of its own
            val got = lines.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: throw IOException("the guard process does not answer")
            if (got == RestoreGuard.BUSY) throw IOException("another audio probe is running or just ending")
            if (got == END) throw IOException("the guard process failed")
            if (got == want) return
        }
    }

    private companion object {
        const val END = "\u0000end"
    }
}
