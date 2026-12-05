package dev.simbridge.ui.remote

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.lifecycleScope
import dev.simbridge.remote.Remote
import dev.simbridge.remote.audio.CallAudioState
import dev.simbridge.remote.call.CallProblem
import dev.simbridge.remote.call.CallScreens
import dev.simbridge.remote.call.CallsState
import dev.simbridge.remote.call.LiveCall
import dev.simbridge.remote.call.SoundOutput
import dev.simbridge.remote.sync.PhoneSnapshot
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * The call screen of the second phone: over the lock screen for a call that rings, and for the call in progress. It is gone when no call is here any more, and
 * asks for the microphone at the first call that is answered or placed, after a word about why; without it the user can listen.
 */
class CallActivity : ComponentActivity() {
    private val remote by lazy { Remote.get(this) }
    private val calls get() = remote.calls
    private var trouble by mutableStateOf<CallProblem?>(null)
    private var choosesText by mutableStateOf(false)
    private var asksMicrophone by mutableStateOf(false)

    /** A call that this screen was opened to place: until it is there, or refused. */
    private var placing = false
    private var seen = false
    private var ear: PowerManager.WakeLock? = null

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        prefs.edit().putBoolean(ASKED, true).apply()
        // Android does not ask any more: only its settings can.
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO) && prefs.getBoolean(REFUSED, false)) openSettings()
        if (!granted) prefs.edit().putBoolean(REFUSED, true).apply()
        calls.visible()
        afterMicrophone?.invoke()
        afterMicrophone = null
    }
    private var afterMicrophone: (() -> Unit)? = null
    private val prefs get() = getSharedPreferences("simbridge_remote_calls", Context.MODE_PRIVATE)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(SystemBarStyle.dark(android.graphics.Color.TRANSPARENT), SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))
        super.onCreate(savedInstanceState)
        // Over the lock screen, and the screen comes on for a call that rings.
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION") // Android 8.0
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        ear = getSystemService(PowerManager::class.java).takeIf { it.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
            ?.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, "SimBridge:ear")?.apply { setReferenceCounted(false) }
        if (savedInstanceState == null) handle(intent)
        lifecycleScope.launch { calls.troubleFlow.collect { trouble = it } }
        lifecycleScope.launch { calls.state.collect(::follow) }
        setContent {
            val state by calls.state.collectAsState()
            val phone by remote.phone.collectAsState()
            val info by remember(phone) { phone?.info?.state ?: MutableStateFlow(PhoneSnapshot()) }.collectAsState()
            var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(Unit) {
                while (true) {
                    now = SystemClock.elapsedRealtime()
                    delay(1_000 - now % 1_000)
                }
            }
            CallScreen(
                CallUi(
                    state, now, { sub -> if (info.sims.size < 2) null else info.sims.firstOrNull { it.subscription == sub }?.let { it.carrier.ifEmpty { it.name } } },
                    info.soundProblem, calls.rejectTexts, trouble, openConversation != null, choosesText, asksMicrophone,
                ),
                Actions(),
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        val id = intent?.getStringExtra(CallScreens.CALL)
        when (intent?.action) {
            CallScreens.ANSWER -> if (id != null) withMicrophone { calls.answer(id, holding = true) }
            CallScreens.TEXT -> choosesText = true
            PLACE -> {
                val number = intent.getStringExtra(NUMBER) ?: return
                placing = true
                withMicrophone { calls.place(number, intent.getIntExtra(SIM, 0)) }
            }
        }
    }

    /** The call goes on at once; the question comes once, the first time, and only with the phone unlocked. */
    private fun withMicrophone(then: () -> Unit) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED || prefs.getBoolean(ASKED, false)) return then()
        then()
        val keyguard = getSystemService(KeyguardManager::class.java)
        if (keyguard.isKeyguardLocked) {
            keyguard.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    asksMicrophone = true
                }
            })
        } else {
            asksMicrophone = true
        }
    }

    private fun follow(state: CallsState) {
        if (state.front != null) {
            seen = true
            placing = false
        }
        // Over: shown a moment longer only for what the user should read.
        if (state.front == null && (seen || !placing) && trouble == null && !choosesText) finish()
        if (state.front == null && placing && trouble != null) placing = false
        val talking = state.talking
        val atEar = talking != null && state.audio is CallAudioState.Active && talking.call.state == LiveCall.State.ACTIVE && !talking.call.isHeldHere &&
            state.outputs.current?.kind.let { it == null || it == SoundOutput.Kind.EARPIECE }
        if (atEar) ear?.takeIf { !it.isHeld }?.acquire(EAR_MS) else ear?.takeIf { it.isHeld }?.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY)
        if (state.ringing != null && state.talking == null) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    /** The volume keys end the ringing, as with every call of this phone. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val ringing = calls.state.value.ringing
        if (ringing != null && calls.state.value.talking == null && (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            calls.silence(ringing.id)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun openSettings() = startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    private inner class Actions : CallActions {
        override fun answer(id: String, holding: Boolean) = withMicrophone { calls.answer(id, holding) }
        override fun end(id: String) = calls.end(id)
        override fun chooseText(on: Boolean) {
            choosesText = on
            if (!on) follow(calls.state.value)
        }

        override fun reject(id: String, text: String) = calls.reject(id, text)
        override fun mute(id: String, on: Boolean) = calls.setMuted(id, on)
        override fun tone(id: String, digit: Char) = calls.playTones(id, digit.toString())
        override fun hold(id: String, on: Boolean) = calls.setHeld(id, on)
        override fun swap() = calls.swap()
        override fun give(id: String) = calls.giveToPhone(id)
        override fun take(id: String) = withMicrophone { calls.takeHere(id) }
        override fun select(output: SoundOutput) = calls.select(output)
        override fun speaker(on: Boolean) = calls.setSpeaker(on)
        override fun message(number: String) {
            openConversation?.invoke(this@CallActivity, number)
        }

        override fun allowMicrophone(yes: Boolean) {
            asksMicrophone = false
            if (!yes) return prefs.edit().putBoolean(ASKED, true).apply()
            if (prefs.getBoolean(REFUSED, false) && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) openSettings() else microphone.launch(Manifest.permission.RECORD_AUDIO)
        }

        override fun dismissTrouble() {
            trouble = null
            follow(calls.state.value)
        }

        override fun hide() = finish()
    }

    override fun onStart() {
        super.onStart()
        remote.setForeground(true)
        calls.visible()
    }

    override fun onStop() {
        ear?.takeIf { it.isHeld }?.release()
        remote.setForeground(false)
        super.onStop()
    }

    companion object {
        private const val PLACE = "dev.simbridge.call.PLACE"
        private const val NUMBER = "number"
        private const val SIM = "sim"
        private const val ASKED = "microphone_asked"
        private const val REFUSED = "microphone_refused"
        private const val EAR_MS = 4 * 3_600_000L

        /** Set by the screens of messages: the "Message" button opens a conversation with this number. */
        @Volatile
        var openConversation: ((Context, String) -> Unit)? = null

        /** Places a call to [number] from any screen: asks for the microphone the first time, and shows the call. [sim]: 0 = the default one of the SIM phone. */
        fun place(context: Context, number: String, sim: Int = 0) =
            context.startActivity(Intent(PLACE).setClass(context, CallActivity::class.java).putExtra(NUMBER, number).putExtra(SIM, sim).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))

        /** Back to the call, from the banner. */
        fun show(context: Context) = context.startActivity(CallScreens.intent(context, CallScreens.SHOW, null))
    }
}
