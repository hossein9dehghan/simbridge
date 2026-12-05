package dev.simbridge.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts

/** What the iPhone decides and this phone carries out: blocked callers and messages for later. Numbers and texts are not shown here. */
@Composable
internal fun RulesScreen(facts: Facts, actions: Actions, back: () -> Unit) {
    val rules = facts.link.screening
    val screening = facts.extras.screening
    Page(stringResource(R.string.rules_title), back) {
        Body(stringResource(R.string.rules_text), Modifier.padding(bottom = 8.dp))

        SectionTitle(stringResource(R.string.block_title))
        Group {
            Entry(
                stringResource(R.string.block_list), Glyphs.Close,
                if (rules.rules == 0) stringResource(R.string.block_none) else pluralStringResource(R.plurals.block_rules, rules.rules, rules.rules),
                detail = if (rules.paused) stringResource(R.string.block_paused) else null,
            )
            RowDivider()
            Entry(
                stringResource(R.string.block_screening), Glyphs.Shield,
                detail = stringResource(
                    when {
                        screening == SimBridgeLink.Screening.ACTIVE -> if (rules.rejects) R.string.block_active_text else R.string.block_active_unused_text
                        screening == SimBridgeLink.Screening.NOT_AVAILABLE -> R.string.block_unavailable_text
                        else -> R.string.block_not_allowed_text
                    },
                ),
            )
            if (screening == SimBridgeLink.Screening.NOT_ALLOWED) {
                Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) { PrimaryButton(stringResource(R.string.block_allow), onClick = actions::askScreening) }
            }
        }
        Footnote(stringResource(R.string.block_android_text))
        Footnote(stringResource(R.string.block_emergency_text))

        SectionTitle(stringResource(R.string.later_title))
        Group {
            Entry(
                stringResource(R.string.later_waiting), Glyphs.Clock,
                if (facts.link.scheduled == 0) stringResource(R.string.later_none) else pluralStringResource(R.plurals.later_count, facts.link.scheduled, facts.link.scheduled),
            )
            if (!facts.extras.exactAlarms) {
                RowDivider()
                Column(Modifier.fillMaxWidth().padding(16.dp), Arrangement.spacedBy(12.dp)) {
                    Body(stringResource(R.string.later_inexact_text))
                    PrimaryButton(stringResource(R.string.later_exact_button), onClick = actions::openExactAlarms)
                }
            }
        }
        Footnote(stringResource(R.string.later_text))
    }
}
