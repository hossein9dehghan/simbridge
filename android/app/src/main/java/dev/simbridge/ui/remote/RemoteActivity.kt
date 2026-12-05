package dev.simbridge.ui.remote

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import kotlinx.coroutines.delay
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.simbridge.remote.Remote

/** The second phone's screens. Opened by LinkActivity, and by its own notifications, shortcuts and widget. */
class RemoteActivity : ComponentActivity() {
    private val remote by lazy { Remote.get(this) }
    private lateinit var controller: RemoteController
    private var wanted by mutableStateOf<Wanted?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        controller = RemoteController(this)
        controller.begin()
        // Not again after a change of the configuration.
        if (savedInstanceState == null) take(intent)
        setContent {
            RemoteTheme {
                val calls by remote.calls.state.collectAsState()
                // The clock of the call, only while there is one here.
                var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
                LaunchedEffect(calls.isHere) {
                    while (calls.isHere) {
                        now = System.currentTimeMillis()
                        delay(1_000)
                    }
                }
                Column(Modifier.fillMaxSize()) {
                    if (calls.isHere && calls.front != null) {
                        Box(Modifier.background(Green).windowInsetsPadding(WindowInsets.statusBars)) { CallBanner(calls, now) { CallActivity.show(this@RemoteActivity) } }
                    }
                    Box(Modifier.weight(1f).then(if (calls.isHere && calls.front != null) Modifier.consumeWindowInsets(WindowInsets.statusBars) else Modifier)) {
                        RemoteApp(
                            controller.facts, controller, controller, wanted, { wanted = null }, controller.say, { controller.say = null }, controller.asked, { controller.asked = null },
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        take(intent)
    }

    /** Only our own intents reach this activity: it is not exported. A number is looked at like one that was typed. */
    private fun take(intent: Intent) {
        // A shortcut of another phone than the one that is used now would open somebody else's conversation.
        val phone = intent.getStringExtra(PHONE)
        val thread = intent.getLongExtra(THREAD, 0)
        val write = intent.getStringExtra(WRITE)
        val tab = intent.getStringExtra(TAB)
        val setting = intent.getStringExtra(SETTING)?.takeIf { route -> RemoteSettings.entries.any { it.route == route } }
        wanted = when {
            thread != 0L && (phone == null || phone == remote.phone.value?.id || remote.phone.value == null) -> Wanted.Thread(thread)
            write != null -> Wanted.Write(write)
            tab == TAB_CALLS -> Wanted.Open(Tab.CALLS)
            tab == TAB_KEYPAD -> Wanted.Open(Tab.KEYPAD)
            tab == TAB_NEW -> Wanted.New
            setting != null -> Wanted.Setting(setting)
            else -> null
        }
        intent.getStringExtra(CALL)?.let(controller::call)
        intent.replaceExtras(Bundle())
    }

    override fun onStart() {
        super.onStart()
        controller.look()
        // Wanted from the first time the role was chosen until the user turns it off.
        if (Remote.isOn(this)) Remote.enable(this)
        remote.link.permissionsChanged()
        remote.setForeground(true)
        controller.shown(true)
    }

    override fun onStop() {
        controller.shown(false)
        remote.setForeground(false)
        super.onStop()
    }

    override fun onDestroy() {
        controller.end()
        super.onDestroy()
    }

    companion object {
        const val THREAD = "thread"
        const val PHONE = "phone"
        const val WRITE = "write"
        const val CALL = "call"
        const val TAB = "tab"
        const val TAB_CALLS = "calls"
        const val TAB_KEYPAD = "keypad"
        const val TAB_NEW = "new"
        const val SETTING = "setting"
    }
}
