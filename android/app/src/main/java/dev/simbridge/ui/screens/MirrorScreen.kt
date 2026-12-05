package dev.simbridge.ui.screens

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import dev.simbridge.ui.components.LoadingRow
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.components.SwitchEntry
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.model.Mirror

/** Notifications of chosen apps on the iPhone: off, and no app, until the user wants it. */
@Composable
internal fun MirrorScreen(facts: Facts, actions: Actions, back: () -> Unit, restrictedStep: Boolean = Build.VERSION.SDK_INT >= 33) {
    val mirror = facts.extras.mirror
    var asking by rememberSaveable { mutableStateOf(false) }
    var codesOf by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) { actions.readApps() }
    Page(stringResource(R.string.mirror_title), back) {
        Body(stringResource(R.string.mirror_text), Modifier.padding(bottom = 20.dp))
        Group { SwitchEntry(stringResource(R.string.mirror_switch), Glyphs.Bell, stringResource(R.string.mirror_switch_text), mirror.on) { if (it) asking = true else actions.mirror(false) } }
        if (mirror.on && !mirror.allowed) {
            SectionTitle(stringResource(R.string.mirror_access))
            Group {
                Column(Modifier.fillMaxWidth().padding(20.dp), Arrangement.spacedBy(12.dp)) {
                    Body(stringResource(R.string.mirror_access_text))
                    PrimaryButton(stringResource(R.string.mirror_access_button), onClick = actions::openMirrorAccess)
                    if (restrictedStep) {
                        Body(stringResource(R.string.mirror_restricted_text))
                        SecondaryButton(stringResource(R.string.mirror_restricted_button), onClick = actions::openAppInfo)
                    }
                }
            }
        }
        if (mirror.on) {
            SectionTitle(stringResource(R.string.mirror_apps))
            Group {
                val apps = mirror.apps
                if (apps == null) LoadingRow()
                apps?.forEachIndexed { i, app ->
                    if (i > 0) RowDivider()
                    SwitchEntry(app.name, Glyphs.Message, null, app.chosen) { actions.mirrorApp(app.id, it) }
                    if (app.chosen) {
                        RowDivider()
                        SwitchEntry(
                            stringResource(R.string.mirror_codes), Glyphs.Lock, stringResource(if (app.codes) R.string.mirror_codes_on else R.string.mirror_codes_off, app.name), app.codes,
                        ) { if (it) codesOf = app.id else actions.mirrorCodes(app.id, false) }
                    }
                }
            }
            Footnote(stringResource(R.string.mirror_apps_text))
        }
        SectionTitle(stringResource(R.string.mirror_never))
        Group {
            Entry(stringResource(R.string.mirror_never_codes), Glyphs.Lock, detail = stringResource(R.string.mirror_never_codes_text))
            RowDivider()
            Entry(stringResource(R.string.mirror_never_kept), Glyphs.Shield, detail = stringResource(R.string.mirror_never_kept_text))
        }
    }
    if (asking) {
        Confirmation(
            stringResource(R.string.mirror_question), stringResource(R.string.mirror_question_text), stringResource(R.string.turn_on),
            onConfirm = { actions.mirror(true) }, onDismiss = { asking = false },
        )
    }
    codesOf?.let { id ->
        val name = mirror.apps?.firstOrNull { it.id == id }?.name.orEmpty()
        Confirmation(
            stringResource(R.string.mirror_codes_question, name), stringResource(R.string.mirror_codes_question_text), stringResource(R.string.mirror_codes_allow),
            onConfirm = { actions.mirrorCodes(id, true) }, onDismiss = { codesOf = null },
        )
    }
}

/** One word for Home. */
@Composable
internal fun mirrorWord(mirror: Mirror): String = stringResource(
    when {
        !mirror.on -> R.string.switched_off
        !mirror.allowed -> R.string.mirror_word_access
        else -> R.string.switched_on
    },
)
