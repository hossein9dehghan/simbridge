package dev.simbridge.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.role.Role
import dev.simbridge.role.RoleActivity
import dev.simbridge.role.Roles
import dev.simbridge.ui.model.AppController
import dev.simbridge.ui.remote.RemoteActivity
import dev.simbridge.ui.screens.App
import dev.simbridge.ui.theme.SimTheme

/** The app's screens. Pairing is a screen of its own ([PairActivity]). */
class LinkActivity : ComponentActivity() {
    internal lateinit var controller: AppController
        private set

    /** A page asked for from outside, until it is shown. */
    private var asked by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (passOn()) return
        controller = AppController(this)
        if (savedInstanceState == null) readPage(intent)
        setContent {
            SimTheme {
                App(
                    controller.facts, controller, asked, onAsked = { asked = null },
                    welcomed = controller.welcomed, onWelcomed = { controller.welcomed = true },
                )
            }
        }
    }

    /** The launcher's activity for both roles: these screens are the SIM phone's. */
    private fun passOn(): Boolean {
        val next = when (Roles(applicationContext).role) {
            Role.SIM -> return false
            Role.SECOND -> RemoteActivity::class.java
            null -> RoleActivity::class.java
        }
        startActivity(Intent(this, next))
        finish()
        return true
    }

    private val shown get() = ::controller.isInitialized

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        readPage(intent)
    }

    private fun readPage(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA_SOUND, false) == true) asked = Route.SOUND
        // From our notifications; anybody may open the launcher's activity, so only these pages, which change nothing by being shown.
        intent?.getStringExtra(EXTRA_PAGE)?.takeIf { it == Route.FILES || it == Route.RENEW }?.let { asked = it }
    }

    override fun onStart() {
        super.onStart()
        if (shown) controller.start()
    }

    override fun onResume() {
        super.onResume()
        if (shown) controller.resume()
    }

    override fun onStop() {
        if (shown) controller.stop()
        super.onStop()
    }

    private val screening = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { SimBridgeLink.onScreeningChanged() }

    /** Only from a button: Android's own question. */
    internal fun askScreening(question: Intent) = screening.launch(question)

    /** Only from a button ([AppController.ask]). */
    internal fun askAndroid(step: PermissionStep) = ask(step.permissions, step.requestCode)

    /** Only from the switch that says what it is for. */
    internal fun askToDeleteCalls() = ask(listOf(Manifest.permission.WRITE_CALL_LOG), DELETE_CALLS)

    private fun ask(permissions: List<String>, code: Int) = requestPermissions(permissions.toTypedArray(), code)

    @Deprecated("Android's own callback")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        @Suppress("DEPRECATION")
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == DELETE_CALLS && grantResults.isNotEmpty()) return controller.answeredDeleteCalls()
        val step = PermissionStep.ofRequest(requestCode) ?: return
        if (grantResults.isNotEmpty()) controller.answered(step) // else it was interrupted: not an answer
    }

    internal companion object {
        private const val DELETE_CALLS = 90
        const val EXTRA_SOUND = "call_audio"

        /** A [Route]; the same word as in the link's notifications. */
        const val EXTRA_PAGE = "dev.simbridge.page"
    }
}

/** The pages of [LinkActivity]. */
internal object Route {
    const val HOME = "home"
    const val SETUP = "setup"
    const val PERMISSIONS = "permissions"
    const val IPHONES = "iphones"
    const val SOUND = "sound"
    const val SHARING = "sharing"
    const val CHECKUP = "checkup"
    const val SLEEP = "sleep"
    const val HISTORY = "history"
    const val GUIDE = "guide"
    const val ABOUT = "about"
    const val FILES = "files"
    const val MIRROR = "mirror"
    const val RULES = "rules"
    const val CONTROLS = "controls"
    const val ROWS = "rows"
    const val PRIVACY = "privacy"
    const val SOUND_TEST = "sound_test"
    const val REPORT = "report"

    /** The guide, at the step that pairs the helper again. */
    const val RENEW = "renew"
    const val LICENCE = "licence:"
}
