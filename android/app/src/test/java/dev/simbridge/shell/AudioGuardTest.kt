package dev.simbridge.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.StringReader
import java.io.StringWriter
import java.util.concurrent.TimeUnit

class AudioGuardTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun serve(text: String, apply: (Setting, Int) -> Boolean): Pair<List<Setting>, String> {
        val out = StringWriter()
        return RestoreGuard(apply) {}.serve(BufferedReader(StringReader(text)), out) to out.toString()
    }

    @Test fun putsBackWhatIsKeptNewestFirst() {
        val done = ArrayList<Pair<Setting, Int>>()
        val (failed, out) = serve("keep MIC_MUTE 0\nkeep VOICE_VOLUME 5\nkeep VOICE_MUTE 1\nclear VOICE_VOLUME\n") { s, v -> done.add(s to v) }
        assertEquals(listOf(Setting.VOICE_MUTE to 1, Setting.MIC_MUTE to 0), done)
        assertTrue(failed.isEmpty())
        assertEquals("guard ready\nok\nok\nok\nok\n", out)
    }

    @Test fun severalAtOnceAreRecordedOnce() {
        val done = ArrayList<Pair<Setting, Int>>()
        val records = ArrayList<Map<Setting, RestoreGuard.Kept>>()
        val out = StringWriter()
        RestoreGuard({ s, v -> done.add(s to v) }, record = { records += it })
            .serve(BufferedReader(StringReader("keep MIC_MUTE 0 1;VOICE_MUTE 0 1;VOICE_VOLUME_SPEAKER 13 1\n")), out)
        assertEquals(3, records.first().size)
        assertEquals("guard ready\nok\n", out.toString())
        assertEquals(setOf(Setting.VOICE_VOLUME_SPEAKER to 13, Setting.VOICE_MUTE to 0, Setting.MIC_MUTE to 0), done.toSet())
        // One that is wrong spoils all of them, before any counts.
        done.clear()
        serve("keep MIC_MUTE 0 1;NOTHING 0 1\n") { s, v -> done.add(s to v) }
        assertTrue(done.isEmpty())
    }

    @Test fun theFirstValueIsTheOriginal() {
        val done = ArrayList<Int>()
        serve("keep VOICE_VOLUME 5\nkeep VOICE_VOLUME 1\n") { _, v -> done.add(v) }
        assertEquals(listOf(5), done)
    }

    @Test fun anythingWrongRestores() {
        for (bad in listOf("", "what", "keep", "keep NOTHING 1", "keep MIC_MUTE", "keep MIC_MUTE x", "keep MIC_MUTE 1 2 3", "keep MIC_MUTE 1 x", "heres", "clear MIC_MUTE 1", "drop MIC_MUTE")) {
            val done = ArrayList<Setting>()
            serve("keep VOICE_MUTE 0\n$bad\nclear VOICE_MUTE\n") { s, _ -> done.add(s) }
            assertEquals(bad, listOf(Setting.VOICE_MUTE), done)
        }
    }

    @Test fun oneFailureDoesNotStopTheOthers() {
        val tries = HashMap<Setting, Int>()
        val (failed, _) = serve("keep MIC_MUTE 0\nkeep VOICE_MUTE 0\nkeep MIC_PRIVACY 0\n") { s, _ ->
            tries.merge(s, 1, Int::plus)
            when (s) {
                Setting.MIC_PRIVACY -> throw IllegalStateException()
                Setting.VOICE_MUTE -> tries[s] == 3
                else -> true
            }
        }
        assertEquals(listOf(Setting.MIC_PRIVACY), failed)
        assertEquals(mapOf(Setting.MIC_PRIVACY to RestoreGuard.TRIES, Setting.VOICE_MUTE to 3, Setting.MIC_MUTE to 1), tries)
    }

    @Test fun restoresOnceAndTakesNothingAfter() {
        val done = ArrayList<Setting>()
        val guard = RestoreGuard({ s, _ -> done.add(s) }) {}
        guard.restore()
        guard.serve(BufferedReader(StringReader("keep MIC_MUTE 0\n")), StringWriter())
        assertTrue(done.isEmpty())
    }

    @Test fun whatSomebodyElseChangedStays() {
        val now = hashMapOf(Setting.MIC_MUTE to 1, Setting.VOICE_VOLUME to 6)
        val done = ArrayList<Pair<Setting, Int>>()
        val guard = RestoreGuard({ s, v -> done.add(s to v) }, now::get) {}
        guard.serve(BufferedReader(StringReader("keep MIC_MUTE 0 1\nkeep VOICE_VOLUME 4 0\nkeep VOICE_MUTE 0 1\nhere\n")), StringWriter())
        assertEquals("the volume is not where we put it; what cannot be read is put back", listOf(Setting.VOICE_MUTE to 0, Setting.MIC_MUTE to 0), done)
        assertEquals("every line was heard", 4L, guard.heard)
    }

    @Test fun everythingIsRecordedBeforeItIsAllowed() {
        val records = ArrayList<Map<Setting, RestoreGuard.Kept>>()
        val out = StringWriter()
        val guard = RestoreGuard({ s, _ -> s != Setting.VOICE_MUTE }, record = { records += it }) {}
        guard.serve(BufferedReader(StringReader("keep MIC_MUTE 0 1\nkeep VOICE_MUTE 0 1\nkeep VOICE_VOLUME 5 0\nclear VOICE_VOLUME\n")), out)
        assertEquals(listOf(1, 2, 3, 2, 1), records.map { it.size })
        assertEquals("what could not be put back stays recorded", setOf(Setting.VOICE_MUTE), records.last().keys)
        val full = RestoreGuard({ _, _ -> true }, record = { throw IOException("no space") }) {}
        val answers = StringWriter()
        full.serve(BufferedReader(StringReader("keep MIC_MUTE 0 1\n")), answers)
        assertEquals("not allowed", "guard ready\n", answers.toString())
    }

    @Test fun aNewGuardPutsBackWhatTheLastOneLeft() {
        val left = mapOf(Setting.MIC_MUTE to RestoreGuard.Kept(0, 1), Setting.VOICE_VOLUME to RestoreGuard.Kept(5, 0), Setting.FAKE_HEADSET to RestoreGuard.Kept(0, 1))
        for (sameBoot in listOf(true, false)) {
            val now = hashMapOf(Setting.MIC_MUTE to 0, Setting.VOICE_VOLUME to 0) // the microphone was opened since
            val done = ArrayList<Pair<Setting, Int>>()
            val guard = RestoreGuard({ s, v -> done.add(s to v) }, now::get) {}
            guard.recover(left, sameBoot)
            val headset = if (sameBoot) listOf(Setting.FAKE_HEADSET to 0) else emptyList()
            assertEquals(headset + (Setting.VOICE_VOLUME to 5), done)
            done.clear()
            guard.serve(BufferedReader(StringReader("keep MIC_MUTE 0 1\n")), StringWriter())
            now[Setting.MIC_MUTE] = 1
            assertTrue("it serves as usual after that, and the original is the new one", done.isEmpty())
        }
    }

    @Test fun theGuardPutsVolumesBackWhileTheCallIsStillMute() {
        val done = ArrayList<Pair<Setting, Int>>()
        val now = hashMapOf(Setting.MIC_MUTE to 1, Setting.VOICE_VOLUME_EARPIECE to 1, Setting.VOICE_VOLUME_SPEAKER to 1, Setting.VOICE_VOLUME_USB to 0, Setting.VOICE_MUTE to 1, Setting.VOICE_VOLUME_HEADSET to 6)
        val guard = RestoreGuard({ s, v -> done.add(s to v) }, now::get) {}
        val lines = "keep MIC_MUTE 0 1\nkeep VOICE_VOLUME_EARPIECE 7 1\nkeep VOICE_VOLUME_SPEAKER 13 1\nkeep VOICE_VOLUME_HEADSET 9 1\nkeep VOICE_VOLUME_USB 8 1\nkeep VOICE_VOLUME_USB 8\nkeep VOICE_MUTE 0 1\n"
        assertEquals(emptyList<Setting>(), guard.serve(BufferedReader(StringReader(lines)), StringWriter()))
        assertEquals(
            listOf(
                Setting.VOICE_VOLUME_SPEAKER to 13, Setting.VOICE_VOLUME_EARPIECE to 7, // the one in use was kept first
                Setting.VOICE_MUTE to 0, Setting.MIC_MUTE to 0,
                Setting.VOICE_VOLUME_USB to 8, // could not be read under the mute
            ),
            done,
        )
    }

    @Test fun aVolumeMayComeBackLater() {
        var tries = 0
        val guard = RestoreGuard({ _, _ -> ++tries == 15 }, { null }) {}
        assertEquals(emptyList<Setting>(), guard.serve(BufferedReader(StringReader("keep VOICE_VOLUME_EARPIECE 7 1\n")), StringWriter()))
    }

    @Test fun theFileOfWhatIsKept() {
        val kept = mapOf(Setting.MIC_MUTE to RestoreGuard.Kept(0, 1), Setting.VOICE_VOLUME to RestoreGuard.Kept(5, null))
        val text = KeptFile.encode(kept, "boot-1")
        assertEquals(kept to "boot-1", KeptFile.decode(text))
        assertEquals("cut off", mapOf(Setting.MIC_MUTE to RestoreGuard.Kept(0, 1)) to "boot-1", KeptFile.decode(text.dropLast(1)))
        for (bad in listOf("", "x", "x y\nMIC_MUTE 0 1\n", "simbridge-kept-1\n")) assertEquals(null, KeptFile.decode(bad))
        assertEquals(emptyMap<Setting, RestoreGuard.Kept>() to "b", KeptFile.decode("simbridge-kept-1 b\nNOTHING 0 1\nMIC_MUTE x 1\nMIC_MUTE 0\n"))
    }

    // --- With real processes: the "phone settings" are files ---

    private val dir get() = tmp.root
    private fun file(s: Setting) = File(dir, s.name)
    private fun set(s: Setting, v: Int) = file(s).writeText("$v")
    private fun get(s: Setting) = file(s).readText().toInt()

    private fun guardClient(apply: (Setting, Int) -> Boolean = { s, v -> set(s, v); true }) =
        GuardClient(guardProcess(dir), { s -> file(s).takeIf { it.exists() }?.readText()?.toInt() }, apply)

    @Test fun changesAndPutsBack() {
        set(Setting.MIC_MUTE, 0)
        val c = guardClient()
        assertEquals("x", c.with(Setting.MIC_MUTE, 1) { assertTrue(it); assertEquals(1, get(Setting.MIC_MUTE)); "x" })
        assertEquals(0, get(Setting.MIC_MUTE))
        assertThrows(IllegalStateException::class.java) { c.with(Setting.MIC_MUTE, 1) { error("step failed") } }
        assertEquals(0, get(Setting.MIC_MUTE))
        assertTrue(c.finish())
        assertEquals(0, get(Setting.MIC_MUTE))
    }

    @Test fun unreadableOrRefusedSettingsAreNotReportedAsChanged() {
        val c = guardClient(apply = { _, _ -> false })
        assertFalse(c.with(Setting.MIC_PRIVACY, 1) { it })
        set(Setting.MIC_MUTE, 0)
        assertFalse(c.with(Setting.MIC_MUTE, 1) { it })
        assertTrue(c.finish())
    }

    @Test fun theGuardPutsBackWhatTheProbeCouldNot() {
        set(Setting.MIC_MUTE, 0)
        val c = guardClient(apply = { s, v -> v == 1 && run { set(s, v); true } })
        c.with(Setting.MIC_MUTE, 1) { assertTrue(it) }
        assertEquals(1, get(Setting.MIC_MUTE))
        assertTrue(c.finish())
        assertEquals(0, get(Setting.MIC_MUTE))
    }

    @Test fun nothingIsChangedWithoutAGuard() {
        set(Setting.MIC_MUTE, 0)
        for (command in listOf(listOf("/usr/bin/false"), listOf("/bin/echo", RestoreGuard.BUSY), listOf("/bin/echo", "hello"))) {
            assertThrows(IOException::class.java) { GuardClient(ProcessBuilder(command).start(), { get(it) }, { s, v -> set(s, v); true }) }
        }
        val guard = guardProcess(dir)
        val c = GuardClient(guard, { get(it) }, { s, v -> set(s, v); true })
        guard.destroyForcibly().waitFor()
        assertThrows(IOException::class.java) { c.with(Setting.MIC_MUTE, 1) { } }
        assertEquals(0, get(Setting.MIC_MUTE))
    }

    @Test fun aKilledProbeLeavesNothingChanged() {
        for (signal in listOf("TERM", "INT", "HUP", "KILL", "crash", "halt", "KILL-silencer")) {
            set(Setting.MIC_MUTE, 0)
            set(Setting.VOICE_VOLUME, 5)
            File(dir, "changed").delete()
            val probe = java("ProbeProcess", dir.path, signal)
            waitFor("the probe to change things ($signal)") { File(dir, "changed").exists() }
            assertEquals(signal, 1, get(Setting.MIC_MUTE))
            assertEquals(signal, 0, get(Setting.VOICE_VOLUME))
            if (signal in listOf("crash", "halt")) File(dir, "go-$signal").writeText("")
            else assertEquals(0, ProcessBuilder("/bin/kill", "-${signal.substringBefore('-')}", "${pid(probe)}").start().waitFor())
            assertTrue(signal, probe.waitFor(10, TimeUnit.SECONDS))
            waitFor("the settings to come back ($signal)") { get(Setting.MIC_MUTE) == 0 && get(Setting.VOICE_VOLUME) == 5 }
        }
    }

    @Test fun aKilledServerLeavesNoVolumeLow() {
        set(Setting.MIC_MUTE, 0)
        set(Setting.VOICE_MUTE, 0)
        set(Setting.VOICE_VOLUME_SPEAKER, 13)
        val probe = java("ProbeProcess", dir.path, "KILL-silencer")
        waitFor("the silence") { File(dir, "changed").exists() }
        assertEquals(listOf(1, 1, 1), listOf(Setting.MIC_MUTE, Setting.VOICE_MUTE, Setting.VOICE_VOLUME_SPEAKER).map(::get))
        assertEquals(0, ProcessBuilder("/bin/kill", "-KILL", "${pid(probe)}").start().waitFor())
        waitFor("everything to come back") { get(Setting.VOICE_VOLUME_SPEAKER) == 13 && get(Setting.VOICE_MUTE) == 0 && get(Setting.MIC_MUTE) == 0 }
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (!runCatching(condition).getOrDefault(false)) {
            if (System.nanoTime() > end) throw AssertionError("waited for $what")
            Thread.sleep(20)
        }
    }
}

/** Not in the Android API that the tests compile against. */
private fun pid(p: Process) = Process::class.java.getMethod("pid").invoke(p)

private fun java(main: String, vararg args: String): Process = ProcessBuilder(
    "${System.getProperty("java.home")}/bin/java", "-Xmx64m", "-cp", System.getProperty("java.class.path"), "dev.simbridge.shell.$main", *args,
).redirectError(File("/dev/null")).start()

internal fun guardProcess(dir: File): Process = java("GuardProcess", dir.path)

/** The same loop as on the phone, with files for settings. */
internal object GuardProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val guard = RestoreGuard({ s, v -> File(args[0], s.name).writeText("$v"); true })
        val failed = guard.serve(BufferedReader(InputStreamReader(System.`in`)), OutputStreamWriter(System.out))
        Runtime.getRuntime().halt(if (failed.isEmpty()) 0 else 8)
    }
}

internal object ProbeProcess {
    @JvmStatic
    fun main(args: Array<String>) {
        val dir = File(args[0])
        if (args[1].endsWith("silencer")) return silencer(dir)
        val c = GuardClient(guardProcess(dir), { File(dir, it.name).readText().toInt() }, { s, v -> File(dir, s.name).writeText("$v"); true })
        c.with(Setting.MIC_MUTE, 1) {
            c.with(Setting.VOICE_VOLUME, 0) {
                File(dir, "changed").writeText("")
                val end = System.nanoTime() + 20_000_000_000
                while (System.nanoTime() < end) {
                    if (File(dir, "go-${args[1]}").exists()) {
                        if (args[1] == "halt") Runtime.getRuntime().halt(1) else throw IllegalStateException("crash")
                    }
                    Thread.sleep(20)
                }
            }
        }
    }

    /** The server in a call, as far as the settings go. */
    private fun silencer(dir: File) {
        fun read(s: Setting) = File(dir, s.name).takeIf { it.exists() }?.readText()?.toInt()
        fun write(s: Setting, v: Int) = true.also { File(dir, s.name).writeText("$v") }
        val phone = object : SilencePhone {
            override fun inCall() = true
            override fun read(setting: Setting) = read(setting)
            override fun write(setting: Setting, value: Int) = write(setting, value)
            override fun renew(setting: Setting, sure: Boolean, between: () -> Unit) = Unit
            override fun minVoiceVolume() = 0
            override fun lowestVolumes() = if (File(dir, Setting.VOICE_VOLUME_SPEAKER.name).exists()) mapOf(Setting.VOICE_VOLUME_SPEAKER to 1) else emptyMap()
            override fun route() = 1
        }
        val methods = SilenceMethods(listOf(Setting.MIC_MUTE), if (File(dir, Setting.VOICE_MUTE.name).exists()) listOf(Setting.VOICE_MUTE) else listOf(Setting.VOICE_VOLUME))
        val silencer = Silencer({ methods }, phone, { GuardClient(guardProcess(dir), ::read, ::write) })
        silencer.hold(dir)
        while (!silencer.state.let { it.mic && it.ear }) Thread.sleep(20)
        File(dir, "changed").writeText("")
        Thread.sleep(20_000)
    }
}
