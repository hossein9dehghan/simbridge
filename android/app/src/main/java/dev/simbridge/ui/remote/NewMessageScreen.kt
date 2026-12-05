package dev.simbridge.ui.remote

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.remote.store.Addresses
import dev.simbridge.remote.store.Contact
import dev.simbridge.remote.store.ContactNumber
import dev.simbridge.remote.text.Bidi
import dev.simbridge.remote.view.ContactSection
import dev.simbridge.ui.theme.Sim

/** To whom. [forward]: the text that goes with it. */
@Composable
internal fun NewMessageScreen(facts: RemoteFacts, forward: Boolean, onBack: () -> Unit, startQuery: String = "", onAddress: (String) -> Unit) {
    var query by rememberSaveable { mutableStateOf(startQuery) }
    val requester = remember { FocusRequester() }
    if (startQuery.isEmpty()) LaunchedEffect(Unit) { requester.requestFocus() }
    val people = remember(query, facts.directory) { recipients(ContactSection.filter(facts.directory.contacts, query), query) }
    val typed = Addresses.cleaned(query).takeIf { Addresses.canReply(it) && Addresses.digits(it).length >= 3 }
    RemotePage(stringResource(if (forward) R.string.r_forward_to else R.string.r_new_message), onBack) { space ->
        Column(Modifier.fillMaxSize().padding(space).imePadding(), horizontalAlignment = Alignment.CenterHorizontally) {
            OutlinedTextField(
                query, { query = it }, Modifier.widthIn(max = COLUMN).fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).focusRequester(requester),
                label = { Text(stringResource(R.string.r_recipient)) }, singleLine = true, shape = MaterialTheme.shapes.large,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text, imeAction = ImeAction.Go),
                keyboardActions = KeyboardActions(onAny = { (typed ?: people.singleOrNull()?.second?.number)?.let(onAddress) }),
            )
            LazyColumn(Modifier.widthIn(max = COLUMN).fillMaxSize()) {
                if (typed != null && facts.directory.of(typed) == null) item {
                    PersonRow(null, stringResource(R.string.r_send_to, numberText(typed)), "", facts) { onAddress(typed) }
                }
                items(people, key = { it.first.key + it.second.number }) { (contact, number) ->
                    PersonRow(contact, contact.name, labelText(number) + " · " + numberText(number.number), facts) { onAddress(number.number) }
                }
                if (people.isEmpty() && typed == null && query.isNotBlank()) item {
                    Text(stringResource(R.string.r_nobody_found), Modifier.fillMaxWidth().padding(24.dp), Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }
}

/** One row for each number; with digits typed, only those that have them. */
private fun recipients(contacts: List<Contact>, query: String): List<Pair<Contact, ContactNumber>> {
    val digits = Addresses.digits(query).trimStart('0').takeIf { it.length >= 2 && query.none(Char::isLetter) }
    return contacts.sortedByDescending { it.starred }.flatMap { c ->
        c.numbers.filter { Addresses.canReply(it.number) && (digits == null || digits in Addresses.digits(it.number)) }.distinctBy { Addresses.digits(it.number) }.map { c to it }
    }.take(200)
}

@Composable
internal fun PersonRow(contact: Contact?, title: String, detail: String, facts: RemoteFacts, trailing: @Composable () -> Unit = {}, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 64.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        Arrangement.Start, Alignment.CenterVertically,
    ) {
        Avatar(contact, title.takeIf { contact != null }.orEmpty(), 40.dp)
        Spacer(Modifier.size(16.dp))
        Column(Modifier.weight(1f)) {
            // Isolated: "Maya C." in a right-to-left list must not become ".Maya C".
            Text(Bidi.isolated(title), color = Sim.colors.text, maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyLarge)
            if (detail.isNotEmpty()) Text(detail, color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
        }
        trailing()
    }
}
