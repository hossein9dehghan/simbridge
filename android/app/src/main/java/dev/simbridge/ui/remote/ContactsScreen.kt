package dev.simbridge.ui.remote

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.toMutableStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.remote.store.Addresses
import dev.simbridge.remote.store.Contact
import dev.simbridge.remote.store.ContactEmail
import dev.simbridge.remote.store.ContactNumber
import dev.simbridge.remote.sync.Access
import dev.simbridge.remote.sync.ContactDraft
import dev.simbridge.remote.sync.SimChoices
import dev.simbridge.remote.text.TextLink
import dev.simbridge.remote.view.ContactSection
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.LoadingRow
import dev.simbridge.ui.components.largeText
import dev.simbridge.ui.theme.Sim
import java.text.Collator

internal interface ContactWays {
    fun open(key: String) = Unit
    fun edit(key: String) = Unit
    fun add(number: String?) = Unit

    /** To a contact that is there already. */
    fun addTo(number: String, key: String) = Unit
    fun message(address: String) = Unit
    fun block(addresses: List<String>) = Unit
}

/** The contacts of the SIM phone. [choosing]: a number is to be added to one of them. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun ContactsScreen(facts: RemoteFacts, actions: PhoneActions, ways: ContactWays, selected: String? = null, choosing: String? = null, onBack: (() -> Unit)? = null, startQuery: String? = null) {
    var query by rememberSaveable { mutableStateOf(startQuery) }
    val locale = appLocale
    val sections = remember(facts.directory, query, locale) {
        val collator = Collator.getInstance(locale)
        ContactSection.of(facts.directory.contacts, query.orEmpty(), collator::compare)
    }
    val favourites = if (query.isNullOrBlank() && choosing == null) facts.directory.contacts.filter { it.starred } else emptyList()
    val drafts = if (choosing == null) facts.saving.filter { it.state != ContactDraft.State.SAVED } else emptyList()
    Scaffold(
        topBar = {
            Column {
                if (query != null) SearchBar(query.orEmpty(), { query = it }, { query = null }, focus = startQuery == null)
                else TopAppBar(
                    title = { BarTitle(stringResource(if (choosing != null) R.string.r_choose_contact else R.string.r_contacts)) },
                    navigationIcon = { if (onBack != null) BackIcon(onBack) },
                    actions = { if (facts.directory.contacts.isNotEmpty()) BarButton(RemoteGlyphs.Search, stringResource(R.string.r_search)) { query = "" } },
                    colors = bar(MaterialTheme.colorScheme.background),
                )
                LocalLine.current()
            }
        },
        floatingActionButton = {
            if (choosing == null && query == null && facts.contactAccess != Access.DENIED) FloatingActionButton({ ways.add(null) }, containerColor = Sim.colors.ink, contentColor = Sim.colors.onInk) {
                Icon(Glyphs.Plus, stringResource(R.string.r_new_contact))
            }
        },
    ) { space ->
        when {
            !facts.loaded -> Column(Modifier.padding(space)) { repeat(5) { LoadingRow() } }
            facts.directory.contacts.isEmpty() && drafts.isEmpty() -> EmptyState(
                RemoteGlyphs.Contacts, stringResource(R.string.r_no_contacts), stringResource(if (facts.contactAccess == Access.DENIED) R.string.r_contacts_denied else R.string.r_no_contacts_text), Modifier.padding(space),
            )
            else -> LazyColumn(Modifier.fillMaxSize().padding(space), contentPadding = PaddingValues(bottom = 96.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (drafts.isNotEmpty()) {
                    item(key = "drafts") { RowHeading(stringResource(R.string.r_saving), Modifier.widthIn(max = COLUMN)) }
                    items(drafts, key = { "d" + it.id }) { DraftRow(it, facts, actions, ways) }
                }
                if (favourites.isNotEmpty()) {
                    item(key = "favourites") { RowHeading(stringResource(R.string.r_favourites), Modifier.widthIn(max = COLUMN)) }
                    items(favourites, key = { "f" + it.key }) { ContactRow(it, facts, it.key == selected) { ways.open(it.key) } }
                }
                for (section in sections) {
                    stickyHeader(key = "s" + section.letter) {
                        Text(
                            section.letter, Modifier.widthIn(max = COLUMN).fillMaxWidth().background(MaterialTheme.colorScheme.background).padding(horizontal = 16.dp, vertical = 6.dp).semantics { heading() },
                            Sim.colors.textSecondary, style = MaterialTheme.typography.titleSmall,
                        )
                    }
                    items(section.contacts, key = { it.key }) { c -> ContactRow(c, facts, c.key == selected) { if (choosing != null) ways.addTo(choosing, c.key) else ways.open(c.key) } }
                }
                if (sections.isEmpty() && !query.isNullOrBlank()) item {
                    Text(stringResource(R.string.r_nobody_found), Modifier.fillMaxWidth().padding(32.dp), Sim.colors.textSecondary, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

@Composable
private fun ContactRow(c: Contact, facts: RemoteFacts, selected: Boolean, onClick: () -> Unit) = Box(Modifier.widthIn(max = COLUMN).background(if (selected) Sim.colors.inkSoft else MaterialTheme.colorScheme.background)) {
    PersonRow(c, c.name, "", facts, trailing = { if (c.starred) Icon(RemoteGlyphs.StarFilled, stringResource(R.string.r_favourite), Modifier.size(16.dp), Sim.colors.textTertiary) }, onClick = onClick)
}

@Composable
private fun DraftRow(draft: ContactDraft, facts: RemoteFacts, actions: PhoneActions, ways: ContactWays) {
    var menu by remember { mutableStateOf(false) }
    val contact = facts.directory.contact(draft.wish.key)
    val name = when (val wish = draft.wish) {
        is ContactDraft.New -> wish.name
        is ContactDraft.Edit -> wish.name
        else -> contact?.name.orEmpty()
    }
    Box(Modifier.widthIn(max = COLUMN)) {
        PersonRow(contact, name, stringResource(draftText(draft.state)), facts) { menu = true }
        Menu(
            menu, { menu = false },
            listOfNotNull(
                if (draft.state == ContactDraft.State.CONFLICT || draft.state == ContactDraft.State.GONE) null else MenuItem(stringResource(R.string.try_again), Glyphs.Refresh) { actions.retryContact(draft.id) },
                if (draft.state == ContactDraft.State.CONFLICT) MenuItem(stringResource(R.string.r_edit_again), RemoteGlyphs.Write) { actions.discardContact(draft.id); ways.edit(draft.wish.key) } else null,
                MenuItem(stringResource(R.string.r_discard), RemoteGlyphs.Trash, danger = true) { actions.discardContact(draft.id) },
            ),
        )
    }
}

internal fun draftText(state: ContactDraft.State): Int = when (state) {
    ContactDraft.State.WAITING -> R.string.r_draft_waiting
    ContactDraft.State.NEEDS_PERMISSION -> R.string.r_draft_permission
    ContactDraft.State.NEEDS_UPDATE -> R.string.r_needs_update
    ContactDraft.State.REFUSED -> R.string.r_draft_refused
    ContactDraft.State.GONE -> R.string.r_draft_gone
    ContactDraft.State.CONFLICT -> R.string.r_draft_conflict
    ContactDraft.State.SAVED -> R.string.r_draft_saved
}

// ------------------------------------------------------------ one contact

/** A contact, or a number that is none ([contact] null). */
@Composable
internal fun ContactScreen(contact: Contact?, number: String, facts: RemoteFacts, actions: PhoneActions, ways: ContactWays, onBack: (() -> Unit)?) {
    val numbers = contact?.numbers?.distinctBy { Addresses.digits(it.number) } ?: listOf(ContactNumber(number))
    val addresses = numbers.map { it.number }
    val canReply = addresses.any(Addresses::canReply)
    // What is on its way counts here at once.
    val starred = facts.saving.mapNotNull { it.wish as? ContactDraft.Star }.lastOrNull { it.key == contact?.key }?.starred ?: (contact?.starred == true)
    val blocked = facts.blocks.rules.any { rule -> addresses.any(rule::matches) }
    RemotePage(
        "", onBack,
        actions = {
            if (contact != null) {
                BarButton(if (starred) RemoteGlyphs.StarFilled else RemoteGlyphs.Star, stringResource(if (starred) R.string.r_unstar else R.string.r_star)) { actions.saveContact(ContactDraft.Star(contact.key, !starred)) }
                if (contact.version.isNotEmpty()) BarButton(RemoteGlyphs.Write, stringResource(R.string.r_edit)) { ways.edit(contact.key) }
            }
        },
    ) { space ->
        LazyColumn(Modifier.fillMaxSize().padding(space), contentPadding = PaddingValues(bottom = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            item {
                Column(Modifier.widthIn(max = COLUMN).fillMaxWidth().padding(16.dp), Arrangement.spacedBy(4.dp), Alignment.CenterHorizontally) {
                    Avatar(contact, number, 112.dp)
                    Text(contact?.name ?: nameText(facts.directory, number), Modifier.padding(top = 8.dp).semantics { heading() }, Sim.colors.text, textAlign = TextAlign.Center, style = MaterialTheme.typography.headlineSmall)
                }
            }
            if (canReply && numbers.size == 1) item {
                SideBySide(
                    Modifier.widthIn(max = COLUMN).padding(horizontal = 16.dp, vertical = 8.dp),
                    { m -> BigAction(Glyphs.Call, stringResource(R.string.r_call), m) { actions.call(addresses.first()) } },
                    { m -> BigAction(Glyphs.Message, stringResource(R.string.r_message), m) { ways.message(addresses.first()) } },
                    { m -> BigAction(RemoteGlyphs.Copy, stringResource(R.string.r_copy), m) { actions.copy(addresses.first()) } },
                )
            }
            items(numbers, key = { "n" + it.row + it.number }) { n -> NumberRow(n, actions, ways, plain = numbers.size == 1) }
            items(contact?.emails.orEmpty(), key = { "e" + it.row + it.address }) { e ->
                Box(Modifier.widthIn(max = COLUMN)) { ActionRow(e.address, RemoteGlyphs.Mail, detail = labelText(e.kind.ifEmpty { e.label })) { actions.open(TextLink(0, 0, TextLink.Kind.MAIL, e.address)) } }
            }
            item {
                HorizontalDivider(Modifier.padding(vertical = 8.dp), color = Sim.colors.stroke)
                Column(Modifier.widthIn(max = COLUMN)) {
                    if (contact == null && canReply) {
                        ActionRow(stringResource(R.string.r_new_contact), Glyphs.Plus) { ways.add(number) }
                        if (facts.directory.contacts.isNotEmpty()) ActionRow(stringResource(R.string.r_add_to_contact), Glyphs.Person) { ways.addTo(number, "") }
                    }
                    if (canReply && facts.showsSims) SimWish(addresses, facts, actions)
                    if (blocked) ActionRow(stringResource(R.string.r_unblock), RemoteGlyphs.Block) { actions.block(addresses, false) }
                    else if (addresses.any { it.isNotEmpty() }) ActionRow(stringResource(R.string.r_block), RemoteGlyphs.Block, danger = true) { ways.block(addresses) }
                }
            }
        }
    }
}

@Composable
private fun NumberRow(n: ContactNumber, actions: PhoneActions, ways: ContactWays, plain: Boolean) = Row(
    Modifier.widthIn(max = COLUMN).fillMaxWidth().heightIn(min = 64.dp).padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Glyph(Glyphs.Call, Modifier.size(24.dp), Sim.colors.textSecondary)
    Spacer(Modifier.size(20.dp))
    Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
        Text(numberText(n.number), color = Sim.colors.text, style = MaterialTheme.typography.bodyLarge)
        if (n.row != 0L || n.label.isNotEmpty()) Text(labelText(n), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
    }
    if (!plain && Addresses.canReply(n.number)) {
        IconButton({ actions.call(n.number) }, Modifier.size(48.dp)) { Icon(Glyphs.Call, stringResource(R.string.r_call_name, numberText(n.number)), tint = Sim.colors.text) }
        IconButton({ ways.message(n.number) }, Modifier.size(48.dp)) { Icon(Glyphs.Message, stringResource(R.string.r_message_name, numberText(n.number)), tint = Sim.colors.text) }
    }
}

@Composable
private fun SimWish(addresses: List<String>, facts: RemoteFacts, actions: PhoneActions) {
    var open by remember { mutableStateOf(false) }
    val wish = addresses.firstNotNullOfOrNull { SimChoices.of(facts.sims, it) }?.takeIf { w -> facts.info.sims.any { it.subscription == w } }
    Box {
        Entry(stringResource(R.string.r_sim_wish), Glyphs.Sim, if (wish == null) stringResource(R.string.r_sim_any) else simName(facts, wish)) { open = true }
        Menu(
            open, { open = false },
            listOf(MenuItem(stringResource(R.string.r_sim_any)) { actions.chooseSim(addresses, null) }) +
                facts.info.sims.map { sim -> MenuItem(simName(facts, sim.subscription)) { actions.chooseSim(addresses, sim.subscription) } },
        )
    }
}

// ------------------------------------------------------------ editing

private val NUMBER_KINDS = listOf("mobile", "home", "work", "main", "other")
private val MAIL_KINDS = listOf("home", "work", "mobile", "other")

/** One line of the editor: what it was is kept with it, so that what was not touched stays as it is there. */
internal class EditorLine(val row: Long, text: String, label: String, private val kind: String = "", private val first: String = label) {
    var text by mutableStateOf(text)
    var label by mutableStateOf(label)

    /** Android's own kinds in the words of this phone, as long as they were not changed. */
    val shown get() = if (label == first && kind.isNotEmpty()) kind else label

    companion object {
        val Saver = listSaver<SnapshotStateList<EditorLine>, Any>(
            save = { list -> list.flatMap { listOf(it.row, it.text, it.label, it.kind, it.first) } },
            restore = { saved -> saved.chunked(5).map { EditorLine(it[0] as Long, it[1] as String, it[2] as String, it[3] as String, it[4] as String) }.toMutableStateList() },
        )
    }
}

/** Decides what is saved. Without Compose, so that every case has a test. */
internal object ContactEditing {
    fun numbers(lines: List<EditorLine>): List<ContactNumber> = lines.filter { Addresses.digits(it.text).isNotEmpty() }.map { ContactNumber(it.text.trim(), label = it.label, row = it.row) }
    fun emails(lines: List<EditorLine>): List<ContactEmail> = lines.filter { it.text.isNotBlank() }.map { ContactEmail(it.text.trim(), it.label, it.row) }
    private fun isMail(text: String) = '@' in text && text.length in 3..200 && text.none(Char::isWhitespace)

    /** Null: nothing that could be saved, or nothing changed. [add]: a number more for a contact that is there. */
    fun wish(contact: Contact?, name: String, numbers: List<EditorLine>, emails: List<EditorLine>): ContactDraft.Wish? {
        val n = numbers(numbers)
        val e = emails(emails)
        val clean = name.trim()
        if (clean.isEmpty() || clean.length > 200 || n.isEmpty() || n.size > 20 || n.any { it.number.length > 64 } || e.size > 20 || e.any { !isMail(it.address) }) return null
        if (contact == null) return ContactDraft.New(clean, n)
        val before = contact.numbers.map { ContactNumber(it.number, label = it.label, row = it.row) }
        val mails = contact.emails.map { ContactEmail(it.address, it.label, it.row) }
        if (clean == contact.name && n == before && e == mails) return null
        // Not more than what was asked for: a contact that cannot be edited can get a number.
        if (contact.version.isEmpty()) return (n - before.toSet()).takeIf { it.isNotEmpty() && clean == contact.name && before.all(n::contains) }?.let { ContactDraft.AddNumbers(contact.key, it) }
        return ContactDraft.Edit(contact.key, contact.version, clean, n, e)
    }
}

/** [contact] null: a new one. [number]: comes with it. */
@Composable
internal fun ContactEditorScreen(contact: Contact?, number: String?, facts: RemoteFacts, actions: PhoneActions, onBack: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(contact?.name.orEmpty()) }
    val numbers = rememberSaveable(saver = EditorLine.Saver) {
        mutableStateListOf<EditorLine>().apply {
            contact?.numbers?.forEach { add(EditorLine(it.row, it.number, it.label, it.kind)) }
            if (number != null || isEmpty()) add(EditorLine(0, number.orEmpty(), "mobile"))
        }
    }
    val emails = rememberSaveable(saver = EditorLine.Saver) { mutableStateListOf<EditorLine>().apply { contact?.emails?.forEach { add(EditorLine(it.row, it.address, it.label, it.kind)) } } }
    val wish = ContactEditing.wish(contact, name, numbers, emails)
    RemotePage(
        stringResource(if (contact == null) R.string.r_new_contact else R.string.r_edit_contact), onBack,
        actions = { TextButton({ wish?.let { actions.saveContact(it) { kept -> if (kept) onBack() } } }, Modifier.heightIn(min = 48.dp), enabled = wish != null) { Text(stringResource(R.string.r_save)) } },
    ) { space ->
        Column(Modifier.fillMaxSize().padding(space).imePadding().verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
            Column(Modifier.widthIn(max = COLUMN).fillMaxWidth().padding(16.dp), Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.r_name)) }, singleLine = true, keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words))
                numbers.forEach { line -> Line(line, R.string.r_phone, NUMBER_KINDS, KeyboardType.Phone) { numbers.remove(line) } }
                if (numbers.size < 20) TextButton({ numbers.add(EditorLine(0, "", "mobile")) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.r_add_phone)) }
                if (contact == null || contact.version.isNotEmpty()) {
                    if (contact != null) {
                        emails.forEach { line -> Line(line, R.string.r_mail, MAIL_KINDS, KeyboardType.Email) { emails.remove(line) } }
                        if (emails.size < 20) TextButton({ emails.add(EditorLine(0, "", "home")) }, Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.r_add_mail)) }
                    }
                }
                Text(stringResource(if (facts.connected) R.string.r_editor_text else R.string.r_editor_text_later), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun Line(line: EditorLine, title: Int, kinds: List<String>, keyboard: KeyboardType, onRemove: () -> Unit) {
    val field: @Composable (Modifier) -> Unit = { m ->
        OutlinedTextField(
            line.text, { line.text = it }, m, label = { Text(stringResource(title)) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = keyboard, autoCorrectEnabled = false),
            textStyle = TextStyle(textDirection = TextDirection.Ltr).merge(MaterialTheme.typography.bodyLarge.copy(textDirection = TextDirection.Ltr)),
        )
    }
    val kind: @Composable () -> Unit = {
        var open by remember { mutableStateOf(false) }
        val label = stringResource(R.string.r_kind)
        Box {
            TextButton({ open = true }, Modifier.heightIn(min = 48.dp).widthIn(min = 64.dp).semantics { contentDescription = label }) { Text(labelText(line.shown), color = Sim.colors.text) }
            Menu(open, { open = false }, (kinds + listOfNotNull(line.label.takeIf { it.isNotEmpty() && line.shown.lowercase() !in kinds })).map { k -> MenuItem(labelText(k)) { line.label = k } })
        }
    }
    val remove: @Composable () -> Unit = { IconButton(onRemove, Modifier.size(48.dp)) { Icon(Glyphs.Close, stringResource(R.string.r_remove)) } }
    if (largeText) Column {
        field(Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            kind()
            Spacer(Modifier.weight(1f))
            remove()
        }
    } else Row(verticalAlignment = Alignment.CenterVertically) {
        field(Modifier.weight(1f))
        kind()
        remove()
    }
}
