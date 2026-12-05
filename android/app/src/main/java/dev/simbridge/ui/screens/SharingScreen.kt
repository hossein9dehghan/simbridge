package dev.simbridge.ui.screens

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.protocol.v1.SharingState.Failure
import dev.simbridge.protocol.v1.SharingState.Internet
import dev.simbridge.protocol.v1.SharingState.State
import dev.simbridge.protocol.v1.VpnSharing
import dev.simbridge.ui.QrCode
import dev.simbridge.ui.Route
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.CheckMark
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.IconTile
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PillButton
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.components.SwitchEntry
import dev.simbridge.ui.components.Title
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.WifiCode
import dev.simbridge.ui.theme.Sim

/**
 * The hotspot of this phone. Its window is secure while the page is open: it can show the password. What is shown of it is
 * not saved, so it is hidden again whenever the page is left.
 */
@Composable
internal fun SharingScreen(facts: Facts, actions: Actions, open: (String) -> Unit, back: () -> Unit) {
    Secret()
    DisposableEffect(Unit) {
        actions.showSharing(true)
        onDispose { actions.showSharing(false) }
    }
    val sharing = facts.sharing
    val on = sharing.state == State.ON || sharing.state == State.STARTING
    val trouble = sharing.state == State.FAILED || sharing.state == State.UNSUPPORTED || sharing.state == State.NEEDS_SERVER
    var confirming by remember { mutableStateOf(false) }
    var warning by remember { mutableStateOf(false) }
    var warned by remember { mutableStateOf(false) }
    var asking by remember { mutableStateOf(false) }
    // Once Wi-Fi is gone nobody can start it.
    val helperFirst = !sharing.switchable && sharing.mayDropWifi && facts.wifi && facts.adbPaired && !warned
    Page(stringResource(R.string.sharing_title), back) {
        Group {
            Column(Modifier.fillMaxWidth().padding(20.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                Glyph(if (trouble) Glyphs.Warning else Glyphs.Share, Modifier.size(30.dp), if (trouble) Sim.colors.warning else Sim.colors.text)
                Title(sharingWord(sharing), Modifier.padding(top = 12.dp), large = false)
                Body(sentence(sharing), Modifier.padding(top = 6.dp))
            }
            if (sharing.switchable && sharing.state != State.UNSUPPORTED) {
                RowDivider()
                SwitchEntry(stringResource(R.string.sharing_switch), Glyphs.Power, stringResource(R.string.sharing_switch_text), on) {
                    if (it && sharing.mayDropWifi && facts.wifi) confirming = true else actions.share(it)
                }
            }
        }
        if (trouble || !sharing.switchable) {
            Spacer(Modifier.height(12.dp))
            if (!sharing.switchable && facts.versions.helper) {
                PrimaryButton(stringResource(R.string.sharing_helper)) { open(if (facts.adbPaired) Route.SOUND else Route.GUIDE) }
                Spacer(Modifier.height(8.dp))
            }
            SecondaryButton(stringResource(R.string.sharing_android)) {
                if (helperFirst) {
                    warned = true
                    warning = true
                } else {
                    actions.openHotspot()
                }
            }
        }
        Footnote(stringResource(R.string.sharing_cost))
        if (sharing.mayDropWifi) Footnote(stringResource(R.string.sharing_wifi))

        SectionTitle(stringResource(R.string.sharing_join))
        Group { Network(sharing.network, actions) }

        if (sharing.state == State.ON) {
            SectionTitle(stringResource(R.string.sharing_now))
            Group {
                Entry(
                    stringResource(R.string.sharing_devices), Glyphs.Person,
                    sharing.clients?.let { pluralStringResource(R.plurals.sharing_clients, it, it) } ?: stringResource(R.string.unknown),
                )
                RowDivider()
                Entry(stringResource(R.string.sharing_internet), Glyphs.Globe, internet(sharing.internet))
            }
        }

        Bluetooth(sharing.bluetooth, actions)
        Vpn(sharing.vpn) { if (it) asking = true else actions.shareVpn(false) }

        SectionTitle(stringResource(R.string.sharing_timer))
        Group(Modifier.selectableGroup()) {
            TIMES.forEachIndexed { i, (minutes, text) ->
                if (i > 0) RowDivider(58.dp)
                Choice(stringResource(text), sharing.minutes == minutes) { actions.shareMinutes(minutes) }
            }
        }
        Footnote(
            if (sharing.endsInMinutes != null) pluralStringResource(R.plurals.sharing_ends, sharing.endsInMinutes, sharing.endsInMinutes) else stringResource(R.string.sharing_timer_text),
        )
        if (!trouble && sharing.switchable) SecondaryButton(stringResource(R.string.sharing_android), onClick = actions::openHotspot)
    }
    if (warning) {
        Confirmation(
            stringResource(R.string.sharing_helper_first), stringResource(R.string.sharing_helper_first_text), stringResource(R.string.sharing_helper_start),
            onConfirm = actions::startSound, onDismiss = { warning = false },
        )
    }
    if (asking) {
        Confirmation(
            stringResource(R.string.vpn_question), stringResource(R.string.vpn_question_text), stringResource(R.string.turn_on),
            onConfirm = { actions.shareVpn(true) }, onDismiss = { asking = false },
        )
    }
    if (confirming) {
        Confirmation(
            stringResource(R.string.sharing_question), stringResource(R.string.sharing_question_text), stringResource(R.string.turn_on),
            onConfirm = { actions.share(true) }, onDismiss = { confirming = false },
        )
    }
}

private val TIMES = listOf(
    0 to R.string.sharing_never, 30 to R.string.sharing_30, 60 to R.string.sharing_60, 120 to R.string.sharing_120, 240 to R.string.sharing_240,
)

/** No pictures of this page: not by a screenshot, the list of recent apps, or a screen that is mirrored. */
@Composable
private fun Secret() {
    val window = activity(LocalContext.current)?.window ?: return
    DisposableEffect(window) {
        window.addFlags(FLAG_SECURE)
        onDispose { window.clearFlags(FLAG_SECURE) }
    }
}

private tailrec fun activity(context: Context): Activity? = when (context) {
    is Activity -> context
    is ContextWrapper -> activity(context.baseContext)
    else -> null
}

@Composable
private fun Network(network: Facts.Network?, actions: Actions) {
    if (network == null) return Entry(stringResource(R.string.sharing_unreadable), Glyphs.Lock, detail = stringResource(R.string.sharing_unreadable_text), onClick = actions::openHotspot)
    var shown by remember { mutableStateOf(false) }
    var code by remember { mutableStateOf(false) }
    Line(stringResource(R.string.sharing_name), Glyphs.Wifi, network.name)
    if (network.password.isNotEmpty()) {
        RowDivider()
        Line(stringResource(R.string.sharing_password), Glyphs.Lock, if (shown) network.password else HIDDEN, stringResource(R.string.sharing_hidden).takeUnless { shown }) {
            PillButton(stringResource(if (shown) R.string.sharing_hide else R.string.sharing_show), primary = false, label = stringResource(if (shown) R.string.sharing_hide_password else R.string.sharing_show_password)) {
                shown = !shown
            }
        }
    }
    val text = remember(network) { WifiCode.text(network) } ?: return
    RowDivider()
    Entry(
        stringResource(if (code) R.string.sharing_code_hide else R.string.sharing_code_show), Glyphs.Guide, detail = stringResource(R.string.sharing_code_text), chevron = false,
    ) { code = !code }
    if (code) Code(text)
}

@Composable
private fun Bluetooth(bluetooth: Facts.Sharing.Bluetooth, actions: Actions) {
    val on = bluetooth.state == State.ON || bluetooth.state == State.STARTING
    SectionTitle(stringResource(R.string.bt_title))
    Group {
        if (bluetooth.switchable && bluetooth.state != State.UNSUPPORTED) {
            SwitchEntry(stringResource(R.string.bt_switch), Glyphs.Bluetooth, bluetoothSentence(bluetooth), on, actions::shareBluetooth)
        } else {
            Entry(stringResource(R.string.bt_switch), Glyphs.Bluetooth, if (on) stringResource(R.string.switched_on) else null, detail = bluetoothSentence(bluetooth))
        }
        if (bluetooth.state == State.ON) {
            RowDivider()
            Entry(
                stringResource(R.string.sharing_devices), Glyphs.Person,
                bluetooth.clients?.let { pluralStringResource(R.plurals.sharing_clients, it, it) } ?: stringResource(R.string.unknown),
            )
        }
        RowDivider()
        Entry(stringResource(R.string.bt_pair), Glyphs.Guide, detail = pairText(bluetooth.name), onClick = actions::openBluetooth)
    }
    if (bluetooth.endsInMinutes != null) Footnote(pluralStringResource(R.plurals.sharing_ends, bluetooth.endsInMinutes, bluetooth.endsInMinutes))
    Footnote(stringResource(R.string.bt_note))
}

@Composable
private fun pairText(name: String) = if (name.isEmpty()) stringResource(R.string.bt_pair_text_unnamed) else stringResource(R.string.bt_pair_text, name)

@Composable
private fun bluetoothSentence(bluetooth: Facts.Sharing.Bluetooth): String = stringResource(
    when (bluetooth.state) {
        State.ON -> if (bluetooth.proving) R.string.bt_proving else R.string.bt_on
        State.STARTING -> R.string.sharing_starting
        State.STOPPING -> R.string.sharing_stopping
        State.FAILED -> when (bluetooth.failure) {
            Failure.NOT_ALLOWED -> R.string.bt_not_allowed
            Failure.CARRIER -> R.string.sharing_carrier
            Failure.BLUETOOTH -> R.string.bt_failed
            Failure.UNDONE -> R.string.bt_undone
            Failure.TIMEOUT -> R.string.sharing_timeout
            else -> R.string.sharing_other
        }
        State.UNSUPPORTED -> R.string.bt_unsupported
        State.NEEDS_SERVER -> R.string.bt_needs
        else -> R.string.bt_off
    },
)

/** The proxy. The address is no secret: it is of use only to a device that has joined. */
@Composable
private fun Vpn(vpn: Facts.Sharing.Vpn, onChange: (Boolean) -> Unit) {
    SectionTitle(stringResource(R.string.vpn_title))
    Group {
        SwitchEntry(stringResource(R.string.vpn_switch), Glyphs.Lock, vpnSentence(vpn), vpn.state != VpnSharing.State.NOT_ALLOWED, onChange)
        for (url in listOf(vpn.pacUrl, vpn.bluetoothPacUrl).filter { it.isNotEmpty() }) {
            RowDivider()
            Line(stringResource(R.string.vpn_address), Glyphs.Globe, url)
        }
    }
    Footnote(stringResource(R.string.vpn_how))
    Footnote(stringResource(R.string.vpn_note))
}

@Composable
private fun vpnSentence(vpn: Facts.Sharing.Vpn): String = stringResource(
    when (vpn.state) {
        VpnSharing.State.ON -> R.string.vpn_on
        VpnSharing.State.NO_VPN -> R.string.vpn_none
        VpnSharing.State.NOT_SHARED -> R.string.vpn_waiting
        VpnSharing.State.FAILED -> R.string.vpn_failed
        else -> R.string.vpn_off
    },
)

private const val HIDDEN = "••••••••"

/** Names and passwords read from left to right in every language. [spoken]: what is said instead of it. */
@Composable
private fun Line(title: String, glyph: androidx.compose.ui.graphics.vector.ImageVector, value: String, spoken: String? = null, button: (@Composable () -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        IconTile(glyph)
        Spacer(Modifier.size(14.dp))
        Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
            Text(title, color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
            Text(
                value, Modifier.padding(top = 2.dp).then(if (spoken != null) Modifier.semantics { contentDescription = spoken } else Modifier), Sim.colors.text,
                style = MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr),
            )
        }
        if (button != null) {
            Spacer(Modifier.size(12.dp))
            button()
        }
    }
}

/** Always dark on white paper, in both modes. */
@Composable
private fun Code(text: String) {
    val label = stringResource(R.string.sharing_picture)
    val qr = remember(text) { QrCode.encode(text.toByteArray()) }
    Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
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
                for (y in 0 until qr.size) for (x in 0 until qr.size) {
                    if (qr[x, y]) drawRect(Color.Black, Offset(margin + x * module, margin + y * module), Size(module, module))
                }
            }
        }
    }
}

@Composable
private fun Choice(text: String, chosen: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(chosen, role = Role.RadioButton, onClick = onClick).heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        Arrangement.spacedBy(16.dp), Alignment.CenterVertically,
    ) {
        CheckMark(chosen)
        Text(text, Modifier.weight(1f), Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
    }
}

/** On Home: the other way counts too. */
@Composable
internal fun sharingShort(sharing: Facts.Sharing): String =
    if (sharing.state != State.ON && sharing.bluetooth.state == State.ON) stringResource(R.string.bt_title) else sharingWord(sharing)

@Composable
internal fun sharingWord(sharing: Facts.Sharing): String = stringResource(
    when (sharing.state) {
        State.ON -> R.string.switched_on
        State.STARTING -> R.string.sharing_starting
        State.STOPPING -> R.string.sharing_stopping
        State.FAILED -> R.string.sharing_failed
        State.UNSUPPORTED -> R.string.sharing_unsupported
        State.NEEDS_SERVER -> R.string.sharing_needs
        else -> R.string.switched_off
    },
)

@Composable
private fun sentence(sharing: Facts.Sharing): String = stringResource(
    when (sharing.state) {
        State.ON -> when {
            !sharing.switchable -> R.string.sharing_on_needs_text
            sharing.internet == Internet.NO_INTERNET -> R.string.sharing_on_empty_text
            else -> R.string.sharing_on_text
        }
        State.STARTING -> R.string.sharing_starting_text
        State.STOPPING -> R.string.sharing_stopping_text
        State.FAILED -> when (sharing.failure) {
            Failure.NOT_ALLOWED -> R.string.sharing_not_allowed
            Failure.CARRIER -> R.string.sharing_carrier
            Failure.WIFI -> R.string.sharing_wifi_failed
            Failure.TIMEOUT -> R.string.sharing_timeout
            else -> R.string.sharing_other
        }
        State.UNSUPPORTED -> R.string.sharing_unsupported_text
        State.NEEDS_SERVER -> R.string.sharing_needs_text
        else -> R.string.sharing_off_text
    },
)

@Composable
private fun internet(internet: Internet): String = stringResource(
    when (internet) {
        Internet.MOBILE -> R.string.sharing_mobile
        Internet.OTHER_NETWORK -> R.string.sharing_other_network
        Internet.NO_INTERNET -> R.string.sharing_no_internet
        else -> R.string.unknown
    },
)
