package dev.simbridge.remote.call

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.content.pm.PackageManager
import android.annotation.TargetApi
import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.OutcomeReceiver
import android.telecom.CallAudioState
import android.telecom.CallEndpoint
import android.telecom.CallEndpointException
import android.telecom.Connection
import android.telecom.ConnectionRequest
import android.telecom.ConnectionService
import android.telecom.DisconnectCause
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import dev.simbridge.remote.R
import dev.simbridge.remote.link.Loop

/**
 * Android's Telecom, with the calls as self-managed ones: headsets, cars and watches control them, and Telecom puts them on hold for a call of the phone itself.
 * Telecom lives on the main thread; the events go to the loop. No call is written into this phone's own call history.
 */
internal class TelecomSystem(private val context: Context, private val loop: Loop, private val rings: RingView) : CallSystem {
    /** What the user sees of a call that rings. On the main thread. */
    interface RingView {
        /** Show and ring. Again: another number or name. */
        fun show(id: String, number: String, name: String?)
        fun silence(id: String)
        fun hide(id: String)
    }

    private class Call(val id: String, var number: String, var name: String?, val isIncoming: Boolean, var state: ShownState) {
        var connection: SimConnection? = null

        /** Telecom said that it may ring. */
        var isRinging = false
    }

    override lateinit var events: CallSystem.Events
    private val main = Handler(Looper.getMainLooper())
    private val telecom: TelecomManager? = context.getSystemService(TelecomManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private val handle = account(context)
    private val calls = LinkedHashMap<String, Call>()
    private var isRegistered = false

    /** Another app's calls have the sound. */
    private var isFocusLost = false
    private var isSound = false
    private var isModeOurs = false
    private val watch = OtherCallWatch()
    private var isWatching = false
    private var isMuted = false
    private var endpoints = emptyList<CallEndpoint>()

    init {
        current = this
    }

    private fun tell(event: CallSystem.Events.() -> Unit) = loop.post { events.event() }

    // ------------------------------------------------------------ CallSystem, from the loop

    override fun ring(id: String, number: String, name: String?) = onMain {
        add(Call(id, number, name, true, ShownState.RINGING)) { telecom!!.addNewIncomingCall(handle, extras(id)) }
    }

    @SuppressLint("MissingPermission") // MANAGE_OWN_CALLS is enough for a self-managed account
    override fun start(id: String, number: String, name: String?) = onMain {
        add(Call(id, number, name, false, ShownState.DIALING)) {
            val extras = Bundle()
            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            extras.putBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS, extras(id))
            telecom!!.placeCall(address(number) ?: Uri.fromParts(PhoneAccount.SCHEME_TEL, "", null), extras)
        }
    }

    override fun update(id: String, number: String, name: String?) = onMain {
        val call = calls[id] ?: return@onMain
        call.number = number
        call.name = name
        call.connection?.describe(number, name)
        if (call.state == ShownState.RINGING && call.isRinging) rings.show(id, number, name)
    }

    override fun show(id: String, state: ShownState) = onMain {
        val call = calls[id] ?: return@onMain
        call.state = state
        if (state != ShownState.RINGING) rings.hide(id)
        call.connection?.let { apply(it, state) }
        soundChanged()
    }

    override fun end(id: String, why: CallEnd) = onMain {
        val call = calls.remove(id) ?: return@onMain
        rings.hide(id)
        call.connection?.let { finish(it, why) }
        soundChanged()
    }

    override fun select(output: SoundOutput) = onMain { front()?.select(output) }

    // ------------------------------------------------------------ on the main thread

    private fun onMain(body: () -> Unit) {
        main.post(body)
    }

    private fun extras(id: String) = Bundle().apply { putString(ID, id) }

    private fun add(call: Call, ask: () -> Unit) {
        calls[call.id] = call
        try {
            register()
            ask()
            watchOthers()
        } catch (_: RuntimeException) {
            // No Telecom here, or Android refuses (SecurityException, IllegalStateException).
            calls.remove(call.id)
            tell { onRefused(call.id) }
        }
    }

    private fun register() {
        if (isRegistered) return
        checkNotNull(telecom).registerPhoneAccount(
            PhoneAccount.builder(handle, context.getString(R.string.simbridge_remote_account)).setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
                .setSupportedUriSchemes(listOf(PhoneAccount.SCHEME_TEL))
                // Cars and watches show and control them.
                .setExtras(Bundle().apply { if (Build.VERSION.SDK_INT >= 31) putBoolean(PhoneAccount.EXTRA_ADD_SELF_MANAGED_CALLS_TO_INCALLSERVICE, true) })
                .build(),
        )
        isRegistered = true
    }

    private fun address(number: String): Uri? = if (number.isEmpty()) null else Uri.fromParts(PhoneAccount.SCHEME_TEL, number, null)

    private fun SimConnection.describe(number: String, name: String?) {
        setAddress(address(number), if (number.isEmpty()) TelecomManager.PRESENTATION_UNKNOWN else TelecomManager.PRESENTATION_ALLOWED)
        setCallerDisplayName(name.orEmpty(), if (name == null) TelecomManager.PRESENTATION_UNKNOWN else TelecomManager.PRESENTATION_ALLOWED)
    }

    private fun apply(connection: SimConnection, state: ShownState) {
        when (state) {
            ShownState.RINGING -> connection.setRinging()
            ShownState.DIALING -> connection.setDialing()
            ShownState.ACTIVE -> connection.setActive()
            ShownState.HOLDING -> connection.setOnHold()
        }
    }

    private fun finish(connection: SimConnection, why: CallEnd) {
        val code = when (why) {
            CallEnd.LOCAL -> if (connection.state == Connection.STATE_RINGING) DisconnectCause.REJECTED else DisconnectCause.LOCAL
            CallEnd.FAILED -> DisconnectCause.ERROR
            CallEnd.REMOTE -> DisconnectCause.REMOTE
            CallEnd.UNANSWERED -> DisconnectCause.MISSED
            CallEnd.ANSWERED_ELSEWHERE -> DisconnectCause.ANSWERED_ELSEWHERE
            CallEnd.DECLINED_ELSEWHERE -> DisconnectCause.REJECTED
        }
        connection.setDisconnected(DisconnectCause(code))
        connection.destroy()
    }

    /** Telecom is ready for one of our calls. */
    private fun created(service: ConnectionService, request: ConnectionRequest?, isIncoming: Boolean): Connection {
        val id = request?.extras?.let { it.getString(ID) ?: it.getBundle(TelecomManager.EXTRA_INCOMING_CALL_EXTRAS)?.getString(ID) ?: it.getBundle(TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS)?.getString(ID) }
        // Some Android versions do not pass the extras on.
        val call = calls[id] ?: calls.values.lastOrNull { id == null && it.connection == null && it.isIncoming == isIncoming }
            ?: return Connection.createFailedConnection(DisconnectCause(DisconnectCause.CANCELED)) // over already
        val connection = SimConnection(call.id)
        call.connection = connection
        connection.setConnectionProperties(Connection.PROPERTY_SELF_MANAGED)
        // Without these Telecom ends our call when the phone has one of its own. A call that the SIM phone cannot hold only has no sound here then.
        connection.setConnectionCapabilities(Connection.CAPABILITY_HOLD or Connection.CAPABILITY_SUPPORT_HOLD or Connection.CAPABILITY_MUTE)
        connection.setAudioModeIsVoip(true)
        connection.describe(call.number, call.name)
        this.service = service
        isFocusLost = false
        if (isIncoming) connection.setRinging() else apply(connection, call.state)
        tell { onStarted(call.id) }
        soundChanged()
        return connection
    }

    private fun failed(request: ConnectionRequest?, isIncoming: Boolean) {
        val id = request?.extras?.getString(ID) ?: calls.values.lastOrNull { it.connection == null && it.isIncoming == isIncoming }?.id ?: return
        if (calls.remove(id) == null) return
        rings.hide(id)
        tell { onRefused(id) }
    }

    private var service: ConnectionService? = null

    private fun focus(lost: Boolean) {
        isFocusLost = lost
        soundChanged()
        if (lost && Build.VERSION.SDK_INT >= 28) service?.connectionServiceFocusReleased()
    }

    /** Our sound runs exactly while Telecom says that one of our calls talks, or is dialled. */
    private fun soundChanged() {
        val wanted = !isFocusLost && calls.values.any { it.connection != null && (it.state == ShownState.ACTIVE || it.state == ShownState.DIALING) }
        if (wanted == isSound) return
        isSound = wanted
        if (wanted) {
            main.postDelayed(::ensureMode, MODE_MS)
        } else if (isModeOurs) {
            isModeOurs = false
            audio.mode = AudioManager.MODE_NORMAL
        }
        tell { onSound(wanted) }
        if (wanted) outputsChanged()
    }

    /** Telecom sets the mode for a call of this kind. Where it does not, echo cancellation and the earpiece need it all the same. */
    private fun ensureMode() {
        if (!isSound || audio.mode != AudioManager.MODE_NORMAL) return
        isModeOurs = true
        audio.mode = AudioManager.MODE_IN_COMMUNICATION
    }

    private fun watchOthers() {
        if (isWatching) return
        isWatching = true
        main.postDelayed(::look, LOOK_MS)
    }

    private fun look() {
        if (calls.isEmpty()) {
            isWatching = false
            watch.reset()
            tell { onOtherCall(false) }
            return
        }
        val mode = when (audio.mode) {
            AudioManager.MODE_NORMAL -> OtherCallWatch.Mode.NORMAL
            AudioManager.MODE_RINGTONE -> OtherCallWatch.Mode.RINGTONE
            AudioManager.MODE_IN_COMMUNICATION -> OtherCallWatch.Mode.IN_COMMUNICATION
            AudioManager.MODE_IN_CALL -> OtherCallWatch.Mode.IN_CALL
            else -> OtherCallWatch.Mode.NORMAL
        }
        watch.look(mode, isSound, calls.values.any { it.state == ShownState.RINGING })?.let { there -> tell { onOtherCall(there) } }
        main.postDelayed(::look, LOOK_MS)
    }

    // ------------------------------------------------------------ where it is heard

    /** The call that decides about the sound. */
    private fun front(): SimConnection? = (calls.values.firstOrNull { it.state == ShownState.ACTIVE || it.state == ShownState.DIALING } ?: calls.values.firstOrNull())?.connection

    private fun outputsChanged() {
        front()?.outputs()?.let { outputs -> tell { onOutputs(outputs) } }
    }

    private fun muteChanged(muted: Boolean) {
        if (muted == isMuted) return
        isMuted = muted
        tell { onMute(muted) }
    }

    /** One call. Telecom calls back on the main thread. */
    private inner class SimConnection(val id: String) : Connection() {
        override fun onShowIncomingCallUi() {
            val call = calls[id] ?: return
            if (call.state != ShownState.RINGING) return
            call.isRinging = true
            rings.show(id, call.number, call.name)
        }

        override fun onSilence() {
            rings.silence(id)
            tell { onSilence(id) }
        }

        override fun onAnswer() = tell { onAnswer(id) }
        override fun onAnswer(videoState: Int) = onAnswer()
        override fun onReject() = tell { onEnd(id) }
        override fun onReject(rejectReason: Int) = onReject()
        override fun onReject(replyMessage: String?) = onReject()
        override fun onDisconnect() = tell { onEnd(id) }
        override fun onAbort() = tell { onEnd(id) }
        override fun onHold() = tell { onHold(id, true) }
        override fun onUnhold() = tell { onHold(id, false) }
        override fun onPlayDtmfTone(c: Char) = tell { onTones(id, c.toString()) }

        @Deprecated("Deprecated in Java")
        override fun onCallAudioStateChanged(state: CallAudioState?) {
            if (Build.VERSION.SDK_INT >= 34 || state == null) return
            muteChanged(state.isMuted)
            outputsChanged()
        }

        @TargetApi(34)
        override fun onCallEndpointChanged(callEndpoint: CallEndpoint) = outputsChanged()

        @TargetApi(34)
        override fun onAvailableCallEndpointsChanged(availableEndpoints: List<CallEndpoint>) {
            endpoints = availableEndpoints
            outputsChanged()
        }

        @TargetApi(34)
        override fun onMuteStateChanged(isMuted: Boolean) = muteChanged(isMuted)

        fun outputs(): SoundOutputs = if (Build.VERSION.SDK_INT >= 34) endpointOutputs() else stateOutputs()

        @TargetApi(34)
        private fun endpointOutputs(): SoundOutputs {
            fun output(e: CallEndpoint): SoundOutput {
                val kind = when (e.endpointType) {
                    CallEndpoint.TYPE_EARPIECE -> SoundOutput.Kind.EARPIECE
                    CallEndpoint.TYPE_SPEAKER -> SoundOutput.Kind.SPEAKER
                    CallEndpoint.TYPE_BLUETOOTH -> SoundOutput.Kind.BLUETOOTH
                    CallEndpoint.TYPE_WIRED_HEADSET -> SoundOutput.Kind.WIRED
                    else -> SoundOutput.Kind.OTHER
                }
                return SoundOutput(e.identifier.toString(), kind, if (kind == SoundOutput.Kind.BLUETOOTH || kind == SoundOutput.Kind.OTHER) e.endpointName.toString() else "")
            }
            return SoundOutputs(endpoints.map(::output).sortedBy { it.kind.ordinal }, currentCallEndpoint?.let(::output))
        }

        @Suppress("DEPRECATION")
        private fun stateOutputs(): SoundOutputs {
            val state = callAudioState ?: return SoundOutputs()
            val all = ArrayList<SoundOutput>()
            for ((route, kind) in ROUTES) if (state.supportedRouteMask and route != 0) all += SoundOutput(kind.name, kind)
            val headsets = if (state.supportedRouteMask and CallAudioState.ROUTE_BLUETOOTH == 0) emptyList() else {
                // Android 8 does not tell which headsets: one entry for "Bluetooth".
                val devices = if (Build.VERSION.SDK_INT >= 28) state.supportedBluetoothDevices.map { SoundOutput(it.address, SoundOutput.Kind.BLUETOOTH, name(it)) } else emptyList()
                devices.ifEmpty { listOf(SoundOutput("", SoundOutput.Kind.BLUETOOTH)) }
            }
            all += headsets
            val current = when (state.route) {
                CallAudioState.ROUTE_BLUETOOTH -> headsets.firstOrNull { Build.VERSION.SDK_INT >= 28 && it.id == state.activeBluetoothDevice?.address } ?: headsets.firstOrNull()
                else -> all.firstOrNull { it.id == ROUTES.firstOrNull { (route, _) -> route == state.route }?.second?.name }
            }
            return SoundOutputs(all.sortedBy { it.kind.ordinal }, current)
        }

        /** Names need a permission from Android 12 on; without it the headset has none. */
        @SuppressLint("MissingPermission") // looked at first
        private fun name(device: BluetoothDevice): String = try {
            if (Build.VERSION.SDK_INT >= 31 && context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) ""
            else (if (Build.VERSION.SDK_INT >= 30) device.alias else null) ?: device.name.orEmpty()
        } catch (_: SecurityException) {
            ""
        }

        @Suppress("DEPRECATION")
        fun select(output: SoundOutput) {
            if (Build.VERSION.SDK_INT >= 34) {
                val wanted = endpoints.firstOrNull { it.identifier.toString() == output.id } ?: return
                requestCallEndpointChange(wanted, context.mainExecutor, object : OutcomeReceiver<Void, CallEndpointException> {
                    override fun onResult(result: Void?) = outputsChanged()
                    override fun onError(error: CallEndpointException) = outputsChanged()
                })
                return
            }
            if (output.kind != SoundOutput.Kind.BLUETOOTH) return setAudioRoute(ROUTES.first { it.second == output.kind }.first)
            val device = if (Build.VERSION.SDK_INT < 28) null else callAudioState?.supportedBluetoothDevices?.firstOrNull { it.address == output.id }
            if (device != null && Build.VERSION.SDK_INT >= 28) requestBluetoothAudio(device) else setAudioRoute(CallAudioState.ROUTE_BLUETOOTH)
        }
    }

    companion object {
        private const val ID = "dev.simbridge.remote.call"
        private const val ACCOUNT = "simbridge"
        private const val MODE_MS = 600L
        private const val LOOK_MS = 500L
        private val ROUTES = listOf(
            CallAudioState.ROUTE_EARPIECE to SoundOutput.Kind.EARPIECE, CallAudioState.ROUTE_SPEAKER to SoundOutput.Kind.SPEAKER, CallAudioState.ROUTE_WIRED_HEADSET to SoundOutput.Kind.WIRED,
        )

        @SuppressLint("StaticFieldLeak") // holds the application context only
        private var current: TelecomSystem? = null

        private fun account(context: Context) = PhoneAccountHandle(ComponentName(context, SimConnectionService::class.java), ACCOUNT)

        /** The role is another one now. */
        fun forget(context: Context) {
            try {
                context.getSystemService(TelecomManager::class.java)?.unregisterPhoneAccount(account(context))
            } catch (_: RuntimeException) {
                // Android removes it when the service is gone.
            }
        }

        private fun gone() = Connection.createFailedConnection(DisconnectCause(DisconnectCause.ERROR))
        internal fun created(service: ConnectionService, request: ConnectionRequest?, isIncoming: Boolean): Connection = current?.created(service, request, isIncoming) ?: gone()
        internal fun failed(request: ConnectionRequest?, isIncoming: Boolean) = current?.failed(request, isIncoming) ?: Unit
        internal fun focus(lost: Boolean) = current?.focus(lost) ?: Unit
    }
}

/** Bound by Telecom only (its permission). */
class SimConnectionService : ConnectionService() {
    override fun onCreateIncomingConnection(account: PhoneAccountHandle?, request: ConnectionRequest?): Connection = TelecomSystem.created(this, request, isIncoming = true)
    override fun onCreateOutgoingConnection(account: PhoneAccountHandle?, request: ConnectionRequest?): Connection = TelecomSystem.created(this, request, isIncoming = false)
    override fun onCreateIncomingConnectionFailed(account: PhoneAccountHandle?, request: ConnectionRequest?) = TelecomSystem.failed(request, isIncoming = true)
    override fun onCreateOutgoingConnectionFailed(account: PhoneAccountHandle?, request: ConnectionRequest?) = TelecomSystem.failed(request, isIncoming = false)

    /** Another app's call has the sound now. */
    override fun onConnectionServiceFocusLost() = TelecomSystem.focus(lost = true)
    override fun onConnectionServiceFocusGained() = TelecomSystem.focus(lost = false)
}
