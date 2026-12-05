package dev.simbridge.ui.screens

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.ui.Route
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.BrandMark
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SectionTitle
import dev.simbridge.ui.model.Actions
import dev.simbridge.ui.theme.Sim
import java.io.IOException

/** The licence files of this repository, packed as they are (see `CopyLicences` in build.gradle.kts). */
internal enum class Licence(val file: String, val title: Int, val detail: Int?) {
    NOTICE("NOTICE.txt", R.string.licence_notice, R.string.licence_notice_text),
    APACHE("LICENSE-Apache-2.txt", R.string.licence_apache, R.string.licence_apache_text),
    OFL("OFL-1.txt", R.string.licence_ofl, R.string.licence_ofl_text),
}

@Composable
internal fun AboutScreen(actions: Actions, open: (String) -> Unit, back: () -> Unit) {
    val context = LocalContext.current
    Page(stringResource(R.string.about_title), back) {
        Row(Modifier.padding(bottom = 18.dp).semantics(mergeDescendants = true) {}, Arrangement.spacedBy(16.dp), Alignment.CenterVertically) {
            BrandMark(56.dp)
            Column {
                Text("SimBridge", color = Sim.colors.text, style = MaterialTheme.typography.titleLarge)
                Text(stringResource(R.string.version, version(context)), color = Sim.colors.textSecondary, style = MaterialTheme.typography.bodyMedium)
            }
        }
        Body(stringResource(R.string.about_text))

        SectionTitle(stringResource(R.string.privacy_title))
        Group {
            Entry(stringResource(R.string.privacy_direct), Glyphs.Lock, detail = stringResource(R.string.privacy_direct_text))
            RowDivider()
            Entry(stringResource(R.string.privacy_store), Glyphs.Shield, detail = stringResource(R.string.privacy_store_text)) { open(Route.PRIVACY) }
        }

        SectionTitle(stringResource(R.string.report_section))
        Group { Entry(stringResource(R.string.report_title), Glyphs.Document, detail = stringResource(R.string.report_entry)) { open(Route.REPORT) } }

        SectionTitle(stringResource(R.string.language_title))
        Group { Entry(stringResource(R.string.language), Glyphs.Globe, stringResource(R.string.language_name), onClick = actions::openLanguage) }

        SectionTitle(stringResource(R.string.role_title))
        Group { Entry(stringResource(R.string.role_sim), Glyphs.Sim, detail = stringResource(R.string.role_now), onClick = actions::openRole) }

        SectionTitle(stringResource(R.string.licences_title))
        Group {
            Licence.entries.forEachIndexed { i, licence ->
                if (i > 0) RowDivider()
                Entry(stringResource(licence.title), Glyphs.Document, detail = licence.detail?.let { stringResource(it) }) { open(Route.LICENCE + licence.name) }
            }
        }
        Footnote(stringResource(R.string.licences_text))
    }
}

/** English, like the texts themselves. */
@Composable
internal fun LicenceScreen(name: String, back: () -> Unit) {
    val licence = Licence.entries.firstOrNull { it.name == name } ?: Licence.NOTICE
    val context = LocalContext.current
    val text = remember(licence) { licenceText(context, licence) }
    Page(stringResource(licence.title), back) {
        if (text == null) {
            Body(stringResource(R.string.licence_missing))
        } else {
            Group {
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    SelectionContainer {
                        Text(text, Modifier.fillMaxWidth().padding(18.dp), Sim.colors.textSecondary, textAlign = TextAlign.Left, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

/** Lines that were broken for a wide page flow again; only the breaks change, never a word. */
internal fun flow(text: String): String {
    val out = StringBuilder()
    var before = ""
    for (line in text.lines()) {
        val goesOn = before.length >= 56 && line.isNotBlank() && indent(line) == indent(before) && !line.trimStart().startsWith("http") && !before.trimStart().startsWith("http")
        if (goesOn) out.append(' ').append(line.trim()) else out.append(if (out.isEmpty()) "" else "\n").append(line.trim())
        before = line
    }
    return out.replace(Regex("\n{3,}"), "\n\n").replace(Regex("\n[=-]{8,}\n"), "\n").trim()
}

private fun indent(line: String) = line.length - line.trimStart().length

internal fun licenceText(context: Context, licence: Licence): String? = try {
    context.assets.open("licences/${licence.file}").bufferedReader().use { flow(it.readText()) }
} catch (_: IOException) {
    null
}

internal fun version(context: Context): String = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()
