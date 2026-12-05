package dev.simbridge.ui

import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.ComposeView
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.ui.screens.PairScreen
import dev.simbridge.ui.screens.QR_MARGIN_DP
import dev.simbridge.ui.theme.SimTheme

/**
 * Shows the pairing QR. Its content holds the pairing secret: it exists only as pixels of this window, is never logged,
 * saved or put into an intent, and is worthless once the screen is left.
 */
class PairActivity : ComponentActivity() {
    private val main = Handler(Looper.getMainLooper())
    private val tick = Runnable { check() }

    /** Read while drawing only, so that what is gone is never drawn again. */
    private var bitmap by mutableStateOf<Bitmap?>(null)
    private var side by mutableIntStateOf(0)
    private var progress by mutableStateOf<PairingProgress>(PairingProgress.Preparing)

    /** Counts pairings, so that late results of an earlier one are ignored. */
    private var round = 0
    private var openedAt: Long? = null
    private var opened = false

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(FLAG_SECURE or FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 30) window.decorView.importantForContentCapture = View.IMPORTANT_FOR_CONTENT_CAPTURE_NO_EXCLUDE_DESCENDANTS
        val content = ComposeView(this).apply {
            isSaveEnabled = false
            setContent {
                SimTheme {
                    PairScreen(
                        progress, side, drawCode = { bitmap?.let { drawImage(it.asImageBitmap()) } },
                        onAgain = ::open, onLeave = ::finish,
                    )
                }
            }
        }
        setContentView(content)
        // Restored by the system after the process died: that pairing is over, and a new one needs a tap.
        if (savedInstanceState != null) finish() else open()
    }

    override fun onPause() {
        super.onPause()
        // At once, not in onStop, which may come after the next pairing has begun.
        if (isFinishing) end()
    }

    override fun onStop() {
        super.onStop()
        end()
        finish()
    }

    private fun open() {
        end()
        val mine = ++round
        openedAt = null
        opened = true
        show(PairingProgress.Preparing)
        val before = SystemClock.elapsedRealtime()
        val metrics = resources.displayMetrics
        val room = minOf(metrics.widthPixels, metrics.heightPixels, (420 * metrics.density).toInt()) - (QR_MARGIN_DP * metrics.density).toInt()
        linkIo.execute {
            val fresh = try {
                val qr = QrCode.encode(SimBridgeLink.openPairing(applicationContext).build().toByteArray())
                QrPicture.pixels(qr, room).let { Bitmap.createBitmap(it.argb, it.side, it.side, Bitmap.Config.ARGB_8888) }
            } catch (e: Exception) {
                logFailure("opening the pairing", e)
                null
            }
            main.post {
                if (mine != round || !opened) return@post fresh?.recycle() ?: Unit
                if (fresh == null) {
                    end()
                    return@post show(PairingProgress.Failed)
                }
                bitmap = fresh
                openedAt = before
                side = fresh.width
                check()
            }
        }
    }

    /** Asks twice a second whether the code is still valid. */
    private fun check() {
        val mine = round
        linkIo.execute {
            val ended = try {
                SimBridgeLink.pairingEnded(applicationContext)
            } catch (e: Exception) {
                logFailure("checking the pairing", e)
                null // the countdown still ends it
            }
            main.post {
                if (mine != round || !opened) return@post
                val progress = PairingProgress.of(openedAt, SystemClock.elapsedRealtime(), ended)
                if (progress is PairingProgress.Showing) main.postDelayed(tick, 500) else end()
                show(progress)
            }
        }
    }

    /** Makes the code worthless and removes it from the screen. */
    private fun end() {
        main.removeCallbacks(tick)
        val old = bitmap
        bitmap = null
        old?.recycle()
        if (!opened) return
        opened = false
        val context = applicationContext
        linkIo.execute {
            try {
                SimBridgeLink.closePairing(context)
            } catch (e: Exception) {
                logFailure("closing the pairing", e)
            }
        }
    }

    private fun show(progress: PairingProgress) {
        this.progress = progress
    }
}
