package dev.simbridge.ui.remote

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.remote.sync.BlockList
import dev.simbridge.remote.sync.Checkup
import dev.simbridge.remote.sync.InternetSharing
import dev.simbridge.remote.sync.PhoneControls
import dev.simbridge.remote.sync.RequestProblem
import dev.simbridge.remote.sync.Rule
import dev.simbridge.remote.sync.RowSync
import dev.simbridge.remote.text.Bidi
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.BrandMark
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.PillButton
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.components.SwitchEntry
import dev.simbridge.ui.remote.notify.NoticeSettings
import dev.simbridge.ui.screens.Licence
import dev.simbridge.ui.screens.licenceText
import dev.simbridge.ui.screens.version
import dev.simbridge.ui.theme.Sim

/** What a settings page may use. */
internal class SettingsScope(val facts: RemoteFacts, val actions: PhoneActions, val open: (String) -> Unit, val openThread: (Long) -> Unit, val back: (() -> Unit)?)

/** One row of the settings and the page behind it. */
internal class SettingsEntry(
    val route: String,
    val section: Section,
    val glyph: ImageVector?,
    val title: Int,
    val value: @Composable (RemoteFacts) -> String? = { null },
    /** Not there when it can do nothing. */
    val shown: (RemoteFacts) -> Boolean = { true },
    val page: @Composable SettingsScope.() -> Unit,
) {
    enum class Section { PHONE, PEOPLE, THIS_PHONE, ABOUT }
}

/** All of them, in their order. Later parts (controls, sharing, files, ring, check-up, mirrored notifications, backup, reject texts) add theirs here, and nothing else. */
internal object RemoteSettings {
    const val CONNECTION = "connection"
    const val NOTICES = "notices"
    const val CONTROLS = "controls"
    const val SHARING = "sharing"
    const val FILES = "files"
    const val RING = "ring"
    const val CHECKUP = "checkup"
    const val MIRROR = "mirror"
    const val BACKUP = "backup"
    const val CALLS = "calls"

    val entries: List<SettingsEntry> = listOf(
        SettingsEntry(
            CONNECTION, SettingsEntry.Section.PHONE, Glyphs.Sim, R.string.remote_switch,
            value = { stringResource(RemoteTexts.headline(it.link)) },
        ) { RemoteHomeScreen(facts.link, actions, back) },
        SettingsEntry(
            CONTROLS, SettingsEntry.Section.PHONE, Glyphs.Gear, R.string.r_controls, shown = { !it.controls.needsUpdate },
            value = { if (it.controls.access == PhoneControls.Access.SWITCHED_OFF) stringResource(R.string.switched_off) else null },
        ) { ControlsPage() },
        SettingsEntry(
            SHARING, SettingsEntry.Section.PHONE, Glyphs.Wifi, R.string.sharing_title, shown = { it.sharing.problem != InternetSharing.Problem.NEEDS_UPDATE },
            value = { f -> f.sharing.hotspot?.takeIf { it.isOn || it.bluetooth?.phase?.isOn == true }?.let { stringResource(R.string.switched_on) } },
        ) { SharingPage() },
        SettingsEntry(
            FILES, SettingsEntry.Section.PHONE, Glyphs.Document, R.string.files_title, shown = { !it.files.needsUpdate },
            value = { if (it.files.waiting.isEmpty()) null else String.format(appLocale, "%d", it.files.waiting.size) },
        ) { FilesPage() },
        SettingsEntry(RING, SettingsEntry.Section.PHONE, Glyphs.Sound, R.string.r_ring, shown = { it.ringer.problem != RequestProblem.NEEDS_UPDATE }) { RingPage() },
        SettingsEntry(
            CHECKUP, SettingsEntry.Section.PHONE, Glyphs.Checkup, R.string.checkup_title, shown = { it.checkup.problem != RequestProblem.NEEDS_UPDATE },
            value = { f -> f.checkup.report?.attention?.count { it.severity >= Checkup.Severity.WARNING }?.takeIf { it > 0 }?.let { String.format(appLocale, "%d", it) } },
        ) { CheckupPage() },
        SettingsEntry("both", SettingsEntry.Section.PHONE, RemoteGlyphs.Trash, R.string.r_both, shown = { it.rows != RowSync.State() }) { BothPage() },
        SettingsEntry(
            "scheduled", SettingsEntry.Section.PEOPLE, Glyphs.Clock, R.string.r_scheduled,
            value = { if (it.scheduled.isEmpty()) null else String.format(appLocale, "%d", it.scheduled.size) }, shown = { !it.cannotSchedule },
        ) { ScheduledPage() },
        SettingsEntry(
            "blocked", SettingsEntry.Section.PEOPLE, RemoteGlyphs.Block, R.string.r_blocked,
            value = { if (it.blocks.rules.isEmpty()) null else String.format(appLocale, "%d", it.blocks.rules.size) },
        ) { BlockedPage() },
        SettingsEntry(
            CALLS, SettingsEntry.Section.THIS_PHONE, Glyphs.Call, R.string.r_calls,
            value = { if (it.callNeeds.isEmpty()) null else String.format(appLocale, "%d", it.callNeeds.size) },
        ) { CallsPage() },
        SettingsEntry(
            NOTICES, SettingsEntry.Section.THIS_PHONE, Glyphs.Bell, R.string.r_notices,
            value = { if (it.noticesAllowed) null else stringResource(R.string.r_not_allowed) },
        ) { NoticesPage() },
        SettingsEntry(
            "sleep", SettingsEntry.Section.THIS_PHONE, Glyphs.Moon, R.string.sleep_title,
            value = { stringResource(if (it.exempt) R.string.perm_granted else R.string.perm_missing) },
        ) { SleepPage() },
        SettingsEntry(
            MIRROR, SettingsEntry.Section.THIS_PHONE, Glyphs.Bell, R.string.r_mirror,
            value = { stringResource(if (it.mirror.enabled) R.string.switched_on else R.string.switched_off) },
        ) { MirrorPage() },
        SettingsEntry(BACKUP, SettingsEntry.Section.THIS_PHONE, Glyphs.Document, R.string.r_backup) { BackupPage() },
        SettingsEntry("privacy", SettingsEntry.Section.THIS_PHONE, Glyphs.Lock, R.string.privacy_page) { PrivacyPage() },
        SettingsEntry("about", SettingsEntry.Section.ABOUT, Glyphs.Info, R.string.about_title) { AboutPage() },
    ) + Licence.entries.map { licence -> SettingsEntry(LICENCE + licence.name, SettingsEntry.Section.ABOUT, null, licence.title, shown = { false }) { LicencePage(licence) } }

    const val LICENCE = "licence-"
}

@Composable
internal fun SettingsScreen(facts: RemoteFacts, actions: PhoneActions, selected: String? = null, open: (String) -> Unit) = RemotePage(stringResource(R.string.r_settings), null, ground = Sim.colors.background) { space ->
    SettingsColumn(Modifier.padding(space)) {
        for (section in SettingsEntry.Section.entries) {
            val rows = RemoteSettings.entries.filter { it.section == section && it.shown(facts) }
            if (rows.isEmpty() && section != SettingsEntry.Section.THIS_PHONE) continue
            Spacer(Modifier.size(if (section == SettingsEntry.Section.PHONE) 8.dp else 16.dp))
            Group {
                rows.forEachIndexed { i, entry ->
                    if (i > 0) RowDivider()
                    Entry(stringResource(entry.title), entry.glyph, entry.value(facts), attention = entry.route == selected) { open(entry.route) }
                }
                if (section == SettingsEntry.Section.THIS_PHONE) {
                    RowDivider()
                    Entry(stringResource(R.string.language), Glyphs.Globe, stringResource(R.string.language_name), onClick = actions::openLanguage)
                    RowDivider()
                    Entry(stringResource(R.string.role_title), Glyphs.Gear, detail = stringResource(R.string.role_second), onClick = actions::role)
                }
            }
        }
        Spacer(Modifier.size(32.dp))
    }
}

/** A settings page: a title, and rows on sheets. */
@Composable
internal fun SettingsScope.Sheet(title: Int, content: @Composable () -> Unit) = RemotePage(stringResource(title), back, ground = Sim.colors.background) { space ->
    SettingsColumn(Modifier.padding(space)) {
        content()
        Spacer(Modifier.size(32.dp))
    }
}

@Composable
internal fun SettingsColumn(modifier: Modifier, content: @Composable () -> Unit) =
    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = 640.dp).fillMaxWidth().padding(horizontal = 16.dp)) { content() }
    }

// ------------------------------------------------------------ the pages of this part

@Composable
private fun SettingsScope.NoticesPage() = Sheet(R.string.r_notices) {
    val s = facts.notices
    if (!facts.noticesAllowed) {
        Body(stringResource(R.string.r_notices_denied), Modifier.padding(bottom = 12.dp))
        PrimaryButton(stringResource(R.string.perm_allow), Modifier.padding(bottom = 16.dp), onClick = actions::allowNotices)
    }
    Group {
        SwitchEntry(stringResource(R.string.r_messages), Glyphs.Message, null, s.messages) { actions.setNotices(s.copy(messages = it)) }
        RowDivider()
        SwitchEntry(stringResource(R.string.r_missed_title), Glyphs.Call, null, s.missed) { actions.setNotices(s.copy(missed = it)) }
        RowDivider()
        SwitchEntry(stringResource(R.string.r_battery_title), Glyphs.Power, stringResource(R.string.r_battery_text), s.battery) { actions.setNotices(s.copy(battery = it)) }
    }
    SectionTitle(stringResource(R.string.r_content))
    Group {
        NoticeSettings.Content.entries.forEachIndexed { i, content ->
            if (i > 0) RowDivider(16.dp)
            Choice(
                stringResource(
                    when (content) {
                        NoticeSettings.Content.ALWAYS -> R.string.r_content_always
                        NoticeSettings.Content.UNLOCKED -> R.string.r_content_unlocked
                        NoticeSettings.Content.NEVER -> R.string.r_content_never
                    },
                ),
                s.content == content,
            ) { actions.setNotices(s.copy(content = content)) }
        }
    }
    Footnote(stringResource(R.string.r_content_text))
    Group { Entry(stringResource(R.string.r_notice_system), Glyphs.Gear, detail = stringResource(R.string.r_notice_system_text)) { actions.openNoticeSettings() } }
}

@Composable
internal fun Choice(text: String, on: Boolean, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().selectable(on, role = Role.RadioButton, onClick = onClick).heightIn(min = 56.dp).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
) {
    RadioButton(on, null)
    Text(text, Modifier.padding(start = 16.dp), Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun SettingsScope.CallsPage() = Sheet(R.string.r_calls) {
    CallSetupSection(facts.callNeeds, facts.hasTelecom, actions::openCallSetting)
    if (!facts.hasTelecom) return@Sheet
    Spacer(Modifier.size(16.dp))
    SectionTitle(stringResource(R.string.r_reject_texts))
    // Three places, also when fewer are kept: an empty one is not offered.
    val texts = (facts.rejectTexts + List(3) { "" }).take(3)
    Group {
        texts.forEachIndexed { i, text ->
            if (i > 0) RowDivider()
            PlainField(text, { value -> actions.setRejectTexts(texts.toMutableList().also { it[i] = value.take(160) }) }, stringResource(R.string.r_reject_text_hint), Modifier.fillMaxWidth())
        }
    }
    Footnote(stringResource(R.string.r_reject_texts_text))
}

@Composable
private fun SettingsScope.SleepPage() = Sheet(R.string.sleep_title) {
    Body(stringResource(R.string.r_sleep_why), Modifier.padding(bottom = 16.dp))
    Group { Entry(stringResource(R.string.r_sleep_entry), Glyphs.Moon, stringResource(if (facts.exempt) R.string.perm_granted else R.string.perm_missing), attention = facts.exempt) }
    if (!facts.exempt) PrimaryButton(stringResource(R.string.perm_allow), Modifier.padding(top = 16.dp), onClick = actions::exempt)
    Footnote(stringResource(R.string.sleep_cost))
}

@Composable
private fun SettingsScope.BothPage() = Sheet(R.string.r_both) {
    Body(stringResource(R.string.r_both_text), Modifier.padding(bottom = 16.dp))
    @Composable
    fun word(allowed: RowSync.Allowed) = stringResource(
        when (allowed) {
            RowSync.Allowed.ON -> R.string.switched_on
            RowSync.Allowed.NOT_YET -> R.string.r_not_yet
            RowSync.Allowed.OFF -> R.string.switched_off
            RowSync.Allowed.UNKNOWN -> R.string.unknown
        },
    )
    Group {
        Entry(stringResource(R.string.r_messages), Glyphs.Message, word(facts.rows.messages))
        RowDivider()
        Entry(stringResource(R.string.r_calls), Glyphs.Call, word(facts.rows.calls))
        RowDivider()
        Entry(stringResource(R.string.r_contacts), RemoteGlyphs.Contacts, facts.rows.contacts?.let { stringResource(if (it) R.string.switched_on else R.string.switched_off) } ?: stringResource(R.string.unknown))
    }
    Footnote(stringResource(if (facts.rows.needsUpdate) R.string.r_needs_update else R.string.r_both_how))
}

@Composable
private fun SettingsScope.ScheduledPage() = Sheet(R.string.r_scheduled) {
    if (facts.scheduled.isEmpty()) Body(stringResource(R.string.r_scheduled_none))
    facts.scheduled.forEach { text ->
        Group(Modifier.padding(bottom = 12.dp)) {
            Entry(nameText(facts.directory, text.address), if (text.state.isOver) RemoteGlyphs.Error else Glyphs.Clock, detail = Bidi.isolated(text.text) + "\n" + laterState(text, facts)) { openThread(text.thread) }
            RowDivider()
            Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), Arrangement.spacedBy(8.dp)) {
                laterItems(text, actions).forEach { item -> PillButton(item.text, primary = false, label = item.text, onClick = item.onClick) }
            }
        }
    }
}

@Composable
private fun SettingsScope.BlockedPage() = Sheet(R.string.r_blocked) {
    val state = facts.blocks
    var removing by rememberSaveable { mutableStateOf<String?>(null) }
    Body(stringResource(if (state.needsUpdate) R.string.r_blocked_here_only else R.string.r_blocked_text), Modifier.padding(bottom = 16.dp))
    state.conflict?.let {
        NoteCard(stringResource(R.string.r_blocked_conflict), stringResource(R.string.r_blocked_conflict_text))
        Row(Modifier.padding(bottom = 16.dp), Arrangement.spacedBy(8.dp)) {
            PillButton(stringResource(R.string.r_blocked_keep_mine)) { actions.settleBlocks(true) }
            PillButton(stringResource(R.string.r_blocked_keep_theirs), primary = false) { actions.settleBlocks(false) }
        }
    }
    if (state.rules.isEmpty()) Body(stringResource(R.string.r_blocked_none)) else Group {
        state.rules.forEachIndexed { i, rule ->
            if (i > 0) RowDivider(16.dp)
            Entry(ruleText(rule, facts), detail = stringResource(if (rule.calls && rule.messages) R.string.r_blocked_both else if (rule.calls) R.string.r_blocked_calls else R.string.r_blocked_messages)) { removing = rule.id }
        }
    }
    val status = when {
        state.refused -> R.string.r_blocked_refused
        !state.onPhone -> R.string.r_blocked_waiting
        state.pausedUntilMs > facts.now -> R.string.r_blocked_paused
        state.rejectsOnPhone && state.screening == BlockList.Screening.ACTIVE -> R.string.r_blocked_rejects
        else -> null
    }
    if (status != null) Footnote(stringResource(status))
    if (facts.aside.isNotEmpty()) {
        SectionTitle(stringResource(R.string.r_aside))
        Group {
            facts.aside.forEachIndexed { i, c ->
                if (i > 0) RowDivider(16.dp)
                Entry(nameText(facts.directory, c.address), detail = Bidi.isolated(c.lastText.take(80)), value = listDate(c.lastDateMs, facts.now)) { openThread(c.id) }
            }
        }
    }
    state.rules.firstOrNull { it.id == removing }?.let { rule ->
        Confirmation(stringResource(R.string.r_unblock_question), ruleText(rule, facts), stringResource(R.string.r_unblock), onConfirm = { actions.block(listOf(rule.value), false) }, onDismiss = { removing = null })
    }
}

@Composable
private fun ruleText(rule: Rule, facts: RemoteFacts): String = when (rule.kind) {
    Rule.Kind.NUMBER -> nameText(facts.directory, rule.value)
    Rule.Kind.PREFIX -> stringResource(R.string.r_blocked_prefix, numberText(rule.value))
    Rule.Kind.SENDER -> rule.value
    Rule.Kind.WITHHELD -> stringResource(R.string.r_blocked_withheld)
}

@Composable
private fun SettingsScope.PrivacyPage() = Sheet(R.string.privacy_page) {
    var deleting by rememberSaveable { mutableStateOf(false) }
    Body(stringResource(R.string.r_privacy_text), Modifier.padding(bottom = 4.dp))
    SectionTitle(stringResource(R.string.r_privacy_deleting))
    Group {
        SwitchEntry(stringResource(R.string.r_privacy_delete_there), RemoteGlyphs.Trash, stringResource(R.string.r_privacy_delete_there_text), facts.deleteThere) { actions.setDeleteThere(it) }
    }
    Footnote(
        stringResource(
            when {
                facts.rows.messages == RowSync.Allowed.ON || facts.rows.calls == RowSync.Allowed.ON -> R.string.r_privacy_delete_allowed
                else -> R.string.r_privacy_delete_not_allowed
            },
        ),
    )
    SectionTitle(stringResource(R.string.privacy_kept_here))
    Group {
        listOf(
            R.string.r_kept_texts to R.string.r_kept_texts_text, R.string.r_kept_pictures to R.string.r_kept_pictures_text, R.string.r_kept_wishes to R.string.r_kept_wishes_text,
            R.string.r_kept_files to R.string.r_kept_files_text, R.string.r_kept_mirror to R.string.r_kept_mirror_text,
            R.string.r_kept_keys to R.string.r_kept_keys_text, R.string.r_kept_history to R.string.r_kept_history_text,
        ).map { (title, text) -> title to dev.simbridge.ui.OldAndroidTexts.kept(text, dev.simbridge.checkup.AndroidCheckup.versions) }.forEachIndexed { i, (title, text) ->
            if (i > 0) RowDivider(16.dp)
            Entry(stringResource(title), detail = stringResource(text))
        }
    }
    SectionTitle(stringResource(R.string.r_kept_there))
    Group { Entry(stringResource(R.string.remote_sim_phone), detail = stringResource(R.string.r_kept_there_text)) }
    SectionTitle(stringResource(R.string.privacy_servers_title))
    Group {
        Entry(stringResource(R.string.privacy_servers), Glyphs.Lock, detail = stringResource(R.string.r_privacy_direct))
        RowDivider()
        Entry(stringResource(R.string.privacy_analytics), Glyphs.Shield, detail = stringResource(R.string.privacy_analytics_text))
    }
    if (facts.link.phones.isNotEmpty()) {
        Spacer(Modifier.size(24.dp))
        PrimaryButton(stringResource(R.string.r_delete_all), danger = true) { deleting = true }
        Footnote(stringResource(R.string.r_delete_all_text))
    }
    if (deleting) Confirmation(
        stringResource(R.string.r_delete_all_question), stringResource(R.string.r_delete_all_explained), stringResource(R.string.r_delete_all), danger = true,
        onConfirm = { facts.link.phones.forEach { actions.unpair(it.id) } }, onDismiss = { deleting = false },
    )
}

@Composable
private fun SettingsScope.AboutPage() = Sheet(R.string.about_title) {
    val context = LocalContext.current
    Row(Modifier.padding(vertical = 12.dp).semantics(mergeDescendants = true) {}, Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
        BrandMark(56.dp)
        Column {
            Text("SimBridge", color = Sim.colors.text, style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.version, version(context)), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        }
    }
    Body(stringResource(R.string.r_about_text))
    SectionTitle(stringResource(R.string.licences_title))
    Group {
        Licence.entries.forEachIndexed { i, licence ->
            if (i > 0) RowDivider()
            Entry(stringResource(licence.title), Glyphs.Document, detail = licence.detail?.let { stringResource(it) }) { open(RemoteSettings.LICENCE + licence.name) }
        }
    }
    Footnote(stringResource(R.string.licences_text))
}

/** English, like the texts themselves. */
@Composable
private fun SettingsScope.LicencePage(licence: Licence) = Sheet(licence.title) {
    val text = licenceText(LocalContext.current, licence)
    if (text == null) Body(stringResource(R.string.licence_missing)) else LeftToRight {
        Text(text, Modifier.fillMaxWidth(), Sim.colors.textSecondary, style = MaterialTheme.typography.bodySmall)
    }
}

/** How many are unread, for the tab. */
@Composable
internal fun unreadWords(count: Int): String = pluralStringResource(R.plurals.r_unread_count, count, count)
