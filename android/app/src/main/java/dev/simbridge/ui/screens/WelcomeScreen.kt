package dev.simbridge.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.BrandMark
import dev.simbridge.ui.components.BridgeHero
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.Title
import dev.simbridge.ui.components.largeText
import dev.simbridge.ui.theme.Sim

@Composable
internal fun WelcomeScreen(onStart: () -> Unit) {
    val room = LocalConfiguration.current.screenHeightDp
    Page(null, null, ambient = true, bottom = {
        PrimaryButton(stringResource(R.string.welcome_start), onClick = onStart)
        Text(
            stringResource(R.string.welcome_direct), Modifier.fillMaxWidth().padding(top = 4.dp), Sim.colors.textSecondary,
            textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall,
        )
    }) {
        Spacer(Modifier.height(20.dp))
        BridgeHero(Modifier.fillMaxWidth().height((room * if (largeText) 0.3f else 0.46f).dp.coerceIn(180.dp, 420.dp)))
        Row(Modifier.padding(top = 20.dp, bottom = 14.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            BrandMark(30.dp)
            Text("SimBridge", color = Sim.colors.text, style = MaterialTheme.typography.titleMedium)
        }
        Title(stringResource(R.string.welcome_title))
        Body(stringResource(R.string.welcome_text), Modifier.padding(top = 12.dp))
    }
}
