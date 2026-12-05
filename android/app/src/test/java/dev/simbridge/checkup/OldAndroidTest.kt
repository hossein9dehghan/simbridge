package dev.simbridge.checkup

import dev.simbridge.R
import dev.simbridge.protocol.v1.CheckupItem.Check
import dev.simbridge.protocol.v1.CheckupItem.Reason
import dev.simbridge.protocol.v1.CheckupItem.Severity
import dev.simbridge.remote.audio.CallAudioState
import dev.simbridge.remote.call.CallLine
import dev.simbridge.remote.call.CallsState
import dev.simbridge.remote.call.LiveCall
import dev.simbridge.server.CallAudio
import dev.simbridge.server.ServerLink
import dev.simbridge.server.Supervisor
import dev.simbridge.ui.OldAndroidTexts
import dev.simbridge.ui.model.CheckupUi
import dev.simbridge.ui.remote.CallTexts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Android 8 and 9 (API 26 to 28), N-52: what they lack, what the other device is told and what the screens say. */
class OldAndroidTest {
    private val old = Versions.OLDEST..28

    @Test
    fun `what each version has`() {
        for (sdk in old) {
            val v = Versions(sdk)
            assertFalse(v.helper)
            assertFalse(v.l2cap)
            assertFalse(v.screening)
            assertFalse(v.downloads)
            assertFalse(v.callControl)
            assertFalse(v.bluetoothAsks)
        }
        assertFalse(Versions(26).endCall)
        assertFalse(Versions(27).signalOfSim)
        assertTrue(Versions(28).endCall)
        assertTrue(Versions(28).signalOfSim)
        val ten = Versions(29)
        assertTrue(ten.l2cap && ten.screening && ten.downloads && ten.endCall)
        assertFalse(ten.helper)
        assertEquals(26, Versions.OLDEST)
    }

    @Test
    fun `minSdk of the build is the oldest version`() {
        for (module in listOf("build.gradle.kts", "../link/build.gradle.kts", "../remote/build.gradle.kts")) {
            assertTrue(module, File(module).readText().contains("minSdk = ${Versions.OLDEST}"))
        }
    }

    @Test
    fun `the other device hears old_android, whatever the helper would say`() {
        for (sdk in old) for (state in Supervisor.State.entries) {
            assertEquals("old_android", CallAudio.unavailableReason(ServerLink.Snapshot(state, "", ""), Versions(sdk)))
        }
        assertEquals(null, CallAudio.unavailableReason(ServerLink.Snapshot(Supervisor.State.CONNECTED, "", ""), Versions(30)))
    }

    @Test
    fun `the check-up says what is not there and asks for nothing`() {
        val good = CheckupFacts(sound = SoundSeen(1, 2))
        for (sdk in old) {
            val facts = good.copy(versions = Versions(sdk), helper = Supervisor.State.OFF, helperWanted = false, returns = false, keyDays = null, wirelessDebugging = false, callControl = false, sound = null)
            val items = Checkup.items(facts)
            for (check in listOf(Check.HELPER, Check.HELPER_KEY, Check.WIRELESS_DEBUGGING, Check.HELPER_RETURNS, Check.CALL_CAPTURE, Check.CALL_INJECTION, Check.CALL_SILENCE, Check.CALL_CONTROL)) {
                val item = items.single { it.check == check }
                assertEquals("$sdk $check", Severity.NOTE to Reason.NOT_AVAILABLE, item.severity to item.reason)
            }
            assertEquals(0, CheckupUi.count(items))
        }
    }

    @Test
    fun `the words of old phones`() {
        for (sdk in old) {
            val v = Versions(sdk)
            assertEquals(R.string.files_how_old, OldAndroidTexts.filesHow(v))
            assertEquals(R.string.r_files_where_old, OldAndroidTexts.filesWhere(v))
            assertEquals(R.string.privacy_kept_files_text_old, OldAndroidTexts.kept(R.string.privacy_kept_files_text, v))
            assertEquals(R.string.r_kept_files_text_old, OldAndroidTexts.kept(R.string.r_kept_files_text, v))
            assertEquals(R.string.privacy_kept_keys_text, OldAndroidTexts.kept(R.string.privacy_kept_keys_text, v))
            assertEquals(R.string.call_no_sound_bluetooth_old, OldAndroidTexts.noSoundBluetooth(v))
        }
        assertEquals(listOf(R.string.old_end_call), OldAndroidTexts.soundNotes(Versions(27)))
        assertEquals(emptyList<Int>(), OldAndroidTexts.soundNotes(Versions(28)))
        val new = Versions(29)
        assertEquals(R.string.files_how, OldAndroidTexts.filesHow(new))
        assertEquals(R.string.r_files_where, OldAndroidTexts.filesWhere(new))
        assertEquals(R.string.privacy_kept_files_text, OldAndroidTexts.kept(R.string.privacy_kept_files_text, new))
        assertEquals(R.string.call_no_sound_bluetooth, OldAndroidTexts.noSoundBluetooth(new))
    }

    @Test
    fun `a second phone on Android 8 or 9 says that Bluetooth carries no sound`() {
        val line = CallLine(LiveCall("1", "c", "+15550100", isIncoming = true, state = LiveCall.State.ACTIVE, isHere = true, connectedAtMs = 0))
        val state = CallsState(audio = CallAudioState.Unavailable(CallAudioState.Problem.BLUETOOTH))
        assertEquals(listOf(R.string.call_no_sound_bluetooth_old), CallTexts.sound(state, line, null, Versions(28)))
        assertEquals(listOf(R.string.call_no_sound_bluetooth), CallTexts.sound(state, line, null, Versions(29)))
    }

    @Test
    fun `every new word is in English and Persian`() {
        val words = listOf(
            "files_how_old", "r_files_where_old", "privacy_kept_files_text_old", "r_kept_files_text_old", "old_end_call", "call_no_sound_bluetooth_old",
        )
        val en = names("src/main/res/values")
        val fa = names("src/main/res/values-fa")
        for (w in words) {
            assertTrue(w, w in en)
            assertTrue(w, w in fa)
        }
        assertTrue("simbridge_files_done_text_old" in names("../link/src/main/res/values"))
        assertTrue("simbridge_files_done_text_old" in names("../link/src/main/res/values-fa"))
    }

    private fun names(dir: String): Set<String> = File(dir).listFiles { f -> f.name.endsWith(".xml") }.orEmpty().flatMap { f ->
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(f)
        val list = doc.getElementsByTagName("string")
        (0 until list.length).map { list.item(it).attributes.getNamedItem("name").nodeValue }
    }.toSet()
}
