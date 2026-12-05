package dev.simbridge

import android.app.Application
import android.content.Intent
import android.os.Build
import dev.simbridge.checkup.AndroidCheckup
import dev.simbridge.checkup.KeyWatch
import dev.simbridge.controls.AndroidControls
import dev.simbridge.link.LinkState
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.link.audio.CallAudioPort
import dev.simbridge.link.checkup.CheckupPort
import dev.simbridge.link.device.CallAudioState
import dev.simbridge.report.AndroidReport
import dev.simbridge.role.Role
import dev.simbridge.role.Roles
import dev.simbridge.rows.AndroidRowAccess
import dev.simbridge.server.AndroidSharing
import dev.simbridge.server.CallAudio
import dev.simbridge.server.ServerLink
import dev.simbridge.server.SoundLog
import dev.simbridge.server.Supervisor
import dev.simbridge.ui.model.AndroidExtras
import dev.simbridge.remote.CallDoor
import dev.simbridge.ui.remote.CallActivity
import dev.simbridge.ui.remote.CodeActivity
import dev.simbridge.ui.remote.RemoteActivity
import dev.simbridge.ui.remote.notify.PhoneExtras
import dev.simbridge.ui.remote.notify.RemoteNotifications
import dev.simbridge.vpn.AndroidVpnShare

/**
 * In the role of the SIM phone connects the two halves of the app: the link to the iPhone ([SimBridgeLink]) and the shell server ([ServerLink]).
 * Here and not in an activity, because an incoming SMS or the system may start the process without one.
 */
class SimBridgeApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (processName() != packageName) return // test processes of debug builds
        val roles = Roles(this)
        roles.begin()
        roles.role?.let(::begin)
    }

    /** Also when the role was chosen just now. */
    fun begin(role: Role) {
        when (role) {
            Role.SIM -> beginSim()
            // The connection begins with its service; here later parts join what they add (Remote.onPhone).
            Role.SECOND -> {
                RemoteNotifications.get(this)
                PhoneExtras.begin(this)
                CallDoor.calls = CallDoor.Calls { context, number, sim -> CallActivity.place(context, number, sim) }
                CallDoor.codes = CallDoor.Codes { context, code, sim -> CodeActivity.run(context, code, sim) }
                CallActivity.openConversation = { context, number ->
                    context.startActivity(
                        Intent(context, RemoteActivity::class.java)
                            .putExtra(RemoteActivity.WRITE, number)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    )
                }
            }
        }
    }

    private fun beginSim() {
        AndroidExtras.begin()
        val server = ServerLink.get(this)
        SimBridgeLink.callAudio = CallAudioState { CallAudio.unavailableReason(server.current, AndroidCheckup.versions) }
        SimBridgeLink.soundNumbers = SoundLog::out
        SimBridgeLink.callAudioPort = object : CallAudioPort {
            override fun open(callbacks: CallAudioPort.Callbacks) = server.openAudio(callbacks)
            override fun prepare() = server.prepareAudio()
            override fun take() = server.takeCall()
            override fun changed(active: Boolean) = server.callChanged(active)
            override fun over() = server.callOver()
            override fun ended() = server.dark.ended()
            override fun rings() = server.dark.rings()
            override fun ringsNoMore() = server.dark.ringsNoMore()
        }
        val sharing = AndroidSharing.get(this)
        sharing.onChanged = SimBridgeLink::onSharingChanged
        SimBridgeLink.sharing = sharing.ways
        AndroidVpnShare.get(this).onChanged = SimBridgeLink::onSharingChanged
        SimBridgeLink.checkup = CheckupPort { AndroidCheckup.report(this) }
        SimBridgeLink.soundTest = server.silence
        SimBridgeLink.report = AndroidReport.get(this)
        val controls = AndroidControls.get(this)
        controls.onChanged = SimBridgeLink::onControlsChanged
        SimBridgeLink.controls = controls.control
        val rows = AndroidRowAccess.get(this)
        rows.onChanged = SimBridgeLink::onRowsChanged
        SimBridgeLink.rows = rows.access
        KeyWatch.start(this)

        var told: String? = CallAudio.unavailableReason(server.current, AndroidCheckup.versions)
        server.listen { snapshot ->
            val now = CallAudio.unavailableReason(snapshot, AndroidCheckup.versions)
            if (now != told) {
                told = now
                SimBridgeLink.onCallAudioChanged()
            }
            SimBridgeLink.onCheckupChanged()
        }
        // The link's service may be running alone after the process was restarted. The shell server sees that the app is
        // active and keeps calling, so accept it.
        SimBridgeLink.listen { link ->
            if (link.phase == LinkState.Phase.ON && server.wanted && server.current.state == Supervisor.State.OFF) server.enable()
        }
    }

    /** `Application.getProcessName` is from Android 9; before, the kernel says it. */
    private fun processName(): String = if (Build.VERSION.SDK_INT >= 28) getProcessName() else try {
        java.io.File("/proc/self/cmdline").readBytes().takeWhile { it != 0.toByte() }.toByteArray().decodeToString()
    } catch (_: java.io.IOException) {
        packageName
    }
}
