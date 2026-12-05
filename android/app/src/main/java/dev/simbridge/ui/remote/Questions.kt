package dev.simbridge.ui.remote

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import dev.simbridge.R
import dev.simbridge.remote.sync.RowSync
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.PlainButton
import dev.simbridge.ui.theme.Sim

@Composable
internal fun QuestionDialog(question: Question, facts: RemoteFacts, actions: PhoneActions, onDone: () -> Unit) = when (question) {
    is Question.Delete -> DeleteQuestion(question.what, facts, actions, onDone)
    is Question.Block -> Confirmation(
        stringResource(if (question.addresses.all { it.isEmpty() }) R.string.r_block_withheld_question else R.string.r_block_question),
        stringResource(R.string.r_block_text), stringResource(R.string.r_block), danger = true, onConfirm = { actions.block(question.addresses, true) }, onDismiss = onDone,
    )
    Question.CallsLater -> Tell(R.string.r_calls_later, stringResource(R.string.r_calls_later_text), onDone)
    is Question.CodesLater -> Tell(R.string.r_codes_later, stringResource(R.string.r_codes_later_text, RemoteWords.number(question.code, appLocale)), onDone)
    Question.Emergency -> Tell(R.string.r_emergency, stringResource(R.string.r_emergency_text), onDone)
}

@Composable
private fun Tell(title: Int, text: String, onDone: () -> Unit) = AlertDialog(
    onDismissRequest = onDone, title = { Text(stringResource(title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge) },
    text = { Column(scrolling()) { Text(text, style = MaterialTheme.typography.bodyMedium) } },
    confirmButton = { PlainButton(stringResource(R.string.done), onClick = onDone) }, containerColor = Sim.colors.surface, titleContentColor = Sim.colors.text, textContentColor = Sim.colors.textSecondary,
)

@Composable
private fun scrolling() = Modifier.verticalScroll(rememberScrollState())

/**
 * On both phones where the SIM phone allows it, and then the user knows that there is no way back; otherwise here only, and the user knows that too.
 */
@Composable
private fun DeleteQuestion(what: Deletion, facts: RemoteFacts, actions: PhoneActions, onDone: () -> Unit) {
    val allowed = if (what is Deletion.Calls) facts.rows.calls else facts.rows.messages
    // Allowed there, and wanted here: off until the user switches it on under Privacy.
    val allowedThere = allowed == RowSync.Allowed.ON && !facts.rows.needsUpdate
    val both = allowedThere && facts.deleteThere
    val title = when (what) {
        is Deletion.Messages -> pluralStringResource(R.plurals.r_delete_messages, what.ids.size, what.ids.size)
        is Deletion.Conversations -> pluralStringResource(R.plurals.r_delete_conversations, what.ids.size, what.ids.size)
        is Deletion.Calls -> what.ids?.let { pluralStringResource(R.plurals.r_delete_calls, it.size, it.size) } ?: stringResource(R.string.r_delete_all_calls_question)
    }
    AlertDialog(
        onDismissRequest = onDone, containerColor = Sim.colors.surface, titleContentColor = Sim.colors.text, textContentColor = Sim.colors.textSecondary,
        title = { Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleLarge) },
        text = {
            Column(scrolling()) {
                Text(
                    stringResource(
                        when {
                            allowedThere && !facts.deleteThere -> R.string.r_delete_here_switch
                            !both -> R.string.r_delete_here_text
                            !facts.connected -> R.string.r_delete_both_away
                            else -> R.string.r_delete_both_text
                        },
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                if (both && facts.connected) PlainButton(stringResource(R.string.r_delete_both), color = Sim.colors.danger) { onDone(); actions.delete(what, here = false) }
                PlainButton(stringResource(R.string.r_delete_here), color = if (both && facts.connected) Sim.colors.text else Sim.colors.danger) { onDone(); actions.delete(what, here = true) }
                PlainButton(stringResource(R.string.cancel), color = Sim.colors.textSecondary, onClick = onDone)
            }
        },
    )
}
