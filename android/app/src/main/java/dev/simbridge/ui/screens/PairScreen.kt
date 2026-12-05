package dev.simbridge.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.ui.PairingProgress
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.BridgeHero
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.components.Title
import dev.simbridge.ui.theme.Sim

/** Room around the picture: the page's margins and the paper's own. */
internal const val QR_MARGIN_DP = 2 * (20 + 10)

/**
 * The pairing code. It is drawn by [drawCode], which draws nothing once the code is worthless: no state of this screen
 * holds it, so none can be saved.
 */
@Composable
internal fun PairScreen(progress: PairingProgress, codeSide: Int, drawCode: DrawScope.() -> Unit, onAgain: () -> Unit, onLeave: () -> Unit) {
    Page(
        if (progress is PairingProgress.Paired) null else stringResource(R.string.pair_title),
        onLeave.takeUnless { progress is PairingProgress.Paired },
        ambient = progress is PairingProgress.Paired,
        bottom = {
            if (progress.canTryAgain) PrimaryButton(stringResource(R.string.pair_again), onClick = onAgain)
            if (progress is PairingProgress.Paired) {
                PrimaryButton(stringResource(R.string.done), onClick = onLeave)
            } else {
                SecondaryButton(stringResource(if (progress.isOver) R.string.done else R.string.cancel), onClick = onLeave)
            }
        },
    ) {
        when (progress) {
            PairingProgress.Preparing, is PairingProgress.Showing -> {
                Body(stringResource(R.string.pair_explanation), Modifier.padding(bottom = 20.dp))
                Code(progress, codeSide, drawCode)
                Text(
                    stringResource(R.string.pair_once), Modifier.padding(top = 16.dp).fillMaxWidth(), Sim.colors.textSecondary,
                    textAlign = TextAlign.Center, style = MaterialTheme.typography.bodyMedium,
                )
            }
            PairingProgress.Paired -> {
                Spacer(Modifier.height(24.dp))
                BridgeHero(Modifier.fillMaxWidth().height(340.dp), linked = true)
                Column(Modifier.padding(top = 28.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
                    Title(stringResource(R.string.pair_done))
                    Body(stringResource(R.string.pair_done_text), Modifier.padding(top = 10.dp))
                }
            }
            PairingProgress.Expired -> Over(R.string.pair_expired, R.string.pair_expired_text)
            PairingProgress.TooManyFailures -> Over(R.string.pair_too_many, R.string.pair_too_many_text)
            PairingProgress.Cancelled -> Over(R.string.pair_cancelled, R.string.pair_cancelled_text)
            PairingProgress.Failed -> Over(R.string.pair_failed, R.string.pair_failed_text)
        }
    }
}

@Composable
private fun Over(title: Int, text: Int) {
    Column(Modifier.fillMaxWidth().padding(top = 8.dp).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }) {
        Glyph(Glyphs.Clock, Modifier.padding(bottom = 16.dp).size(40.dp), Sim.colors.textSecondary)
        Text(stringResource(title), color = Sim.colors.text, style = MaterialTheme.typography.titleLarge)
        Body(stringResource(text), Modifier.padding(top = 6.dp))
    }
}

/** Always dark on white paper, in both modes. */
@Composable
private fun Code(progress: PairingProgress, side: Int, drawCode: DrawScope.() -> Unit) {
    val label = stringResource(R.string.pair_picture)
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.widthIn(max = 420.dp).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(28.dp)).background(Color.White).semantics {
                contentDescription = label
                role = Role.Image
            },
            Alignment.Center,
        ) {
            if (progress is PairingProgress.Showing) {
                Canvas(Modifier.size(with(LocalDensity.current) { side.toDp() }), drawCode)
            } else if (!Sim.still) {
                CircularProgressIndicator(Modifier.size(34.dp), Color(0xFF0B0B0B), 3.dp, Color(0xFFE9E9E9))
            }
        }
        val words = if (progress is PairingProgress.Showing) {
            stringResource(R.string.pair_time_left, String.format(LocalConfiguration.current.locales[0], "%d:%02d", progress.secondsLeft / 60, progress.secondsLeft % 60))
        } else {
            stringResource(R.string.pair_preparing)
        }
        Text(words, Modifier.padding(top = 16.dp), Sim.colors.text, style = MaterialTheme.typography.titleMedium)
    }
}
