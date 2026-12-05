package dev.simbridge.role

import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
import android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED
import dev.simbridge.R
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.ble.BlePower
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.link.WifiProblem
import dev.simbridge.remote.pairing.PairingProblem
import dev.simbridge.remote.pairing.SimPhone
import dev.simbridge.remote.sync.PhoneSnapshot
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.ui.remote.RemoteTexts
import dev.simbridge.ui.remote.RemoteUi
import dev.simbridge.ui.remote.pairingText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class RolesTest {
    @Test
    fun aFirstStartIsAskedAndAnUpdateIsNot() {
        assertEquals(RoleRules.ASKED, RoleRules.first(null, signs = false))
        assertEquals("SIM", RoleRules.first(null, signs = true))
        // Whatever was written by this start itself: the question stays open.
        assertEquals(RoleRules.ASKED, RoleRules.first(RoleRules.ASKED, signs = true))
        assertEquals("SECOND", RoleRules.first("SECOND", signs = true))
        assertNull(RoleRules.role(RoleRules.ASKED))
        assertNull(RoleRules.role(null))
        assertEquals(Role.SECOND, RoleRules.role("SECOND"))
    }

    @Test
    fun theSignsOfAnAppThatWasUsed() {
        assertFalse(RoleRules.signs(emptyList(), emptyList()))
        assertFalse(RoleRules.signs(listOf("simbridge_role.xml"), emptyList()))
        assertTrue(RoleRules.signs(listOf("boot.xml"), emptyList()))
        assertTrue(RoleRules.signs(emptyList(), listOf("simbridge_link")))
    }

    @Test
    fun onlyTheRoleIsKeptWhenEverythingElseGoes() {
        assertTrue(RoleRules.stays("shared_prefs/simbridge_role.xml"))
        assertTrue(RoleRules.stays("shared_prefs"))
        for (path in listOf("shared_prefs/simbridge_link.xml", "no_backup", "no_backup/simbridge_link/paired", "no_backup/simbridge_remote/phone-x.db", "files", "databases", "cache")) assertFalse(path, RoleRules.stays(path))
    }

    private fun components(manifest: String): List<Pair<String, Element>> {
        val space = "http://schemas.android.com/apk/res/android"
        val root = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(File(manifest)).documentElement
        val prefix = if ("/link/" in manifest) "dev.simbridge.link" else if ("/remote/" in manifest) "dev.simbridge.remote" else "dev.simbridge"
        return listOf("activity", "service", "receiver", "provider").flatMap { tag ->
            val found = root.getElementsByTagName(tag)
            (0 until found.length).map { found.item(it) as Element }.map { e -> e.getAttributeNS(space, "name").let { if (it.startsWith(".")) prefix + it else it } to e }
        }
    }

    private val sim = components("../link/src/main/AndroidManifest.xml") + components("src/main/AndroidManifest.xml").filter { (name, _) -> RoleRules.owner(name) == Role.SIM }
    private val second = components("../remote/src/main/AndroidManifest.xml")

    @Test
    fun nothingChangesForTheSimPhone() {
        assertTrue(sim.size >= 20)
        for ((name, _) in sim) assertEquals(name, COMPONENT_ENABLED_STATE_DEFAULT, RoleRules.state(Role.SIM, name))
        // The other role's are off as they come.
        for ((name, element) in second) {
            assertEquals(name, COMPONENT_ENABLED_STATE_DEFAULT, RoleRules.state(Role.SIM, name))
            assertEquals(name, "false", element.getAttributeNS("http://schemas.android.com/apk/res/android", "enabled"))
            assertEquals(name, "false", element.getAttributeNS("http://schemas.android.com/apk/res/android", "exported"))
        }
    }

    @Test
    fun theSecondPhoneHasNothingOfTheSimSide() {
        for ((name, _) in sim) assertEquals(name, COMPONENT_ENABLED_STATE_DISABLED, RoleRules.state(Role.SECOND, name))
        for ((name, _) in second) assertEquals(name, COMPONENT_ENABLED_STATE_ENABLED, RoleRules.state(Role.SECOND, name))
        for (name in listOf("dev.simbridge.link.sms.SmsReceiver", "dev.simbridge.link.call.CallService", "dev.simbridge.server.ServerAttachProvider", "dev.simbridge.boot.BootReceiver", "dev.simbridge.ui.SendActivity"))
            assertTrue(name, sim.any { it.first == name })
        assertEquals(COMPONENT_ENABLED_STATE_ENABLED, RoleRules.state(Role.SECOND, "dev.simbridge.ui.remote.RemoteActivity"))
    }

    @Test
    fun whatBothRolesNeedIsLeftAlone() {
        for (role in Role.entries) for (name in listOf("dev.simbridge.ui.LinkActivity", "dev.simbridge.role.RoleActivity", "androidx.startup.InitializationProvider")) assertNull(name, RoleRules.state(role, name))
    }

    private val phone = SimPhone(SoftwareKeyAgreement.generate().publicKey, ByteArray(16), "k", true, 1)

    private fun ui(phase: RemoteState.Phase = RemoteState.Phase.SEARCHING, on: Boolean = true, phones: List<SimPhone> = listOf(phone), allowed: Boolean = true, state: RemoteState.() -> RemoteState = { this }) =
        RemoteUi(RemoteState(phase).state(), phones, PhoneSnapshot(), allowed, on)

    @Test
    fun theWordsOfTheSecondPhone() {
        fun check(ui: RemoteUi, headline: Int, detail: Int) {
            assertEquals(headline, RemoteTexts.headline(ui))
            assertEquals(detail, RemoteTexts.detail(ui))
        }
        check(ui(on = false), R.string.remote_off, R.string.remote_off_text)
        check(ui(phones = emptyList()), R.string.remote_none, R.string.remote_none_text)
        check(ui(RemoteState.Phase.CONNECTED) { copy(activeKind = TransportKind.TCP) }, R.string.remote_connected, R.string.remote_over_wifi)
        check(ui(RemoteState.Phase.CONNECTED) { copy(activeKind = TransportKind.GATT) }, R.string.remote_connected, R.string.remote_over_bluetooth)
        check(ui { copy(seemsForgotten = true) }, R.string.remote_forgotten, R.string.remote_forgotten_text)
        check(ui { copy(broken = true) }, R.string.remote_broken, R.string.remote_broken_text)
        check(ui(), R.string.remote_searching, R.string.remote_searching_text)
        check(ui(allowed = false), R.string.remote_searching, R.string.remote_not_allowed_text)
        check(ui { copy(bluetooth = BlePower.OFF) }, R.string.remote_searching, R.string.remote_bluetooth_off_text)
        check(ui { copy(bluetooth = BlePower.NO_LOCATION) }, R.string.remote_searching, R.string.remote_no_location_text)
        check(ui { copy(wifiProblem = WifiProblem.UNREACHABLE) }, R.string.remote_searching, R.string.remote_apart_text)
        check(ui { copy(wifiProblem = WifiProblem.UNREACHABLE, hasTunnel = true) }, R.string.remote_searching, R.string.remote_vpn_text)
        // Every way in which pairing can end has its words.
        assertEquals(PairingProblem.entries.size - 1, PairingProblem.entries.map(::pairingText).toSet().size)
    }
}
