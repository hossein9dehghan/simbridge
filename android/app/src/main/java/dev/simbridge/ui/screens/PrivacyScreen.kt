package dev.simbridge.ui.screens

import android.text.format.Formatter
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.theme.Sim
import kotlinx.coroutines.delay

/** Where data goes, counted live, and what is kept where. It says what each number can and cannot show. */
@Composable
internal fun PrivacyScreen(facts: Facts, actions: Actions, back: () -> Unit) {
    val p = facts.extras.privacy
    LaunchedEffect(Unit) {
        actions.readMobileData()
        while (true) {
            actions.readPrivacy()
            delay(1_000)
        }
    }
    Page(stringResource(R.string.privacy_page), back) {
        Body(stringResource(R.string.privacy_page_text), Modifier.padding(bottom = 8.dp))

        SectionTitle(stringResource(R.string.privacy_traffic))
        Group {
            Entry(stringResource(R.string.privacy_bluetooth), Glyphs.Bluetooth, bytes(p.bluetooth))
            RowDivider()
            Entry(stringResource(R.string.privacy_local), Glyphs.Wifi, bytes(p.local))
            RowDivider()
            Entry(
                stringResource(R.string.privacy_mobile), Glyphs.Globe, p.mobile?.let { bytes(it) } ?: stringResource(R.string.unknown),
                detail = stringResource(R.string.privacy_mobile_text), valueColor = if ((p.mobile ?: 0) > 0) Sim.colors.warning else Sim.colors.textSecondary,
            )
            RowDivider()
            Entry(
                stringResource(R.string.privacy_all), Glyphs.Info, p.all?.let { bytes(it) } ?: stringResource(R.string.unknown),
                detail = p.rest?.let { stringResource(R.string.privacy_rest, bytes(it)) },
            )
        }
        Footnote(stringResource(R.string.privacy_how))

        SectionTitle(stringResource(R.string.privacy_servers_title))
        Group {
            Entry(stringResource(R.string.privacy_servers), Glyphs.Lock, detail = stringResource(R.string.privacy_servers_text))
            RowDivider()
            Entry(stringResource(R.string.privacy_analytics), Glyphs.Shield, detail = stringResource(R.string.privacy_analytics_text))
            RowDivider()
            Entry(stringResource(R.string.privacy_permission), Glyphs.Info, detail = stringResource(R.string.privacy_permission_text))
        }

        SectionTitle(stringResource(R.string.privacy_kept_here))
        Group {
            KEPT_HERE.map { (title, text) -> title to dev.simbridge.ui.OldAndroidTexts.kept(text, facts.versions) }.forEachIndexed { i, (title, text) ->
                if (i > 0) RowDivider(16.dp)
                Entry(stringResource(title), detail = stringResource(text))
            }
        }
        SectionTitle(stringResource(R.string.privacy_kept_iphone))
        Group { Entry(stringResource(R.string.privacy_iphone), detail = stringResource(R.string.privacy_iphone_text)) }
        SectionTitle(stringResource(R.string.privacy_never))
        Group { Entry(stringResource(R.string.privacy_never_title), detail = stringResource(R.string.privacy_never_text)) }
        Footnote(stringResource(R.string.privacy_check))
    }
}

private val KEPT_HERE = listOf(
    R.string.privacy_kept_keys to R.string.privacy_kept_keys_text,
    R.string.privacy_kept_marks to R.string.privacy_kept_marks_text,
    R.string.privacy_kept_later to R.string.privacy_kept_later_text,
    R.string.privacy_kept_block to R.string.privacy_kept_block_text,
    R.string.privacy_kept_files to R.string.privacy_kept_files_text,
    R.string.privacy_kept_mirror to R.string.privacy_kept_mirror_text,
    R.string.privacy_kept_controls to R.string.privacy_kept_controls_text,
    R.string.privacy_kept_rows to R.string.privacy_kept_rows_text,
    R.string.vpn_title to R.string.privacy_kept_vpn_text,
    R.string.privacy_kept_history to R.string.privacy_kept_history_text,
)

@Composable
private fun bytes(n: Long): String = Formatter.formatShortFileSize(LocalContext.current, n)
