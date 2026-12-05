package dev.simbridge.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.ui.Route
import dev.simbridge.ui.components.BatteryLimitsPicture
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.NeverSleepingPicture
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.Title
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Asleep
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.asleep
import dev.simbridge.ui.theme.Sim

/** Why this phone's battery saving stands in the way; Android is asked from here only, below the reason. */
@Composable
internal fun SleepScreen(facts: Facts, actions: Actions, back: () -> Unit, onSamsung: Boolean = samsung) {
    val asleep = asleep(facts)
    val restricted = asleep == Asleep.RESTRICTED
    Page(stringResource(R.string.sleep_headline), back) {
        Body(stringResource(R.string.sleep_why), Modifier.padding(bottom = 20.dp))
        Group {
            Column(Modifier.fillMaxWidth().padding(20.dp)) {
                Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                    Glyph(if (restricted) Glyphs.Warning else Glyphs.Moon, Modifier.size(30.dp), if (restricted) Sim.colors.warning else Sim.colors.text)
                    Title(asleepWord(asleep), Modifier.padding(top = 12.dp), large = false)
                    Body(
                        stringResource(
                            when (asleep) {
                                Asleep.RUNS -> R.string.sleep_runs_text
                                Asleep.NOT_ASKED -> R.string.sleep_ask_text
                                Asleep.ASKED -> R.string.sleep_asked_text
                                Asleep.RESTRICTED -> R.string.sleep_restricted_text
                            },
                        ),
                        Modifier.padding(top = 6.dp),
                    )
                    if (restricted) Body(stringResource(R.string.sleep_restricted_how), Modifier.padding(top = 10.dp))
                }
                if (asleep != Asleep.RUNS) Spacer(Modifier.height(18.dp))
                when (asleep) {
                    Asleep.RUNS -> Unit
                    Asleep.NOT_ASKED -> PrimaryButton(stringResource(R.string.perm_allow), onClick = actions::exempt)
                    Asleep.ASKED -> PrimaryButton(stringResource(R.string.perm_open_settings), onClick = actions::openBatteryList)
                    Asleep.RESTRICTED -> PrimaryButton(stringResource(R.string.perm_open_settings), onClick = actions::openAppInfo)
                }
            }
        }
        if (!restricted) Footnote(stringResource(R.string.sleep_cost))

        if (onSamsung) {
            Title(stringResource(R.string.samsung_title), Modifier.padding(top = 28.dp, bottom = 8.dp), large = false)
            Body(stringResource(R.string.samsung_text), Modifier.padding(bottom = 16.dp))
            Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
                BatteryLimitsPicture()
                Body(stringResource(R.string.samsung_first))
                Spacer(Modifier.height(4.dp))
                NeverSleepingPicture()
                Body(stringResource(R.string.samsung_second))
                SecondaryButton(stringResource(R.string.open_battery), onClick = actions::openBattery)
            }
            Footnote(stringResource(R.string.samsung_unseen))
        }
    }
}

/** The way to [SleepScreen] from pages about permissions. */
@Composable
internal fun SleepEntry(facts: Facts, open: (String) -> Unit) {
    val asleep = asleep(facts)
    Entry(stringResource(R.string.sleep_title), Glyphs.Moon, detail = asleepWord(asleep), attention = asleep == Asleep.RUNS) { open(Route.SLEEP) }
}
