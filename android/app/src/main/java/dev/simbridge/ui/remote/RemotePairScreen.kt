package dev.simbridge.ui.remote

import android.view.TextureView
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import dev.simbridge.R
import dev.simbridge.remote.pairing.PairingProblem
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.BridgeHero
import dev.simbridge.ui.components.Glyph
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.theme.Sim

/** Where the pairing stands. */
internal sealed interface PairStage {
    data object Scanning : PairStage

    /** A QR code that is none of ours was seen. */
    data object OtherCode : PairStage
    data object Pairing : PairStage
    data object Paired : PairStage
    data class Failed(val problem: PairingProblem) : PairStage
}

internal fun pairingText(problem: PairingProblem): Int = when (problem) {
    PairingProblem.NOT_A_CODE -> R.string.remote_pair_not_a_code
    PairingProblem.NEWER_APP -> R.string.remote_pair_newer
    PairingProblem.EXPIRED -> R.string.remote_pair_expired
    PairingProblem.BLUETOOTH_OFF -> R.string.remote_pair_bluetooth_off
    PairingProblem.BLUETOOTH_NOT_ALLOWED -> R.string.remote_pair_bluetooth_denied
    PairingProblem.THIS_PHONE -> R.string.remote_pair_this_phone
    PairingProblem.CANCELLED -> R.string.remote_pair_cancelled
    PairingProblem.NO_ANSWER, PairingProblem.BUSY -> R.string.remote_pair_no_answer
}

@Composable
internal fun RemotePairScreen(
    stage: PairStage, camera: Boolean, onAllowCamera: () -> Unit, onCode: (String) -> Unit, onPaste: () -> Unit, onTyped: (String) -> Unit, onAgain: () -> Unit, onLeave: () -> Unit,
    preview: @Composable () -> Unit = { CameraPreview(onCode) },
) {
    var typing by remember { mutableStateOf(false) }
    // Not saveable: it is the secret.
    var text by remember { mutableStateOf("") }
    val scans = stage is PairStage.Scanning || stage is PairStage.OtherCode
    Page(stringResource(if (stage is PairStage.Paired) R.string.remote_pair_done else R.string.remote_pair), onLeave.takeUnless { stage is PairStage.Paired }, ambient = stage is PairStage.Paired, bottom = {
        when {
            stage is PairStage.Paired -> PrimaryButton(stringResource(R.string.done), onClick = onLeave)
            stage is PairStage.Failed -> PrimaryButton(stringResource(R.string.try_again), onClick = onAgain)
            scans && typing -> {
                PrimaryButton(stringResource(R.string.remote_pair_go), enabled = text.isNotBlank()) { onTyped(text) }
                SecondaryButton(stringResource(R.string.remote_pair_scan)) { typing = false }
            }
            scans -> {
                if (!camera) PrimaryButton(stringResource(R.string.remote_pair_allow_camera), onClick = onAllowCamera)
                SecondaryButton(stringResource(R.string.remote_pair_paste), onClick = onPaste)
                SecondaryButton(stringResource(R.string.remote_pair_type)) { typing = true }
            }
        }
    }) {
        when (stage) {
            PairStage.Scanning, PairStage.OtherCode -> {
                Body(stringResource(if (stage is PairStage.OtherCode) R.string.remote_pair_other_code else R.string.remote_pair_how), Modifier.padding(bottom = 20.dp))
                if (typing) {
                    OutlinedTextField(
                        text, { text = it.take(2_000) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.remote_pair_field)) },
                        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, keyboardType = KeyboardType.Password), minLines = 3,
                    )
                } else if (camera) {
                    val label = stringResource(R.string.remote_pair_camera)
                    Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(MaterialTheme.shapes.extraLarge).semantics { contentDescription = label }) { preview() }
                }
            }
            PairStage.Pairing -> Box(Modifier.fillMaxWidth().height(240.dp), Alignment.Center) {
                if (Sim.still) Glyph(Glyphs.Refresh, Modifier.size(40.dp), Sim.colors.text) else CircularProgressIndicator(color = Sim.colors.text)
            }
            PairStage.Paired -> {
                Spacer(Modifier.height(24.dp))
                BridgeHero(Modifier.fillMaxWidth().height(340.dp), linked = true)
                Body(stringResource(R.string.remote_pair_done_text))
            }
            is PairStage.Failed -> Body(stringResource(pairingText(stage.problem)))
        }
    }
}

@Composable
private fun CameraPreview(onCode: (String) -> Unit) {
    val context = LocalContext.current
    val camera = remember { QrCamera(context.applicationContext, onCode) }
    DisposableEffect(camera) { onDispose { camera.close() } }
    AndroidView({ TextureView(it).also(camera::show) }, Modifier.fillMaxSize())
}
