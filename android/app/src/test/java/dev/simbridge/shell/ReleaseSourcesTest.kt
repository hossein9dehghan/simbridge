package dev.simbridge.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Release builds move the sound of calls; they must not be able to keep it, measure it or play test signals into a call. */
class ReleaseSourcesTest {
    private fun sources(set: String) = File("src/$set/java").walk().filter { it.extension == "kt" }.toList()

    @Test
    fun `no probe is in what a release build is made of`() {
        val release = sources("main") + sources("release")
        assertTrue(release.size > 80)
        for (f in release) {
            val text = f.readText()
            for (word in listOf("RIFF", "WAVE", ".wav", "RandomAccessFile", "CallAudioProbe", "CaptureProbe(", "InjectProbe(", "SilenceTrial", "ShareTool.", "VolumeTool", "RenewTool", "ProbeSound")) {
                assertFalse("${f.name}: $word", word in text)
            }
        }
        assertEquals(listOf("ProbeTools.kt"), sources("release").map { it.name })
    }

    @Test
    fun `what the app and the server need is there in every build`() {
        val main = sources("main").map { it.name }
        for (name in listOf("ShellMain.kt", "ServerMain.kt", "AudioGuard.kt", "ShellCallAudio.kt", "ShellSharing.kt", "Workarounds.kt")) assertTrue(name, name in main)
        val shell = File("src/main/java/dev/simbridge/shell/ShellMain.kt").readText()
        for (mode in listOf("\"server\"", "\"info\"", "\"audio-guard\"")) assertTrue(mode, mode in shell)
        assertTrue("the test of the connection looks for this line", "device: \${deviceInfo()}" in shell)
    }
}
