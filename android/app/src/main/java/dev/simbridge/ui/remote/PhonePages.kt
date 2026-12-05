package dev.simbridge.ui.remote

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.remote.sync.Checkup
import dev.simbridge.remote.sync.FileTransfer
import dev.simbridge.remote.sync.InternetSharing
import dev.simbridge.remote.sync.MirroredNotifications
import dev.simbridge.remote.sync.PhoneControls
import dev.simbridge.remote.sync.PhoneControls.Control
import dev.simbridge.remote.sync.PhoneRinger
import dev.simbridge.remote.sync.RequestProblem
import dev.simbridge.remote.sync.WifiCode
import dev.simbridge.ui.QrCode
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.IconTile
import dev.simbridge.ui.components.Mono
import dev.simbridge.ui.components.PillButton
import dev.simbridge.ui.components.PlainButton
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.components.SwitchEntry
import dev.simbridge.ui.theme.Sim
import kotlinx.coroutines.delay

// The pages of the SIM phone itself (N-53.9): controls, internet sharing, ringing, check-up, files, its notifications here, backup.

/** Asks the phone while it is looked at. */
@Composable
private fun SettingsScope.Looking(page: Looked) = DisposableEffect(page) {
    actions.looked(page, true)
    onDispose { actions.looked(page, false) }
}

/** The clock, once a second, for countdowns. */
@Composable
private fun ticking(on: Boolean): Long {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(on) {
        while (on) {
            now = System.currentTimeMillis()
            delay(1_000)
        }
    }
    return now
}

/** What stands in the way of a request, in words. */
@Composable
private fun requestText(problem: RequestProblem): String = stringResource(
    when (problem) {
        RequestProblem.NOT_CONNECTED -> R.string.r_req_not_connected
        RequestProblem.NO_ANSWER -> R.string.r_req_no_answer
        RequestProblem.NOT_ALLOWED -> R.string.r_req_not_allowed
        RequestProblem.BUSY -> R.string.r_req_busy
        RequestProblem.NEEDS_UPDATE -> R.string.r_needs_update
        RequestProblem.INVALID, RequestProblem.NOT_FOUND, RequestProblem.FAILED -> R.string.r_req_failed
    },
)

/** A switch that can be held back, with what it is doing in words. */
@Composable
private fun ControlSwitch(title: String, glyph: ImageVector, detail: String?, on: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val colors = Sim.colors
    Row(
        Modifier.fillMaxWidth().toggleable(on, enabled, Role.Switch, onChange).heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(glyph)
        Spacer(Modifier.size(14.dp))
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = if (enabled) colors.text else colors.textTertiary, style = MaterialTheme.typography.bodyLarge)
            if (detail != null) Text(detail, Modifier.padding(top = 2.dp), colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        }
        Switch(
            on, null, enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White, checkedTrackColor = colors.switchOn, checkedBorderColor = colors.switchOn,
                uncheckedThumbColor = colors.textTertiary, uncheckedTrackColor = colors.surfaceMuted, uncheckedBorderColor = colors.textTertiary,
            ),
        )
    }
}

// ------------------------------------------------------------ controls

@Composable
internal fun controlTitle(control: Control): String = stringResource(
    when (control) {
        Control.AIRPLANE_MODE -> R.string.r_ctl_airplane
        Control.REFRESH_NETWORK -> R.string.r_ctl_refresh
        Control.MOBILE_DATA -> R.string.r_ctl_data
        Control.DATA_SIM -> R.string.r_ctl_data_sim
        Control.DATA_ROAMING -> R.string.r_ctl_roaming
        Control.WIFI -> R.string.r_ctl_wifi
        Control.DO_NOT_DISTURB -> R.string.r_ctl_dnd
        Control.SOUND_MODE -> R.string.r_ctl_sound_mode
        Control.RING_VOLUME -> R.string.r_ctl_volume
        Control.FLASHLIGHT -> R.string.r_ctl_flashlight
        Control.BATTERY_SAVER -> R.string.r_ctl_saver
        Control.LOCATION -> R.string.r_ctl_location
        Control.SCREEN -> R.string.r_ctl_screen
        Control.MEDIA -> R.string.r_ctl_media
        Control.RESTART -> R.string.r_ctl_restart
        Control.NETWORK_MODE_1 -> R.string.r_ctl_network_1
        Control.NETWORK_MODE_2 -> R.string.r_ctl_network_2
    },
)

@Composable
private fun reasonText(reason: PhoneControls.Reason): String = stringResource(
    when (reason) {
        PhoneControls.Reason.NEEDS_HELPER -> R.string.r_ctl_needs_helper
        PhoneControls.Reason.NOT_ON_THIS_PHONE -> R.string.r_ctl_not_there
        PhoneControls.Reason.IN_A_CALL -> R.string.r_ctl_in_call
        PhoneControls.Reason.NOT_ALLOWED -> R.string.r_ctl_not_allowed
        PhoneControls.Reason.NEEDS_BLUETOOTH -> R.string.r_ctl_needs_bluetooth
        PhoneControls.Reason.NEEDS_USB_DEBUGGING -> R.string.r_ctl_needs_usb
        PhoneControls.Reason.CHARGING -> R.string.r_ctl_charging
        PhoneControls.Reason.FAILED -> R.string.r_ctl_failed
        PhoneControls.Reason.UNDONE -> R.string.r_ctl_undone
        PhoneControls.Reason.NO_SERVICE -> R.string.r_ctl_no_service
        PhoneControls.Reason.OTHER -> R.string.r_ctl_other
    },
)

/** Why it cannot be changed, how the last wish ended, or that it is under way. */
@Composable
private fun controlDetail(state: PhoneControls.State, control: Control): String? {
    val problem = state.problems[control]
    return when {
        state.isBusy(control) -> stringResource(R.string.r_ctl_working)
        problem?.reason != null -> reasonText(problem.reason!!)
        problem?.request != null -> requestText(problem.request!!)
        else -> state.obstacle(control)?.let { reasonText(it) }
    }
}

@Composable
internal fun SettingsScope.ControlsPage() = Sheet(R.string.r_controls) {
    Looking(Looked.CONTROLS)
    val c = facts.controls
    when {
        c.needsUpdate -> return@Sheet Body(stringResource(R.string.r_needs_update))
        c.access == PhoneControls.Access.SWITCHED_OFF -> return@Sheet NoteCard(stringResource(R.string.r_ctl_off), stringResource(R.string.r_ctl_off_text))
        c.access == PhoneControls.Access.UNKNOWN -> return@Sheet Body(c.problem?.let { requestText(it) } ?: stringResource(if (facts.connected) R.string.r_asking else R.string.r_req_not_connected))
    }
    val now = ticking(c.undoInS != null)
    var undoSince by remember { mutableLongStateOf(0L) }
    LaunchedEffect(c.undoInS) { undoSince = System.currentTimeMillis() }
    c.undoInS?.let { seconds ->
        val left = maxOf(0, seconds - ((now - undoSince) / 1000).toInt())
        NoteCard(stringResource(R.string.r_ctl_undo), pluralStringResource(R.plurals.r_ctl_undo_text, left, left))
    }
    var restarting by rememberSaveable { mutableStateOf(0) }

    @Composable
    fun switch(control: Control, glyph: ImageVector) {
        if (!c.has(control)) return
        ControlSwitch(controlTitle(control), glyph, controlDetail(c, control), c.isOn(control), c.obstacle(control) == null && !c.isBusy(control)) { actions.control(control, if (it) 1 else 0) }
        RowDivider()
    }

    SectionTitle(stringResource(R.string.r_ctl_network))
    Group {
        switch(Control.AIRPLANE_MODE, Glyphs.Power)
        switch(Control.MOBILE_DATA, Glyphs.Sim)
        switch(Control.DATA_ROAMING, Glyphs.Globe)
        switch(Control.WIFI, Glyphs.Wifi)
        if (c.has(Control.REFRESH_NETWORK)) Entry(
            controlTitle(Control.REFRESH_NETWORK), Glyphs.Refresh, detail = controlDetail(c, Control.REFRESH_NETWORK) ?: stringResource(R.string.r_ctl_refresh_text), chevron = false,
            onClick = { if (c.obstacle(Control.REFRESH_NETWORK) == null && !c.isBusy(Control.REFRESH_NETWORK) && !c.isOn(Control.AIRPLANE_MODE)) actions.control(Control.REFRESH_NETWORK, 1) },
        )
    }
    if (c.has(Control.DATA_SIM) && facts.info.sims.size > 1) {
        SectionTitle(controlTitle(Control.DATA_SIM))
        Group {
            facts.info.sims.forEachIndexed { i, sim ->
                if (i > 0) RowDivider(16.dp)
                Choice(sim.name.ifEmpty { sim.carrier.ifEmpty { stringResource(R.string.r_sim_n, i + 1) } }, c.value(Control.DATA_SIM) == sim.subscription) {
                    if (c.obstacle(Control.DATA_SIM) == null) actions.control(Control.DATA_SIM, sim.subscription)
                }
            }
        }
        controlDetail(c, Control.DATA_SIM)?.let { Footnote(it) }
    }
    for (control in listOf(Control.NETWORK_MODE_1, Control.NETWORK_MODE_2)) {
        val item = c.items[control]
        if (!c.has(control) || item == null || item.options.size < 2) continue
        SectionTitle(controlTitle(control))
        Group {
            item.options.forEachIndexed { i, option ->
                if (i > 0) RowDivider(16.dp)
                Choice(stringResource(R.string.r_ctl_generation, option), c.value(control) == option) { if (c.obstacle(control) == null) actions.control(control, option) }
            }
        }
        Footnote(controlDetail(c, control) ?: stringResource(R.string.r_ctl_network_text))
    }

    SectionTitle(stringResource(R.string.r_ctl_sounds))
    Group {
        switch(Control.DO_NOT_DISTURB, Glyphs.Moon)
        if (c.has(Control.SOUND_MODE)) {
            listOf(2 to R.string.r_ctl_ring, 1 to R.string.r_ctl_vibrate, 0 to R.string.r_ctl_silent).forEachIndexed { i, (value, text) ->
                if (i > 0) RowDivider(16.dp)
                Choice(stringResource(text), c.value(Control.SOUND_MODE) == value) { if (c.obstacle(Control.SOUND_MODE) == null) actions.control(Control.SOUND_MODE, value) }
            }
            RowDivider()
        }
        val volume = c.items[Control.RING_VOLUME]
        if (c.has(Control.RING_VOLUME) && volume != null && volume.most > 0) {
            var moving by remember { mutableFloatStateOf(-1f) }
            val shown = if (moving >= 0) moving else (c.value(Control.RING_VOLUME) ?: 0).toFloat()
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(controlTitle(Control.RING_VOLUME), color = Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
                val words = stringResource(R.string.r_ctl_volume_value, shown.toInt(), volume.most)
                Slider(
                    shown, { moving = it }, Modifier.semantics { stateDescription = words }, enabled = c.obstacle(Control.RING_VOLUME) == null, valueRange = 0f..volume.most.toFloat(),
                    steps = maxOf(0, volume.most - 1),
                    // Sent when the finger has left the slider.
                    onValueChangeFinished = {
                        if (moving >= 1) actions.control(Control.RING_VOLUME, moving.toInt())
                        moving = -1f
                    },
                )
                controlDetail(c, Control.RING_VOLUME)?.let { Text(it, color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium) }
            }
        }
    }

    SectionTitle(stringResource(R.string.r_ctl_phone))
    Group {
        switch(Control.FLASHLIGHT, Glyphs.Info)
        switch(Control.BATTERY_SAVER, Glyphs.Power)
        switch(Control.LOCATION, Glyphs.Globe)
        if (c.has(Control.SCREEN)) {
            Entry(controlTitle(Control.SCREEN), Glyphs.Lock, detail = controlDetail(c, Control.SCREEN) ?: stringResource(R.string.r_ctl_screen_text), chevron = false) {
                if (c.obstacle(Control.SCREEN) == null) actions.control(Control.SCREEN, 0)
            }
            RowDivider()
        }
        if (c.has(Control.MEDIA)) {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(controlTitle(Control.MEDIA), color = Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
                Row(Modifier.padding(top = 8.dp), Arrangement.spacedBy(8.dp)) {
                    PillButton(stringResource(R.string.r_ctl_previous), primary = false) { actions.control(Control.MEDIA, 3) }
                    PillButton(stringResource(if (c.value(Control.MEDIA) == 1) R.string.r_ctl_pause else R.string.r_ctl_play)) { actions.control(Control.MEDIA, 1) }
                    PillButton(stringResource(R.string.r_ctl_next), primary = false) { actions.control(Control.MEDIA, 2) }
                }
            }
            RowDivider()
        }
        if (c.has(Control.RESTART)) Entry(
            controlTitle(Control.RESTART), Glyphs.Refresh, detail = controlDetail(c, Control.RESTART), chevron = false,
            onClick = { if (c.obstacle(Control.RESTART) == null && !c.isBusy(Control.RESTART)) restarting = 1 },
        )
    }
    Footnote(stringResource(R.string.r_ctl_text))
    // The iPhone asks twice.
    if (restarting == 1) Confirmation(
        stringResource(R.string.r_ctl_restart_question), stringResource(R.string.r_ctl_restart_text), stringResource(R.string.r_ctl_restart_go), danger = true,
        onConfirm = { restarting = 2 }, onDismiss = { if (restarting == 1) restarting = 0 },
    )
    if (restarting == 2) Confirmation(
        stringResource(R.string.r_ctl_restart_sure), stringResource(R.string.r_ctl_restart_after), stringResource(R.string.r_ctl_restart), danger = true,
        onConfirm = { actions.control(Control.RESTART, 1) }, onDismiss = { restarting = 0 },
    )
}

/** At the top of the lists while the SIM phone is in airplane mode: why nothing comes, and the way out. */
@Composable
internal fun AirplaneLine(facts: RemoteFacts, onOff: () -> Unit) {
    val c = facts.controls
    Row(Modifier.fillMaxWidth().background(Sim.colors.surfaceMuted).heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Glyph(Glyphs.Warning, Modifier.size(20.dp), Sim.colors.warning)
        Spacer(Modifier.size(12.dp))
        Text(stringResource(R.string.r_ctl_airplane_on), Modifier.weight(1f), Sim.colors.text, style = MaterialTheme.typography.bodyMedium)
        if (c.isBusy(Control.AIRPLANE_MODE)) Text(stringResource(R.string.r_ctl_working), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodySmall)
        else if (c.obstacle(Control.AIRPLANE_MODE) == null) PlainButton(stringResource(R.string.r_ctl_turn_off), onClick = onOff)
    }
}

// ------------------------------------------------------------ internet sharing

@Composable
private fun phaseText(phase: InternetSharing.Phase): String = stringResource(
    when (phase) {
        InternetSharing.Phase.OFF -> R.string.switched_off
        InternetSharing.Phase.STARTING -> R.string.sharing_starting
        InternetSharing.Phase.ON -> R.string.switched_on
        InternetSharing.Phase.STOPPING -> R.string.sharing_stopping
        InternetSharing.Phase.FAILED -> R.string.sharing_failed
        InternetSharing.Phase.UNSUPPORTED -> R.string.sharing_unsupported
        InternetSharing.Phase.NEEDS_SERVER -> R.string.sharing_needs
    },
)

@Composable
private fun failureText(failure: InternetSharing.Failure): String = stringResource(
    when (failure) {
        InternetSharing.Failure.NOT_ALLOWED -> R.string.r_share_not_allowed
        InternetSharing.Failure.CARRIER -> R.string.r_share_carrier
        InternetSharing.Failure.WIFI -> R.string.r_share_wifi
        InternetSharing.Failure.BLUETOOTH -> R.string.r_share_bluetooth_failed
        InternetSharing.Failure.TIMEOUT -> R.string.r_share_timeout
        InternetSharing.Failure.UNDONE -> R.string.r_share_undone
        InternetSharing.Failure.OTHER -> R.string.r_share_other
    },
)

@Composable
private fun sharingProblem(problem: InternetSharing.Problem): String = stringResource(
    when (problem) {
        InternetSharing.Problem.NOT_CONNECTED -> R.string.r_req_not_connected
        InternetSharing.Problem.NO_ANSWER -> R.string.r_req_no_answer
        InternetSharing.Problem.TOO_OFTEN -> R.string.r_req_busy
        InternetSharing.Problem.NEEDS_UPDATE -> R.string.r_needs_update
        InternetSharing.Problem.STILL_ON -> R.string.r_share_still_on
    },
)

@Composable
internal fun SettingsScope.SharingPage() = Sheet(R.string.sharing_title) {
    Looking(Looked.SHARING)
    val s = facts.sharing
    val h = s.hotspot
    if (s.problem == InternetSharing.Problem.NEEDS_UPDATE) return@Sheet Body(stringResource(R.string.r_needs_update))
    Body(stringResource(R.string.r_share_text), Modifier.padding(bottom = 16.dp))
    if (h == null) return@Sheet Body(s.problem?.let { sharingProblem(it) } ?: stringResource(if (facts.connected) R.string.r_asking else R.string.r_req_not_connected))
    val canSwitch = h.phase != InternetSharing.Phase.UNSUPPORTED && !(h.phase == InternetSharing.Phase.NEEDS_SERVER && !h.isOn) && !s.asking && !h.isBusy
    Group {
        ControlSwitch(stringResource(R.string.r_share_hotspot), Glyphs.Wifi, phaseText(h.phase), h.isOn, canSwitch) { actions.share(it) }
    }
    val why = s.problem?.let { sharingProblem(it) } ?: h.failure?.let { failureText(it) } ?: when (h.phase) {
        InternetSharing.Phase.UNSUPPORTED -> stringResource(R.string.r_share_unsupported)
        InternetSharing.Phase.NEEDS_SERVER -> stringResource(R.string.r_share_needs_helper)
        InternetSharing.Phase.STARTING -> stringResource(R.string.sharing_starting_text)
        else -> null
    }
    why?.let { Footnote(it) }
    if (h.mayDropWifi && !h.isOn) Footnote(stringResource(R.string.r_share_drops_wifi))
    if (h.phase == InternetSharing.Phase.ON) {
        var shown by rememberSaveable { mutableStateOf(false) }
        var code by rememberSaveable { mutableStateOf(false) }
        SectionTitle(stringResource(R.string.sharing_now))
        Group {
            if (h.networkUnknown) Entry(stringResource(R.string.sharing_unreadable), Glyphs.Lock, detail = stringResource(R.string.r_share_unreadable_text))
            else {
                Entry(stringResource(R.string.sharing_name), value = h.name.ifEmpty { "—" }, chevron = false)
                if (!h.open) {
                    RowDivider(16.dp)
                    Entry(
                        stringResource(R.string.sharing_password), value = if (shown) h.password else stringResource(R.string.sharing_hidden),
                        detail = stringResource(if (shown) R.string.sharing_hide_password else R.string.sharing_show_password), chevron = false,
                    ) { shown = !shown }
                }
                RowDivider(16.dp)
                Entry(stringResource(if (code) R.string.sharing_code_hide else R.string.sharing_code_show), chevron = false) { code = !code }
            }
            h.devices?.let {
                RowDivider(16.dp)
                Entry(stringResource(R.string.sharing_devices), value = String.format(appLocale, "%d", it), chevron = false)
            }
            RowDivider(16.dp)
            Entry(
                stringResource(R.string.sharing_internet), chevron = false,
                value = stringResource(
                    when (h.internet) {
                        InternetSharing.Internet.MOBILE -> R.string.sharing_mobile
                        InternetSharing.Internet.OTHER -> R.string.sharing_other_network
                        InternetSharing.Internet.OFFLINE -> R.string.sharing_no_internet
                        InternetSharing.Internet.UNKNOWN -> R.string.unknown
                    },
                ),
            )
            h.endsInS?.let {
                RowDivider(16.dp)
                Entry(stringResource(R.string.sharing_timer), value = durationText(it), chevron = false)
            }
        }
        if (code && !h.networkUnknown && h.name.isNotEmpty()) {
            Spacer(Modifier.size(12.dp))
            WifiPicture(WifiCode.text(h.name, h.password, h.open))
            Footnote(stringResource(R.string.r_share_code_text))
        }
        Footnote(stringResource(R.string.r_share_join))
    }
    h.bluetooth?.let { b ->
        SectionTitle(stringResource(R.string.r_share_bluetooth))
        Group {
            ControlSwitch(stringResource(R.string.r_share_bluetooth_switch), Glyphs.Bluetooth, phaseText(b.phase), b.phase.isOn, !s.askingBluetooth && !b.phase.isBusy && b.phase != InternetSharing.Phase.UNSUPPORTED) {
                actions.shareBluetooth(it)
            }
        }
        val note = s.bluetoothProblem?.let { sharingProblem(it) } ?: b.failure?.let { failureText(it) }
            ?: b.undoInS?.let { pluralStringResource(R.plurals.r_ctl_undo_text, it, it) }
        note?.let { Footnote(it) }
        Footnote(if (b.name.isEmpty()) stringResource(R.string.r_share_bluetooth_how) else stringResource(R.string.r_share_bluetooth_named, b.name))
    }
    h.vpn?.let { v ->
        SectionTitle(stringResource(R.string.r_share_vpn))
        Group {
            Entry(
                stringResource(R.string.r_share_vpn), Glyphs.Shield, chevron = false,
                value = stringResource(
                    when (v.phase) {
                        InternetSharing.Vpn.Phase.NOT_ALLOWED -> R.string.switched_off
                        InternetSharing.Vpn.Phase.NOT_SHARED -> R.string.r_share_vpn_not_shared
                        InternetSharing.Vpn.Phase.NO_VPN -> R.string.r_share_vpn_none
                        InternetSharing.Vpn.Phase.ON -> R.string.switched_on
                        InternetSharing.Vpn.Phase.FAILED -> R.string.sharing_failed
                    },
                ),
            )
            (v.address ?: v.bluetoothAddress)?.let { address ->
                RowDivider(16.dp)
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.r_share_vpn_address), color = Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
                    Mono(address, Modifier.padding(top = 4.dp))
                    PillButton(stringResource(R.string.r_copy), primary = false) { actions.copy(address) }
                }
            }
        }
        Footnote(stringResource(if (v.phase == InternetSharing.Vpn.Phase.NOT_ALLOWED) R.string.r_share_vpn_off_text else R.string.r_share_vpn_text))
    }
    Footnote(stringResource(R.string.sharing_cost))
}

/** Always dark on white paper, in both modes. */
@Composable
private fun WifiPicture(text: String) {
    val label = stringResource(R.string.sharing_picture)
    val qr = remember(text) { QrCode.encode(text.toByteArray()) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.widthIn(max = 280.dp).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(22.dp)).background(Color.White).semantics {
                contentDescription = label
                role = Role.Image
            },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val modules = qr.size + 2 * QrCode.QUIET_ZONE
                val module = kotlin.math.floor(size.minDimension / modules)
                val margin = (size.minDimension - module * modules) / 2 + module * QrCode.QUIET_ZONE
                for (y in 0 until qr.size) for (x in 0 until qr.size) if (qr[x, y]) drawRect(Color.Black, Offset(margin + x * module, margin + y * module), Size(module, module))
            }
        }
    }
}

// ------------------------------------------------------------ ringing

@Composable
internal fun SettingsScope.RingPage() = Sheet(R.string.r_ring) {
    Looking(Looked.RING)
    val r = facts.ringer
    val now = ticking(r.ringing)
    Body(stringResource(R.string.r_ring_text), Modifier.padding(bottom = 16.dp))
    val status = when {
        r.ringing -> r.endsAtMs?.let { stringResource(R.string.r_ring_ringing_for, durationText(maxOf(0, ((it - now) / 1000).toInt()))) } ?: stringResource(R.string.r_ring_ringing)
        r.ended == PhoneRinger.Ended.ON_PHONE -> stringResource(R.string.r_ring_found)
        r.ended == PhoneRinger.Ended.TIME_UP -> stringResource(R.string.r_ring_time_up)
        r.ended == PhoneRinger.Ended.CALL -> stringResource(R.string.r_ring_call)
        r.ended == PhoneRinger.Ended.FAILED -> stringResource(R.string.r_ring_failed)
        else -> null
    }
    status?.let { Text(it, Modifier.padding(bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite }, Sim.colors.text, style = MaterialTheme.typography.titleMedium) }
    if (r.ringing) PrimaryButton(stringResource(R.string.r_ring_stop), busy = r.asking) { actions.ring(false) }
    else PrimaryButton(stringResource(R.string.r_ring_start), enabled = facts.connected, busy = r.asking) { actions.ring(true) }
    r.problem?.let { Footnote(if (it == RequestProblem.BUSY) stringResource(R.string.r_ring_busy) else requestText(it)) }
    if (r.mayBeSilent) Footnote(stringResource(R.string.r_ring_silent))
    Footnote(stringResource(R.string.r_ring_how))
}

// ------------------------------------------------------------ check-up

@Composable
private fun severityText(severity: Checkup.Severity) = stringResource(
    when (severity) {
        Checkup.Severity.PROBLEM -> R.string.checkup_problem
        Checkup.Severity.WARNING -> R.string.checkup_warning
        Checkup.Severity.NOTE -> R.string.checkup_note
        Checkup.Severity.OK -> R.string.checkup_ok
    },
)

@Composable
private fun checkReason(reason: CheckupItem.Reason): String? = when (reason) {
    CheckupItem.Reason.OFF -> R.string.r_check_off
    CheckupItem.Reason.NOT_ALLOWED -> R.string.r_check_not_allowed
    CheckupItem.Reason.PARTLY_ALLOWED -> R.string.r_check_partly
    CheckupItem.Reason.NOT_AVAILABLE -> R.string.r_check_not_available
    CheckupItem.Reason.NOT_CONNECTED -> R.string.r_check_not_connected
    CheckupItem.Reason.STARTING -> R.string.r_check_starting
    CheckupItem.Reason.FAILED -> R.string.r_check_failed
    CheckupItem.Reason.RESTRICTED -> R.string.r_check_restricted
    CheckupItem.Reason.MAY_SLEEP -> R.string.r_check_may_sleep
    CheckupItem.Reason.NOT_PAIRED -> R.string.r_check_not_paired
    CheckupItem.Reason.NO_WIFI -> R.string.r_check_no_wifi
    CheckupItem.Reason.DEVELOPER_OPTIONS_OFF -> R.string.r_check_developer
    CheckupItem.Reason.WIRELESS_DEBUGGING_OFF -> R.string.r_check_wireless
    CheckupItem.Reason.OTHER_WIFI -> R.string.r_check_other_wifi
    CheckupItem.Reason.EXPIRES_SOON -> R.string.r_check_expires
    CheckupItem.Reason.NOT_TRIED -> R.string.r_check_not_tried
    CheckupItem.Reason.NOT_CONFIRMED -> R.string.r_check_not_confirmed
    CheckupItem.Reason.UNKNOWN -> R.string.r_check_unknown
    CheckupItem.Reason.SWITCHED_OFF_HERE -> R.string.r_check_switched_off
    CheckupItem.Reason.OLD_VERSION -> R.string.r_check_old
    else -> null
}?.let { stringResource(it) }

@Composable
internal fun SettingsScope.CheckupPage() = Sheet(R.string.checkup_title) {
    Looking(Looked.CHECKUP)
    val state = facts.checkup
    val report = state.report
    if (report == null) return@Sheet Body(state.problem?.let { requestText(it) } ?: stringResource(if (facts.connected) R.string.r_asking else R.string.r_req_not_connected))
    val open = report.attention
    val count = open.count { it.severity >= Checkup.Severity.WARNING }
    Body(if (count == 0) stringResource(R.string.r_check_all) else pluralStringResource(R.plurals.r_check_count, count, count), Modifier.padding(bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite })
    if (open.isNotEmpty()) Group {
        open.forEachIndexed { i, item ->
            if (i > 0) RowDivider(16.dp)
            val known = item.check != CheckupItem.Check.CHECK_UNSPECIFIED
            Entry(
                if (known) stringResource(dev.simbridge.ui.model.CheckupUi.title(item.check)) else stringResource(R.string.r_check_other_thing),
                if (item.severity == Checkup.Severity.PROBLEM) Glyphs.Warning else Glyphs.Info, value = severityText(item.severity),
                detail = listOfNotNull(checkReason(item.reason), if (item.reason == CheckupItem.Reason.EXPIRES_SOON) pluralStringResource(R.plurals.r_check_days, item.value, item.value) else null)
                    .joinToString(" ").ifEmpty { null },
                attention = item.severity == Checkup.Severity.PROBLEM, chevron = false,
            )
        }
    }
    if (open.isNotEmpty()) Footnote(stringResource(R.string.r_check_fix))
    val fine = report.items.filter { it.severity == Checkup.Severity.OK && it.check != CheckupItem.Check.CHECK_UNSPECIFIED }
    if (fine.isNotEmpty()) {
        SectionTitle(stringResource(R.string.checkup_fine))
        Group {
            fine.forEachIndexed { i, item ->
                if (i > 0) RowDivider(16.dp)
                Entry(stringResource(dev.simbridge.ui.model.CheckupUi.title(item.check)), value = stringResource(R.string.checkup_ok), chevron = false)
            }
        }
    }
    SectionTitle(stringResource(R.string.remote_sim_phone))
    Group {
        Entry(stringResource(R.string.r_check_model), value = LeftToRightText(report.phone.ifEmpty { "—" }), chevron = false)
        RowDivider(16.dp)
        Entry(stringResource(R.string.r_check_android), value = LeftToRightText(report.android.ifEmpty { "—" }), chevron = false)
        RowDivider(16.dp)
        Entry(stringResource(R.string.r_check_app), value = LeftToRightText(report.app.ifEmpty { "—" }), chevron = false)
    }
    Spacer(Modifier.size(16.dp))
    SecondaryButton(stringResource(R.string.r_check_again), enabled = facts.connected) { actions.askCheckup() }
    Footnote(stringResource(R.string.r_check_test))
}

/** Versions and models read from left to right. */
private fun LeftToRightText(text: String) = dev.simbridge.remote.text.Bidi.ltr(text)

// ------------------------------------------------------------ files

@Composable
internal fun fileState(t: FileTransfer): String = stringResource(
    when (t.state) {
        FileTransfer.State.QUEUED -> R.string.files_waiting
        FileTransfer.State.ASKING -> if (t.incoming) R.string.files_asking else R.string.files_waiting
        FileTransfer.State.WAITING_FOR_WIFI -> R.string.files_waiting_wifi
        FileTransfer.State.RUNNING -> if (t.incoming) R.string.files_receiving else R.string.files_sending
        FileTransfer.State.DONE -> if (t.incoming) R.string.files_received else R.string.files_sent
        FileTransfer.State.REFUSED -> if (t.incoming) R.string.files_refused_here else R.string.files_refused
        FileTransfer.State.CANCELLED -> R.string.files_cancelled
        FileTransfer.State.EXPIRED -> R.string.files_expired
        FileTransfer.State.FAILED -> when (t.failure) {
            FileTransfer.Failure.TOO_LARGE -> R.string.files_too_large
            FileTransfer.Failure.NO_SPACE -> R.string.files_no_space
            FileTransfer.Failure.DAMAGED -> R.string.files_damaged
            FileTransfer.Failure.SOURCE_GONE -> R.string.files_gone
            FileTransfer.Failure.TOO_MANY -> R.string.files_too_many
            else -> R.string.files_failed
        }
    },
)

@Composable
private fun sizeText(bytes: Long): String = android.text.format.Formatter.formatShortFileSize(androidx.compose.ui.platform.LocalContext.current, bytes)

@Composable
internal fun SettingsScope.FilesPage() = Sheet(R.string.files_title) {
    val f = facts.files
    if (f.needsUpdate) return@Sheet Body(stringResource(R.string.r_needs_update))
    Body(stringResource(R.string.r_files_text), Modifier.padding(bottom = 16.dp))
    PrimaryButton(stringResource(R.string.r_files_send), busy = f.preparing > 0) { actions.pickFiles() }
    if (f.blockedByCall) Footnote(stringResource(R.string.r_files_call))
    if (f.waiting.isNotEmpty()) {
        SectionTitle(stringResource(R.string.r_files_asking))
        f.waiting.forEach { t ->
            Group(Modifier.padding(bottom = 12.dp)) {
                Entry(t.name, Glyphs.Document, detail = stringResource(R.string.files_line, sizeText(t.size), stringResource(R.string.r_files_from_phone)), chevron = false)
                RowDivider(16.dp)
                Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
                    PillButton(stringResource(R.string.r_files_accept)) { actions.acceptFile(t.id) }
                    PillButton(stringResource(R.string.r_files_refuse), primary = false) { actions.refuseFile(t.id) }
                }
            }
        }
    }
    if (f.underWay.isNotEmpty()) {
        SectionTitle(stringResource(R.string.r_files_under_way))
        Group {
            f.underWay.forEachIndexed { i, t ->
                if (i > 0) RowDivider(16.dp)
                val percent = (t.fraction * 100).toInt()
                Entry(
                    t.name, if (t.incoming) RemoteGlyphs.Download else Glyphs.Share, chevron = false,
                    detail = if (t.state == FileTransfer.State.RUNNING) stringResource(R.string.files_line_percent, fileState(t), sizeText(t.size), String.format(appLocale, "%d", percent))
                    else stringResource(R.string.files_line, fileState(t), sizeText(t.size)),
                    value = stringResource(R.string.cancel),
                ) { actions.cancelFile(t.id) }
            }
        }
    }
    if (f.over.isNotEmpty()) {
        SectionTitle(stringResource(R.string.r_files_over))
        Group {
            f.over.forEachIndexed { i, t ->
                if (i > 0) RowDivider(16.dp)
                Entry(
                    t.name, if (t.state == FileTransfer.State.DONE) Glyphs.Check else RemoteGlyphs.Error, detail = stringResource(R.string.files_line, fileState(t), sizeText(t.size)),
                    chevron = t.incoming && t.state == FileTransfer.State.DONE,
                ) { if (t.incoming && t.state == FileTransfer.State.DONE) actions.openFile(t) else actions.forgetFile(t.id) }
            }
        }
        PlainButton(stringResource(R.string.r_files_clear), Modifier.padding(top = 8.dp)) { actions.forgetFiles() }
    }
    Footnote(stringResource(dev.simbridge.ui.OldAndroidTexts.filesWhere(dev.simbridge.checkup.AndroidCheckup.versions)))
}

// ------------------------------------------------------------ the SIM phone's notifications

@Composable
internal fun SettingsScope.MirrorPage() = Sheet(R.string.r_mirror) {
    val m = facts.mirror
    Body(stringResource(R.string.r_mirror_text), Modifier.padding(bottom = 16.dp))
    Group { SwitchEntry(stringResource(R.string.r_mirror_switch), Glyphs.Bell, stringResource(R.string.r_mirror_switch_text), m.enabled) { actions.setMirror(it) } }
    if (!m.enabled) return@Sheet Footnote(stringResource(R.string.r_mirror_off_text))
    val phone = when {
        m.needsUpdate -> stringResource(R.string.r_needs_update)
        m.phone == MirroredNotifications.PhoneState.OFF -> stringResource(R.string.r_mirror_phone_off)
        m.phone == MirroredNotifications.PhoneState.NOT_ALLOWED -> stringResource(R.string.r_mirror_phone_access)
        m.phone == MirroredNotifications.PhoneState.ON && m.apps == 0 -> stringResource(R.string.r_mirror_no_apps)
        m.phone == MirroredNotifications.PhoneState.UNKNOWN -> stringResource(if (facts.connected) R.string.r_asking else R.string.r_req_not_connected)
        else -> null
    }
    phone?.let { Footnote(it) }
    if (m.items.isNotEmpty()) {
        SectionTitle(stringResource(R.string.r_mirror_now))
        Group {
            m.items.forEachIndexed { i, item ->
                if (i > 0) RowDivider(16.dp)
                Entry(
                    if (item.hidden || item.title.isEmpty()) item.appName else stringResource(R.string.r_mirror_line, item.appName, item.title),
                    detail = if (item.hidden) stringResource(R.string.r_mirror_hidden) else item.text.take(200).ifEmpty { null },
                    value = if (item.postedMs > 0) listDate(item.postedMs, facts.now) else null, chevron = false,
                )
            }
        }
    }
    if (m.knownApps.isNotEmpty()) {
        SectionTitle(stringResource(R.string.r_mirror_apps))
        m.knownApps.forEach { app ->
            Text(app, Modifier.padding(start = 16.dp, top = 8.dp, bottom = 4.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.labelLarge)
            Group(Modifier.padding(bottom = 8.dp)) {
                MirroredNotifications.AppChoice.entries.forEachIndexed { i, choice ->
                    if (i > 0) RowDivider(16.dp)
                    Choice(
                        stringResource(
                            when (choice) {
                                MirroredNotifications.AppChoice.NOTIFY -> R.string.r_mirror_notify
                                MirroredNotifications.AppChoice.LIST_ONLY -> R.string.r_mirror_list
                                MirroredNotifications.AppChoice.OFF -> R.string.r_mirror_hide
                            },
                        ),
                        m.choice(app) == choice,
                    ) { actions.mirrorChoice(app, choice) }
                }
            }
        }
    }
    Footnote(stringResource(R.string.r_mirror_privacy))
}

// ------------------------------------------------------------ backup

@Composable
private fun backupProblem(problem: BackupProblem): String = stringResource(
    when (problem) {
        BackupProblem.NOT_OURS -> R.string.r_backup_not_ours
        BackupProblem.TOO_NEW -> R.string.r_backup_too_new
        BackupProblem.CANNOT_OPEN -> R.string.r_backup_cannot_open
        BackupProblem.DAMAGED -> R.string.r_backup_damaged
        BackupProblem.TOO_LARGE -> R.string.r_backup_too_large
        BackupProblem.NO_ROOM -> R.string.r_backup_no_room
        BackupProblem.NOT_NOW -> R.string.r_backup_not_now
    },
)

@Composable
internal fun SettingsScope.BackupPage() = Sheet(R.string.r_backup) {
    val b = facts.backup
    var passphrase by rememberSaveable { mutableStateOf("") }
    var again by rememberSaveable { mutableStateOf("") }
    var opening by rememberSaveable { mutableStateOf("") }
    DisposableEffect(Unit) { onDispose { actions.endBackup() } }
    val good = passphrase.length >= dev.simbridge.remote.backup.BackupFile.SHORTEST_PASSPHRASE && passphrase == again
    SectionTitle(stringResource(R.string.r_backup_make))
    Group {
        Secret(passphrase, { passphrase = it }, stringResource(R.string.r_backup_passphrase))
        RowDivider(16.dp)
        Secret(again, { again = it }, stringResource(R.string.r_backup_again))
    }
    Spacer(Modifier.size(12.dp))
    PrimaryButton(stringResource(R.string.r_backup_save), enabled = good && !b.working, busy = b.working && b.found == null) { actions.makeBackup(passphrase) }
    if (b.made) Footnote(stringResource(R.string.r_backup_saved))
    Footnote(stringResource(R.string.r_backup_make_text, dev.simbridge.remote.backup.BackupFile.SHORTEST_PASSPHRASE))
    SectionTitle(stringResource(R.string.r_backup_import))
    Group { Secret(opening, { opening = it }, stringResource(R.string.r_backup_import_passphrase)) }
    Spacer(Modifier.size(12.dp))
    SecondaryButton(stringResource(R.string.r_backup_choose), enabled = opening.isNotEmpty() && !b.working) { actions.chooseBackup(opening) }
    b.found?.let { found ->
        Spacer(Modifier.size(12.dp))
        Group {
            Entry(
                stringResource(R.string.r_backup_of, dayAndTime(found.createdMs, facts.now)), Glyphs.Document, chevron = false,
                detail = stringResource(R.string.r_backup_holds, pluralStringResource(R.plurals.r_backup_messages, found.counts.messages, found.counts.messages), pluralStringResource(R.plurals.r_backup_calls, found.counts.calls, found.counts.calls)),
            )
        }
        if (!found.samePhone) Footnote(stringResource(R.string.r_backup_other_phone))
        Spacer(Modifier.size(8.dp))
        PrimaryButton(stringResource(R.string.r_backup_restore), busy = b.working) { actions.restoreBackup() }
    }
    b.restored?.let {
        Text(
            stringResource(R.string.r_backup_restored, pluralStringResource(R.plurals.r_backup_messages, it.messages, it.messages), pluralStringResource(R.plurals.r_backup_calls, it.calls, it.calls)),
            Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite }, Sim.colors.text, style = MaterialTheme.typography.bodyLarge,
        )
    }
    b.problem?.let { Text(backupProblem(it), Modifier.padding(16.dp).semantics { liveRegion = LiveRegionMode.Polite }, Sim.colors.danger, style = MaterialTheme.typography.bodyLarge) }
    Footnote(stringResource(R.string.r_backup_import_text))
}

@Composable
private fun Secret(value: String, onValue: (String) -> Unit, hint: String) = androidx.compose.material3.TextField(
    value, onValue, Modifier.fillMaxWidth(), singleLine = true, label = { Text(hint) }, visualTransformation = PasswordVisualTransformation(),
    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Password),
    colors = androidx.compose.material3.TextFieldDefaults.colors(
        focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent,
    ),
)
