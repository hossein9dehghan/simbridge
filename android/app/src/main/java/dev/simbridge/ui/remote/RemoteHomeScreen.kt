package dev.simbridge.ui.remote

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.remote.ble.BlePower
import dev.simbridge.remote.link.ConnectionMode
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.link.WifiProblem
import dev.simbridge.remote.pairing.SimPhone
import dev.simbridge.remote.sync.PhoneSnapshot
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.BridgeHero
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.components.SwitchEntry
import dev.simbridge.ui.components.Title
import dev.simbridge.ui.theme.Sim

/** What the screen shows. [allowed]: the Bluetooth permissions are there. */
internal data class RemoteUi(val state: RemoteState, val phones: List<SimPhone>, val info: PhoneSnapshot, val allowed: Boolean, val on: Boolean)

internal interface RemoteActions {
    fun allow() = Unit
    fun pair() = Unit
    fun turn(on: Boolean) = Unit
    fun unpair(id: String) = Unit
    fun use(id: String) = Unit
    fun tryNow() = Unit
    fun mode(mode: ConnectionMode) = Unit
    fun role() = Unit
}

/** The words for a state, and what the user can do about it. Without Compose, so that every case has a test. */
internal object RemoteTexts {
    fun headline(ui: RemoteUi): Int = when {
        !ui.on -> R.string.remote_off
        ui.phones.isEmpty() -> R.string.remote_none
        ui.state.phase == RemoteState.Phase.CONNECTED -> R.string.remote_connected
        ui.state.seemsForgotten -> R.string.remote_forgotten
        ui.state.broken -> R.string.remote_broken
        else -> R.string.remote_searching
    }

    /** Null: nothing more to say. */
    fun detail(ui: RemoteUi): Int? = when (headline(ui)) {
        R.string.remote_off -> R.string.remote_off_text
        R.string.remote_none -> R.string.remote_none_text
        R.string.remote_connected -> if (TransportKind.TCP == ui.state.activeKind) R.string.remote_over_wifi else R.string.remote_over_bluetooth
        R.string.remote_forgotten -> R.string.remote_forgotten_text
        R.string.remote_broken -> R.string.remote_broken_text
        else -> when {
            !ui.allowed -> R.string.remote_not_allowed_text
            ui.state.bluetooth == BlePower.NO_LOCATION -> R.string.remote_no_location_text
            ui.state.bluetooth == BlePower.OFF -> R.string.remote_bluetooth_off_text
            ui.state.wifiProblem == WifiProblem.UNREACHABLE -> if (ui.state.hasTunnel) R.string.remote_vpn_text else R.string.remote_apart_text
            else -> R.string.remote_searching_text
        }
    }
}

/** The connection and the paired phones; before there is one, the first page. */
@Composable
internal fun RemoteHomeScreen(ui: RemoteUi, actions: RemoteActions, onBack: (() -> Unit)? = null) {
    var unpairing by rememberSaveable { mutableStateOf<String?>(null) }
    RemotePage(stringResource(if (ui.phones.isEmpty()) R.string.r_app else R.string.remote_switch), onBack, ground = Sim.colors.background, bottom = {
        val button: Pair<Int, () -> Unit>? = when {
            !ui.on -> R.string.turn_on to { actions.turn(true) }
            !ui.allowed -> R.string.remote_allow to actions::allow
            ui.phones.isEmpty() || ui.state.seemsForgotten -> R.string.remote_pair to actions::pair
            ui.state.phase != RemoteState.Phase.CONNECTED -> R.string.try_again to actions::tryNow
            else -> null
        }
        if (button != null) Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            PrimaryButton(stringResource(button.first), Modifier.widthIn(max = 608.dp), onClick = button.second)
        }
    }) { space ->
        SettingsColumn(Modifier.padding(space)) {
            if (ui.phones.isEmpty()) {
                BridgeHero(Modifier.fillMaxWidth().height(240.dp).padding(bottom = 16.dp))
            }
            Title(stringResource(RemoteTexts.headline(ui)), Modifier.padding(top = 8.dp, bottom = 8.dp), large = false)
            RemoteTexts.detail(ui)?.let { Body(stringResource(it), Modifier.padding(bottom = 20.dp)) }
            if (ui.phones.isNotEmpty()) Phones(ui, actions) { unpairing = it }
            Spacer(Modifier.height(12.dp))
            Group {
                SwitchEntry(stringResource(R.string.remote_switch), Glyphs.Power, stringResource(R.string.remote_switch_text), ui.on) { actions.turn(it) }
                if (ui.phones.isEmpty()) {
                    RowDivider()
                    Entry(stringResource(R.string.role_title), Glyphs.Gear, stringResource(R.string.role_second)) { actions.role() }
                }
            }
            if (ui.phones.isNotEmpty()) {
                SectionTitle(stringResource(R.string.r_mode))
                Group {
                    ConnectionMode.entries.forEachIndexed { i, mode ->
                        if (i > 0) RowDivider(16.dp)
                        Choice(
                            stringResource(
                                when (mode) {
                                    ConnectionMode.AUTOMATIC -> R.string.r_mode_automatic
                                    ConnectionMode.BLUETOOTH_ONLY -> R.string.r_mode_bluetooth
                                    ConnectionMode.WIFI_ONLY -> R.string.r_mode_wifi
                                },
                            ),
                            ui.state.mode == mode,
                        ) { actions.mode(mode) }
                    }
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
    unpairing?.let { id ->
        Confirmation(
            stringResource(R.string.remote_unpair_question), stringResource(R.string.remote_unpair_text), stringResource(R.string.unpair), danger = true,
            onConfirm = { actions.unpair(id) }, onDismiss = { unpairing = null },
        )
    }
}

@Composable
private fun Phones(ui: RemoteUi, actions: RemoteActions, onUnpair: (String) -> Unit) {
    SectionTitle(stringResource(R.string.remote_phones))
    Group {
        ui.phones.forEachIndexed { i, phone ->
            if (i > 0) RowDivider()
            val name = phone.name.ifEmpty { stringResource(R.string.remote_sim_phone) }
            val current = phone.id == ui.state.phone
            val battery = ui.info.battery.takeIf { current }?.let { stringResource(R.string.battery, it) }
            val signals = if (!current) emptyList() else ui.info.sims.mapNotNull { sim -> ui.info.signals[sim.subscription]?.let { s -> listOf(sim.carrier, s.network).filter(String::isNotEmpty).joinToString(" ") } }.filter { it.isNotEmpty() }
            Entry(name, Glyphs.Sim, if (current) battery else stringResource(R.string.remote_use), detail = signals.joinToString(" · ").ifEmpty { null }, chevron = !current) {
                if (current) onUnpair(phone.id) else actions.use(phone.id)
            }
        }
        RowDivider()
        Entry(stringResource(R.string.remote_pair_another), Glyphs.Plus) { actions.pair() }
    }
    Footnote(stringResource(R.string.r_phones_text))
}
