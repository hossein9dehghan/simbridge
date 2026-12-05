package dev.simbridge.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.ui.LinkTexts
import dev.simbridge.ui.PermissionStep
import dev.simbridge.ui.Route
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.BrandMark
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.DeviceCard
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.HairLine
import dev.simbridge.ui.components.LineState
import dev.simbridge.ui.components.LoadingRow
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PaperCard
import dev.simbridge.ui.components.PlainButton
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.Stem
import dev.simbridge.ui.components.SwitchEntry
import dev.simbridge.ui.components.Title
import dev.simbridge.ui.components.largeText
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Asleep
import dev.simbridge.ui.model.CheckupUi
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.FilesUi
import dev.simbridge.ui.model.Headline
import dev.simbridge.ui.model.HomeUi
import dev.simbridge.ui.model.Sound
import dev.simbridge.ui.model.Task
import dev.simbridge.ui.model.asleep
import dev.simbridge.ui.model.home
import dev.simbridge.ui.theme.Sim

@Composable
internal fun HomeScreen(facts: Facts, actions: Actions, open: (String) -> Unit) {
    val ui = home(facts)
    var turningOff by rememberSaveable { mutableStateOf(false) }
    Page(null, null) {
        Row(Modifier.padding(top = 16.dp).heightIn(min = 48.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            BrandMark(30.dp)
            Text("SimBridge", color = Sim.colors.text, style = MaterialTheme.typography.titleMedium)
        }
        Column(Modifier.padding(top = 14.dp, bottom = 22.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
            Title(headline(ui.headline))
            explanation(ui, facts)?.let { Body(it, Modifier.padding(top = 8.dp)) }
        }
        ui.task?.let {
            TaskCard(it, ui, facts, actions, open)
            Spacer(Modifier.height(22.dp))
        }

        DeviceCard(facts.device) { actions.ask(PermissionStep.PHONE) }
        Iphones(ui, facts, actions, open)

        Spacer(Modifier.height(28.dp))
        Group {
            Entry(
                stringResource(R.string.link_call_audio), Glyphs.Sound, soundWord(ui.sound),
                valueColor = if (ui.sound is Sound.Problem) Sim.colors.warning else Sim.colors.textSecondary,
            ) { open(if (ui.sound == Sound.Off && !facts.adbPaired) Route.GUIDE else Route.SOUND) }
            RowDivider()
            Entry(
                stringResource(R.string.sharing_title), Glyphs.Share, sharingShort(facts.sharing),
                valueColor = if (facts.sharing.state == SharingState.State.FAILED) Sim.colors.warning else Sim.colors.textSecondary,
            ) { open(Route.SHARING) }
            RowDivider()
            Entry(
                stringResource(R.string.perm_title), Glyphs.Shield,
                stringResource(R.string.count_of, PermissionStep.entries.count(facts::granted), PermissionStep.entries.size),
            ) { open(Route.PERMISSIONS) }
            RowDivider()
            SwitchEntry(stringResource(R.string.link_switch), Glyphs.Power, null, facts.linkEnabled) { if (it) actions.turnOn() else turningOff = true }
        }
        Spacer(Modifier.height(16.dp))
        Group {
            Entry(stringResource(R.string.files_title), Glyphs.Document, filesWord(facts), attention = FilesUi.asking(facts.link.files).isNotEmpty()) { open(Route.FILES) }
            RowDivider()
            Entry(stringResource(R.string.rules_title), Glyphs.Clock) { open(Route.RULES) }
            RowDivider()
            Entry(stringResource(R.string.mirror_title), Glyphs.Bell, mirrorWord(facts.extras.mirror)) { open(Route.MIRROR) }
            RowDivider()
            Entry(stringResource(R.string.controls_title), Glyphs.Gear, stringResource(if (facts.extras.controls.on) R.string.switched_on else R.string.switched_off)) { open(Route.CONTROLS) }
            RowDivider()
            Entry(stringResource(R.string.rows_title), Glyphs.Message, stringResource(if (facts.extras.rows.run { messages || calls }) R.string.switched_on else R.string.switched_off)) { open(Route.ROWS) }
        }
        Spacer(Modifier.height(16.dp))
        Group {
            Entry(stringResource(R.string.checkup_title), Glyphs.Checkup, checkupWord(facts)) { open(Route.CHECKUP) }
            RowDivider()
            Entry(stringResource(R.string.setup_title), Glyphs.Guide) { open(Route.SETUP) }
            RowDivider()
            Entry(stringResource(R.string.privacy_page), Glyphs.Lock) { open(Route.PRIVACY) }
            RowDivider()
            Entry(stringResource(R.string.about_title), Glyphs.Info) { open(Route.ABOUT) }
        }
    }
    if (turningOff) {
        Confirmation(
            stringResource(R.string.link_turn_off_question), stringResource(R.string.link_turn_off_text), stringResource(R.string.link_turn_off),
            onConfirm = actions::turnOff, onDismiss = { turningOff = false },
        )
    }
}

/** The line goes on to every paired iPhone. */
@Composable
private fun Iphones(ui: HomeUi, facts: Facts, actions: Actions, open: (String) -> Unit) {
    when (val phones = facts.phones) {
        Facts.Phones.Loading -> {
            Stem(LineState.IDLE, null, Sim.colors.textTertiary)
            Group { LoadingRow() }
        }
        Facts.Phones.Unreadable -> {
            Stem(LineState.BROKEN, null, Sim.colors.danger)
            PaperCard(stringResource(R.string.phones_title), stringResource(R.string.phones_unreadable), actions::readPhones)
        }
        is Facts.Phones.Loaded ->
            if (phones.list.isEmpty()) {
                Stem(LineState.IDLE, null, Sim.colors.textTertiary)
                PaperCard(stringResource(R.string.your_iphone), stringResource(R.string.phones_none)) { open(Route.IPHONES) }
            } else {
                phones.list.forEach { phone ->
                    val over = facts.link.connections[phone.id].orEmpty()
                    val state = if (over.isNotEmpty() && facts.linkEnabled) LineState.CARRIED else if (ui.headline in LOST) LineState.BROKEN else LineState.SEARCHING
                    val words = if (state == LineState.CARRIED) stringResource(LinkTexts.connection(over)) else stringResource(if (state == LineState.BROKEN) R.string.not_connected else R.string.looking)
                    Stem(state, words, if (state == LineState.BROKEN) Sim.colors.danger else Sim.colors.text)
                    val paired = stringResource(R.string.paired_on, dateText(phone.pairedAtMs))
                    PaperCard(stringResource(R.string.iphone), if (largeText) "$words\n$paired" else paired) { open(Route.IPHONES) }
                }
            }
    }
}

/** Only what is new. */
@Composable
private fun filesWord(facts: Facts): String? {
    val asking = FilesUi.asking(facts.link.files).size
    val open = FilesUi.open(facts.link.files).size
    return when {
        asking > 0 -> stringResource(R.string.files_word_asking)
        open > 0 -> pluralStringResource(R.plurals.files_word_open, open, open)
        else -> null
    }
}

/** Nothing before it was read. */
@Composable
private fun checkupWord(facts: Facts): String? {
    if (facts.checkup.isEmpty()) return null
    val count = CheckupUi.count(facts.checkup)
    return if (count == 0) stringResource(R.string.checkup_ok) else pluralStringResource(R.plurals.checkup_short, count, count)
}

private val LOST = setOf(Headline.OFF, Headline.FAILED, Headline.UNREACHABLE)

@Composable
private fun TaskCard(task: Task, ui: HomeUi, facts: Facts, actions: Actions, open: (String) -> Unit) {
    val shape = MaterialTheme.shapes.extraLarge
    Column(Modifier.fillMaxWidth().clip(shape).background(Sim.colors.surface).border(HairLine, Sim.colors.stroke, shape).padding(20.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Glyph(glyph(task), Modifier.size(22.dp), if (task in PROBLEMS) Sim.colors.warning else Sim.colors.text)
            Spacer(Modifier.size(10.dp))
            Text(taskTitle(task, ui), color = Sim.colors.text, style = MaterialTheme.typography.titleMedium)
        }
        Text(taskReason(task, ui, facts), Modifier.padding(top = 8.dp, bottom = 16.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        PrimaryButton(taskButton(task, ui)) {
            when (task) {
                Task.TURN_ON -> actions.turnOn()
                Task.RESTART_LINK -> actions.restartLink()
                Task.ALLOW_NEARBY -> actions.ask(PermissionStep.BLUETOOTH)
                Task.TURN_ON_BLUETOOTH -> actions.openBluetooth()
                Task.READ_PHONES -> actions.readPhones()
                Task.PAIR -> actions.pair()
                Task.ALLOW_MORE -> open(Route.PERMISSIONS)
                Task.UNRESTRICT, Task.ALLOW_SLEEP -> open(Route.SLEEP)
                Task.SET_UP_SOUND -> open(Route.GUIDE)
                Task.TURN_ON_SOUND -> actions.startSound()
                Task.FIX_SOUND -> fixSound(ui.sound, actions, open)
            }
        }
        when (task) {
            Task.SET_UP_SOUND, Task.TURN_ON_SOUND -> actions::soundLater
            Task.ALLOW_SLEEP -> actions::exemptLater
            else -> null
        }?.let { PlainButton(stringResource(R.string.not_now), Modifier.align(Alignment.CenterHorizontally), Sim.colors.textSecondary, onClick = it) }
    }
}

private val PROBLEMS = setOf(Task.RESTART_LINK, Task.ALLOW_NEARBY, Task.TURN_ON_BLUETOOTH, Task.READ_PHONES, Task.UNRESTRICT, Task.FIX_SOUND)

private fun glyph(task: Task) = when (task) {
    Task.TURN_ON -> Glyphs.Power
    Task.ALLOW_NEARBY, Task.TURN_ON_BLUETOOTH -> Glyphs.Bluetooth
    Task.PAIR -> Glyphs.Plus
    Task.ALLOW_MORE -> Glyphs.Shield
    Task.SET_UP_SOUND, Task.TURN_ON_SOUND -> Glyphs.Sound
    Task.ALLOW_SLEEP -> Glyphs.Moon
    Task.RESTART_LINK, Task.READ_PHONES, Task.UNRESTRICT, Task.FIX_SOUND -> Glyphs.Warning
}

internal fun fixSound(sound: Sound, actions: Actions, open: (String) -> Unit) {
    when ((sound as? Sound.Problem)?.reason) {
        Sound.Reason.NO_WIFI -> actions.openWifi()
        Sound.Reason.WIRELESS_DEBUGGING_OFF, Sound.Reason.SWITCHED_OFF, Sound.Reason.OTHER_WIFI, Sound.Reason.NOT_HERE -> actions.openDeveloperOptions()
        Sound.Reason.DEVELOPER_OFF, Sound.Reason.NOT_PAIRED -> open(Route.GUIDE)
        Sound.Reason.NOT_FOUND, Sound.Reason.NO_ANSWER, Sound.Reason.NOT_STARTED -> actions.restartSound()
        null -> open(Route.SOUND)
    }
}

@Composable
private fun headline(headline: Headline): String = stringResource(
    when (headline) {
        Headline.LOADING, Headline.STARTING -> R.string.home_starting
        Headline.OFF -> R.string.home_off
        Headline.FAILED -> R.string.home_failed
        Headline.UNREACHABLE -> R.string.home_unreachable
        Headline.UNPAIRED -> R.string.home_unpaired
        Headline.UNREADABLE -> R.string.home_unreadable
        Headline.WAITING -> R.string.home_waiting
        Headline.CONNECTED -> R.string.home_connected
        Headline.READY -> R.string.home_ready
    },
)

@Composable
private fun explanation(ui: HomeUi, facts: Facts): String? = when (ui.headline) {
    Headline.READY -> stringResource(if (asleep(facts) == Asleep.RUNS) R.string.home_ready_text else R.string.home_ready_sleep_text)
    Headline.CONNECTED -> stringResource(if (ui.sound == Sound.Ready) R.string.home_connected_text else R.string.home_connected_silent_text)
    Headline.WAITING -> stringResource(if (facts.wifi && facts.link.wifi) R.string.home_waiting_text else R.string.home_waiting_bluetooth_text)
    Headline.UNREACHABLE -> stringResource(R.string.home_unreachable_text)
    Headline.UNPAIRED -> stringResource(R.string.home_unpaired_text)
    Headline.OFF -> stringResource(R.string.home_off_text)
    Headline.FAILED, Headline.UNREADABLE, Headline.STARTING, Headline.LOADING -> null
}

@Composable
private fun taskTitle(task: Task, ui: HomeUi): String = when (task) {
    Task.TURN_ON -> stringResource(R.string.link_turn_on)
    Task.RESTART_LINK -> stringResource(R.string.task_restart)
    Task.ALLOW_NEARBY -> stringResource(R.string.task_nearby)
    Task.TURN_ON_BLUETOOTH -> stringResource(R.string.task_bluetooth)
    Task.READ_PHONES -> stringResource(R.string.task_read)
    Task.PAIR -> stringResource(R.string.pair_button)
    Task.ALLOW_MORE -> pluralStringResource(R.plurals.task_permissions, ui.missing, ui.missing)
    Task.UNRESTRICT -> stringResource(R.string.task_unrestrict)
    Task.ALLOW_SLEEP -> stringResource(R.string.task_sleep)
    Task.SET_UP_SOUND -> stringResource(R.string.call_audio_button)
    Task.TURN_ON_SOUND -> stringResource(R.string.task_sound_on)
    Task.FIX_SOUND -> stringResource(R.string.task_sound_fix)
}

@Composable
private fun taskReason(task: Task, ui: HomeUi, facts: Facts): String = when (task) {
    Task.TURN_ON -> stringResource(R.string.task_turn_on_text)
    Task.RESTART_LINK -> stringResource(if (facts.link.bluetooth == dev.simbridge.link.LinkState.Bluetooth.FAILED) R.string.task_restart_bluetooth_text else R.string.task_restart_text)
    Task.ALLOW_NEARBY -> stringResource(R.string.perm_bluetooth_reason)
    Task.TURN_ON_BLUETOOTH -> stringResource(if (ui.over.contains(TransportKind.TCP)) R.string.task_bluetooth_wifi_text else R.string.task_bluetooth_text)
    Task.READ_PHONES -> stringResource(R.string.task_read_text)
    Task.PAIR -> stringResource(R.string.task_pair_text)
    Task.ALLOW_MORE -> stringResource(R.string.task_permissions_text)
    Task.UNRESTRICT -> stringResource(R.string.sleep_restricted_text)
    Task.ALLOW_SLEEP -> stringResource(R.string.sleep_why)
    Task.SET_UP_SOUND -> stringResource(R.string.task_sound_setup_text)
    Task.TURN_ON_SOUND -> stringResource(R.string.task_sound_on_text)
    Task.FIX_SOUND -> soundSentence(ui.sound)
}

@Composable
private fun taskButton(task: Task, ui: HomeUi): String = stringResource(
    when (task) {
        Task.TURN_ON, Task.TURN_ON_SOUND -> R.string.turn_on
        Task.RESTART_LINK -> R.string.restart
        Task.ALLOW_NEARBY -> R.string.perm_allow
        Task.TURN_ON_BLUETOOTH -> R.string.open_bluetooth
        Task.READ_PHONES -> R.string.try_again
        Task.PAIR -> R.string.pair_show_code
        Task.ALLOW_MORE -> R.string.see_permissions
        Task.UNRESTRICT, Task.ALLOW_SLEEP, Task.SET_UP_SOUND -> R.string.see_how
        Task.FIX_SOUND -> fixWord(ui.sound)
    },
)
