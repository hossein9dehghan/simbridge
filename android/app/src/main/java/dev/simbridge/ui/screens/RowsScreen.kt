package dev.simbridge.ui.screens

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.components.SwitchEntry
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts

/** Reading and deleting from the iPhone: nothing until the user wants it. */
@Composable
internal fun RowsScreen(facts: Facts, actions: Actions, back: () -> Unit) {
    val rows = facts.extras.rows
    var askingMessages by rememberSaveable { mutableStateOf(false) }
    var askingCalls by rememberSaveable { mutableStateOf(false) }
    Page(stringResource(R.string.rows_title), back) {
        Body(stringResource(R.string.rows_text), Modifier.padding(bottom = 20.dp))
        Group {
            SwitchEntry(stringResource(R.string.rows_messages), Glyphs.Message, stringResource(R.string.rows_messages_text), rows.messages) {
                if (it) askingMessages = true else actions.allowMessages(false)
            }
        }
        if (rows.messages && !rows.messagesAllowed) Footnote(stringResource(if (rows.helper) R.string.rows_messages_refused else R.string.rows_messages_waits))
        Group {
            SwitchEntry(stringResource(R.string.rows_calls), Glyphs.Call, stringResource(R.string.rows_calls_text), rows.calls) {
                if (it) askingCalls = true else actions.allowCalls(false)
            }
        }
        if (rows.calls && !rows.callsAllowed) {
            Footnote(stringResource(R.string.rows_calls_refused))
            Group { Entry(stringResource(R.string.rows_calls_allow), Glyphs.Shield) { actions.allowCalls(true) } }
        }
        SectionTitle(stringResource(R.string.rows_how))
        Group { Entry(stringResource(R.string.rows_how_title), Glyphs.Info, detail = stringResource(R.string.rows_how_text)) }
        Footnote(stringResource(R.string.rows_kept))
    }
    if (askingMessages) {
        Confirmation(
            stringResource(R.string.rows_messages_question), stringResource(R.string.rows_messages_question_text), stringResource(R.string.turn_on),
            onConfirm = { actions.allowMessages(true) }, onDismiss = { askingMessages = false },
        )
    }
    if (askingCalls) {
        Confirmation(
            stringResource(R.string.rows_calls_question), stringResource(R.string.rows_calls_question_text), stringResource(R.string.turn_on),
            onConfirm = { actions.allowCalls(true) }, onDismiss = { askingCalls = false },
        )
    }
}
