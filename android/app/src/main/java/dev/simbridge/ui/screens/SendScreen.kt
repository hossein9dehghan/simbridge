package dev.simbridge.ui.screens

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.LoadingRow
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.model.Facts

/** Where a share of other apps stands. */
internal sealed interface SendUi {
    data object Loading : SendUi

    /** Which iPhone? */
    data class Choose(val count: Int, val phones: List<Facts.Phone>) : SendUi
    data object NoPhone : SendUi
    data object LinkOff : SendUi
    data class Preparing(val done: Int, val count: Int) : SendUi
    data class Done(val sent: Int, val tooLarge: Int, val tooMany: Int, val unreadable: Int) : SendUi
}

@Composable
internal fun SendScreen(ui: SendUi, choose: (String) -> Unit, openApp: () -> Unit, close: () -> Unit) {
    Page(stringResource(R.string.send_title), close) {
        when (ui) {
            SendUi.Loading -> Group { LoadingRow() }
            SendUi.NoPhone -> {
                Body(stringResource(R.string.send_no_phone), Modifier.padding(bottom = 20.dp))
                PrimaryButton(stringResource(R.string.send_open_app), onClick = openApp)
            }
            SendUi.LinkOff -> {
                Body(stringResource(R.string.send_link_off), Modifier.padding(bottom = 20.dp))
                PrimaryButton(stringResource(R.string.send_open_app), onClick = openApp)
            }
            is SendUi.Choose -> {
                Body(pluralStringResource(R.plurals.send_which, ui.count, ui.count), Modifier.padding(bottom = 20.dp))
                Group {
                    ui.phones.forEachIndexed { i, phone ->
                        if (i > 0) RowDivider()
                        Entry(stringResource(R.string.iphone), Glyphs.Share, detail = stringResource(R.string.paired_on, dateText(phone.pairedAtMs))) { choose(phone.id) }
                    }
                }
            }
            is SendUi.Preparing -> {
                Body(pluralStringResource(R.plurals.send_preparing, ui.count, ui.done + 1, ui.count), Modifier.padding(bottom = 20.dp).semantics { liveRegion = LiveRegionMode.Polite })
                PrimaryButton(stringResource(R.string.send_wait), busy = true) {}
            }
            is SendUi.Done -> {
                Body(
                    listOfNotNull(
                        if (ui.sent > 0) pluralStringResource(R.plurals.send_done, ui.sent, ui.sent) else null,
                        if (ui.tooLarge > 0) stringResource(R.string.send_too_large) else null,
                        if (ui.tooMany > 0) stringResource(R.string.send_too_many) else null,
                        if (ui.unreadable > 0) stringResource(R.string.send_unreadable) else null,
                    ).joinToString("\n\n"),
                    Modifier.padding(bottom = 20.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
                PrimaryButton(stringResource(R.string.done), onClick = close)
            }
        }
    }
}
