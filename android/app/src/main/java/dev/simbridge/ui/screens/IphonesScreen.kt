package dev.simbridge.ui.screens

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.link.LinkState
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.ui.LinkTexts
import dev.simbridge.ui.PermissionStep
import dev.simbridge.ui.Route
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.LineState
import dev.simbridge.ui.components.LinkMark
import dev.simbridge.ui.components.LoadingRow
import dev.simbridge.ui.components.Mono
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PillButton
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.reachable
import dev.simbridge.ui.theme.Sim

/** The paired iPhones, how each is connected, and what the connection runs over. */
@Composable
internal fun IphonesScreen(facts: Facts, actions: Actions, open: (String) -> Unit, back: () -> Unit) {
    var unpairing by rememberSaveable { mutableStateOf<String?>(null) }
    val on = facts.linkEnabled && facts.link.phase == LinkState.Phase.ON
    Page(stringResource(R.string.phones_title), back) {
        when (val phones = facts.phones) {
            Facts.Phones.Loading -> Group { LoadingRow() }
            Facts.Phones.Unreadable -> {
                Body(stringResource(R.string.phones_unreadable), Modifier.padding(bottom = 16.dp))
                PrimaryButton(stringResource(R.string.try_again), onClick = actions::readPhones)
            }
            is Facts.Phones.Loaded ->
                if (phones.list.isEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(top = 24.dp, bottom = 28.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        LinkMark(LineState.IDLE, 64.dp, lineColor = Sim.colors.textTertiary)
                        Text(stringResource(R.string.phones_none), Modifier.padding(top = 22.dp).semantics { heading() }, Sim.colors.text, style = MaterialTheme.typography.titleLarge)
                        Text(
                            stringResource(R.string.phones_none_text), Modifier.padding(top = 6.dp), Sim.colors.textSecondary,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                } else {
                    phones.list.forEachIndexed { i, phone ->
                        if (i > 0) Spacer(Modifier.height(12.dp))
                        Iphone(phone, if (facts.linkEnabled) facts.link.connections[phone.id].orEmpty() else emptySet(), on && reachable(facts)) { unpairing = phone.id }
                    }
                    Spacer(Modifier.height(16.dp))
                }
        }
        if (facts.phones is Facts.Phones.Loaded) {
            if (on) {
                if (facts.phones.list.isEmpty()) PrimaryButton(stringResource(R.string.pair_button), onClick = actions::pair) else SecondaryButton(stringResource(R.string.pair_another), onClick = actions::pair)
            } else {
                Body(stringResource(R.string.pair_needs_link), Modifier.padding(bottom = 12.dp))
                PrimaryButton(stringResource(R.string.link_turn_on), busy = facts.linkEnabled && facts.link.phase == LinkState.Phase.OFF, onClick = actions::turnOn)
            }
        }

        SectionTitle(stringResource(R.string.ways_title))
        Group {
            Entry(
                stringResource(R.string.bluetooth), Glyphs.Bluetooth, detail = stringResource(LinkTexts.bluetooth(if (facts.linkEnabled) facts.link.bluetooth else LinkState.Bluetooth.OFF)),
                onClick = when (facts.link.bluetooth) {
                    LinkState.Bluetooth.NO_PERMISSION -> ({ actions.ask(PermissionStep.BLUETOOTH) })
                    LinkState.Bluetooth.ADAPTER_OFF -> actions::openBluetooth
                    LinkState.Bluetooth.FAILED -> actions::restartLink
                    else -> null
                }.takeIf { facts.linkEnabled },
            )
            RowDivider()
            Entry(
                stringResource(R.string.wifi), Glyphs.Wifi,
                detail = stringResource(if (facts.linkEnabled && facts.link.wifi && !facts.wifi) R.string.wifi_no_network else LinkTexts.wifi(facts.linkEnabled && facts.link.wifi)),
                onClick = actions::openWifi.takeIf { !facts.wifi },
            )
        }
        Footnote(stringResource(R.string.ways_text))
        SectionTitle(stringResource(R.string.technical_title))
        Group {
            Entry(stringResource(R.string.history_title), Glyphs.Clock, detail = stringResource(R.string.history_entry_text)) { open(Route.HISTORY) }
            facts.link.lastEnd?.takeIf { facts.linkEnabled }?.let {
                RowDivider(16.dp)
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(stringResource(R.string.last_end_title), color = Sim.colors.text, style = MaterialTheme.typography.bodyMedium)
                    Mono("${it.kind.name}, ${it.reason.name}", Modifier.padding(top = 4.dp))
                }
            }
        }
    }
    val phone = (facts.phones as? Facts.Phones.Loaded)?.list?.firstOrNull { it.id == unpairing }
    if (phone != null) {
        Confirmation(
            stringResource(R.string.unpair_question), stringResource(R.string.unpair_explanation, dateText(phone.pairedAtMs)), stringResource(R.string.unpair),
            danger = true, onConfirm = { actions.unpair(phone.id) }, onDismiss = { unpairing = null },
        )
    }
}

@Composable
private fun Iphone(phone: Facts.Phone, over: Set<TransportKind>, looking: Boolean, onUnpair: () -> Unit) {
    val connected = over.isNotEmpty()
    Group {
        Column(Modifier.fillMaxWidth().padding(18.dp)) {
            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}) {
                LinkMark(
                    if (connected) LineState.CARRIED else if (looking) LineState.SEARCHING else LineState.BROKEN, 30.dp,
                    lineColor = if (connected || looking) Sim.colors.text else Sim.colors.danger,
                )
                Text(stringResource(R.string.iphone), Modifier.padding(top = 14.dp).semantics { heading() }, Sim.colors.text, style = MaterialTheme.typography.titleLarge)
                Text(
                    stringResource(if (!connected && looking) R.string.looking else LinkTexts.connection(over)), Modifier.padding(top = 2.dp),
                    Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium,
                )
                Text(stringResource(R.string.paired_on, dateText(phone.pairedAtMs)), color = Sim.colors.textTertiary, style = MaterialTheme.typography.bodyMedium)
            }
            Row(Modifier.padding(top = 14.dp)) { PillButton(stringResource(R.string.unpair), primary = false, onClick = onUnpair) }
        }
    }
}
