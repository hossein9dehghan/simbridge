package dev.simbridge.ui.remote

import android.Manifest
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.simbridge.remote.Remote
import dev.simbridge.remote.pairing.PairingProblem
import dev.simbridge.remote.pairing.ScannedCodes
import dev.simbridge.ui.theme.SimTheme
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Reads the code of the SIM phone with the camera, or takes it pasted or typed, and pairs. The code holds the secret: it is never saved or logged. */
class RemotePairActivity : ComponentActivity() {
    private val scope = MainScope()
    private val codes = ScannedCodes()
    private var stage by mutableStateOf<PairStage>(PairStage.Scanning)
    private var camera by mutableStateOf(false)
    private var pairing: Job? = null

    private val asked = registerForActivityResult(ActivityResultContracts.RequestPermission()) { camera = it }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 30) window.decorView.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        camera = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        setContent {
            SimTheme {
                RemotePairScreen(
                    stage, camera, onAllowCamera = { asked.launch(Manifest.permission.CAMERA) }, onCode = ::scanned, onPaste = ::paste, onTyped = { pair(ScannedCodes.cleaned(it)) },
                    onAgain = { stage = PairStage.Scanning }, onLeave = ::finish,
                )
            }
        }
    }

    private fun scanned(code: String) = runOnUiThread {
        if (stage !is PairStage.Scanning && stage !is PairStage.OtherCode) return@runOnUiThread
        when (val verdict = codes.scanned(code)) {
            is ScannedCodes.Verdict.Pair -> pair(verdict.code)
            ScannedCodes.Verdict.Other -> stage = PairStage.OtherCode
            ScannedCodes.Verdict.Ignore -> Unit
        }
    }

    /** Only with the user's touch. */
    private fun paste() {
        val text = getSystemService(ClipboardManager::class.java).primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        pair(ScannedCodes.cleaned(text.take(MAX)))
    }

    private fun pair(code: String) {
        if (pairing?.isActive == true) return
        stage = PairStage.Pairing
        if (!Remote.isOn(this)) Remote.enable(this)
        pairing = scope.launch {
            val problem = Remote.get(this@RemotePairActivity).link.pair(code)
            stage = if (problem == null) PairStage.Paired else PairStage.Failed(problem)
            codes.reset(mayRepeat = problem == PairingProblem.BUSY || problem == PairingProblem.CANCELLED)
        }
    }

    override fun onStart() {
        super.onStart()
        Remote.get(this).setForeground(true)
    }

    override fun onStop() {
        // Leaving ends it, as on the other phone.
        if (stage is PairStage.Pairing) Remote.get(this).link.cancelPairing()
        Remote.get(this).setForeground(false)
        super.onStop()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val MAX = 2_000
    }
}
