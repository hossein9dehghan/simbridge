package dev.simbridge.ui.screenshots

import android.app.Application
import android.content.ComponentName
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.ExperimentalRoborazziApi
import com.github.takahirom.roborazzi.captureScreenRoboImage
import dev.simbridge.link.BatteryState
import dev.simbridge.link.files.FileTransfer
import dev.simbridge.link.history.HistoryEntry
import dev.simbridge.link.history.LinkEvent
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Extras
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.Mirror
import dev.simbridge.ui.screens.App
import dev.simbridge.ui.theme.SimTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The whole app with taps: confirmations do nothing before they are confirmed, and back goes back. */
@OptIn(ExperimentalRoborazziApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "en-rUS-ldltr-w411dp-h891dp-notnight-hdpi")
class DialogTest {
    private val rule = createAndroidComposeRule<ComponentActivity>()
    private val folder = File(System.getProperty("simbridge.screenshots")!!)
    private val done = ArrayList<String>()
    private val actions = object : Actions {
        override fun turnOn() = add("turn on")
        override fun turnOff() = add("turnOff")
        override fun unpair(id: String) = add("unpair $id")
        override fun grantSecureSettings() = add("secure")
        override fun stopRecovery() = add("stop recovery")
        override fun grantCallControl() = add("calls")
        override fun openHotspot() = add("hotspot")
        override fun startSound() = add("start")
        override fun stopSound() = add("stop")
        override fun restartSound() = add("restart")
        override fun checkServer() = add("check")
        override fun testConnection() = add("test")
        override fun startPairing() = add("pair adb")
        override fun pair() = add("pair")
        override fun exempt() = add("exempt")
        override fun exemptLater() = add("exempt later")
        override fun openAppInfo() = add("app info")
        override fun openBatteryList() = add("battery list")
        override fun readHistory() = add("read history")
        override fun shareHistory() = add("share history")
        override fun renewKey(on: Boolean) = add("renew $on")
        override fun mirror(on: Boolean) = add("mirror $on")
        override fun allowControls(on: Boolean) = add("controls $on")
        override fun allowMessages(on: Boolean) = add("messages $on")
        override fun allowCalls(on: Boolean) = add("calls log $on")
        override fun mirrorCodes(id: String, on: Boolean) = add("codes $id $on")
        override fun answerFile(file: FileTransfer, yes: Boolean) = add("answer $yes")
    }

    private fun add(what: String) {
        done += what
    }

    @get:Rule
    val chain: RuleChain = RuleChain.outerRule(object : TestWatcher() {
        override fun starting(description: Description) {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addActivityIfNotPresent(ComponentName(app, ComponentActivity::class.java))
        }
    }).around(rule)

    private fun show(facts: Facts, welcomed: Boolean = true) = rule.setContent {
        SimTheme(dark = false, moreContrast = false, still = true) { Shown(facts, welcomed) }
    }

    @Composable
    private fun Shown(facts: Facts, welcomed: Boolean) = App(facts, actions, null, {}, welcomed) {}

    private fun tap(text: String) {
        val node = rule.onNodeWithText(text)
        runCatching { node.performScrollTo() } // dialogs do not scroll
        node.performClick()
        rule.waitForIdle()
    }

    private fun back() {
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
    }

    private fun shoot(name: String) = captureScreenRoboImage(File(folder, "$name.png").path)

    @Test
    fun `turning off asks first`() {
        show(Samples.ready)
        tap("Connection to the other phone")
        shoot("dialog-turn-off-en-light")
        tap("Cancel")
        assertEquals(emptyList<String>(), done)
        tap("Connection to the other phone")
        tap("Turn off")
        assertEquals(listOf("turnOff"), done)
    }

    @Test
    fun `the check-up leads to the place where each thing is fixed`() {
        show(Samples.ready.copy(checkup = dev.simbridge.checkup.Checkup.items(dev.simbridge.checkup.CheckupFacts(linkEnabled = false, exempt = false))))
        tap("Check-up")
        rule.onNodeWithText("2 things need you.").assertIsDisplayed()
        tap("Turn on")
        assertEquals(listOf("turn on"), done)
        tap("See how")
        rule.onNodeWithText("When this phone sleeps.").assertIsDisplayed()
        back()
        back()
        rule.onNodeWithText("Everything is ready.").performScrollTo().assertIsDisplayed()
    }

    @Test
    fun `renewing the pairing is a question, and ends without one`() {
        show(Samples.ready.copy(recovery = Facts.Recovery(pairingExpires = true)))
        tap("Call audio")
        tap("Renew the pairing by itself")
        shoot("dialog-renew-en-light")
        tap("Cancel")
        assertEquals(emptyList<String>(), done)
        tap("Renew the pairing by itself")
        tap("Turn on")
        assertEquals(listOf("renew true"), done)
    }

    @Test
    fun `notifications and their codes are asked about before anything is read`() {
        val mirror = Mirror(apps = listOf(Mirror.App("a", "Sample Chat", false, false)))
        show(Samples.ready.copy(extras = Extras(mirror = mirror)))
        tap("Notifications on the other phone")
        tap("Show on my other phone")
        tap("Cancel")
        assertEquals(emptyList<String>(), done)
        tap("Show on my other phone")
        tap("Turn on")
        assertEquals(listOf("mirror true"), done)
    }

    @Test
    fun `the other phone may change settings only after a question`() {
        show(Samples.ready)
        tap("Controls from the other phone")
        tap("Let the other phone change settings")
        tap("Cancel")
        assertEquals(emptyList<String>(), done)
        tap("Let the other phone change settings")
        tap("Turn on")
        assertEquals(listOf("controls true"), done)
    }

    @Test
    fun `the other phone may read and delete only after a question`() {
        show(Samples.ready)
        tap("Reading and deleting")
        tap("Let the other phone mark messages read and delete them")
        tap("Cancel")
        assertEquals(emptyList<String>(), done)
        tap("Let the other phone mark messages read and delete them")
        tap("Turn on")
        tap("Let the other phone delete calls")
        tap("Turn on")
        assertEquals(listOf("messages true", "calls log true"), done)
    }

    @Test
    fun `codes of one app are a question of their own`() {
        show(Samples.ready.copy(extras = Extras(mirror = Mirror(true, true, listOf(Mirror.App("a", "Sample Chat", true, false))))))
        tap("Notifications on the other phone")
        tap("One-time codes of this app")
        assertEquals(emptyList<String>(), done)
        tap("Show codes")
        assertEquals(listOf("codes a true"), done)
    }

    @Test
    fun `a file is accepted by a button`() {
        show(Samples.ready.copy(link = Samples.ready.link.copy(files = Samples.transfers)))
        tap("Files")
        tap("Decline")
        assertEquals(listOf("answer false"), done)
    }

    @Test
    fun `before the hotspot takes Wi-Fi away the helper can be started`() {
        show(Samples.ready.copy(sharing = Facts.Sharing(mayDropWifi = true)))
        tap("Internet sharing")
        tap("Open Android's hotspot page")
        assertEquals(emptyList<String>(), done)
        tap("Start the helper")
        assertEquals(listOf("start"), done)
        tap("Open Android's hotspot page")
        assertEquals("asked once", listOf("start", "hotspot"), done)
    }

    @Test
    fun `unpairing asks first`() {
        show(Samples.ready)
        tap("Other phone")
        tap("Unpair")
        shoot("dialog-unpair-en-light")
        tap("Cancel")
        assertEquals(emptyList<String>(), done)
        back()
        rule.onNodeWithText("Everything is ready.").assertIsDisplayed()
    }

    @Test
    fun `battery is asked for on the page with the reason, and Home can be told not now`() {
        var facts by mutableStateOf(Samples.ready.copy(sleep = Facts.Sleep(BatteryState.NOT_ASKED)))
        rule.setContent { SimTheme(dark = false, moreContrast = false, still = true) { Shown(facts, true) } }
        tap("Not now")
        assertEquals(listOf("exempt later"), done)
        tap("See how")
        rule.onNodeWithText("A sleeping phone cannot pass on messages.", substring = true).assertIsDisplayed()
        assertEquals("the page asks nothing by itself", 1, done.size)
        tap("Allow…")
        assertEquals("exempt", done.last())
        facts = facts.copy(sleep = Facts.Sleep(BatteryState.ASKED))
        rule.waitForIdle()
        tap("Open settings")
        assertEquals("battery list", done.last())
        facts = facts.copy(sleep = Facts.Sleep(BatteryState.ASKED, restricted = true))
        rule.waitForIdle()
        tap("Open settings")
        assertEquals("app info", done.last())
        facts = facts.copy(sleep = Facts.Sleep())
        back()
        rule.onNodeWithText("Everything is ready.").assertIsDisplayed()
        tap("Permissions")
        tap("While this phone sleeps")
        rule.onNodeWithText("Allowed").assertIsDisplayed()
    }

    @Test
    fun `the history is read by its page and shared by its button`() {
        var facts by mutableStateOf(Samples.ready)
        rule.setContent { SimTheme(dark = false, moreContrast = false, still = true) { Shown(facts, true) } }
        tap("Other phone")
        tap("Connection history")
        assertEquals(listOf("read history"), done)
        rule.onNodeWithText("Share the history…").assertDoesNotExist()
        facts = facts.copy(history = Facts.History.Loaded(listOf(HistoryEntry(System.currentTimeMillis(), LinkEvent.SESSION_OPENED, TransportKind.TCP))))
        rule.waitForIdle()
        rule.onNodeWithText("Today").assertIsDisplayed()
        rule.onNodeWithText("Connected over Wi‑Fi", substring = true).assertIsDisplayed()
        tap("Share the history…")
        assertEquals(listOf("read history", "share history"), done)
        back()
        back()
        rule.onNodeWithText("Everything is ready.").assertIsDisplayed()
    }

    @Test
    fun `secure settings say what they do`() {
        show(Samples.ready.copy(callControl = false))
        tap("Call audio")
        tap("Change secure settings")
        shoot("dialog-secure-en-light")
        assertEquals(emptyList<String>(), done)
        tap("Allow")
        assertEquals(listOf("secure"), done)
        back()
        tap("Permissions")
        tap("Allow…")
        shoot("dialog-calls-en-light")
        tap("Allow")
        assertEquals(listOf("secure", "calls"), done)
    }

    @Test
    fun `after a restart, off is one tap and on asks`() {
        var facts by mutableStateOf(Samples.byItself)
        rule.setContent { SimTheme(dark = false, moreContrast = false, still = true) { Shown(facts, true) } }
        tap("Call audio")
        tap("Turn on Wireless debugging by itself")
        assertEquals(listOf("stop recovery"), done)
        facts = facts.copy(recovery = Facts.Recovery(allowed = false))
        rule.waitForIdle()
        tap("Turn on Wireless debugging by itself")
        assertEquals("not yet", 1, done.size)
        tap("Cancel")
        tap("Turn on Wireless debugging by itself")
        tap("Allow")
        assertEquals(listOf("stop recovery", "secure"), done)
    }

    @Test
    fun `everything of the old call audio screen can be reached`() {
        show(Samples.ready)
        tap("Call audio")
        tap("Restart")
        tap("Turn off")
        tap("Test the connection")
        tap("Technical details")
        shoot("technical-en-light")
        tap("Ask the helper for its status")
        assertEquals(listOf("restart", "stop", "test", "check"), done)
        tap("Set up call audio")
        rule.onNodeWithText("Call audio is ready.").assertExists()
        tap("Pair with the code")
        tap("I am ready for the code")
        assertEquals("pair adb", done.last())
        back()
        back()
        rule.onNodeWithText("Everything is ready.").assertIsDisplayed()
        // Nothing is left to go back to: the system leaves the app.
        assertTrue(!rule.activity.onBackPressedDispatcher.hasEnabledCallbacks())
    }

    @Test
    fun `the first start leads to the setup and back to home`() {
        show(Facts(phones = Facts.Phones.Loaded(emptyList())), welcomed = false)
        tap("Get started")
        rule.onNodeWithText("Four steps to set up.").assertIsDisplayed()
        back()
        rule.onNodeWithText("Switched off.").assertIsDisplayed()
    }
}
