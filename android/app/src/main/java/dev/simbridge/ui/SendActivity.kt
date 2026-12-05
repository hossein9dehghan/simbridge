package dev.simbridge.ui

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.ui.model.Facts
import dev.simbridge.ui.screens.SendScreen
import dev.simbridge.ui.screens.SendUi
import dev.simbridge.ui.theme.SimTheme
import java.util.concurrent.Executors

/**
 * "Send to iPhone" in other apps' share sheets. Exported, as it must be: whoever opens it can only offer content that it may read itself, and nothing
 * is copied before the user has seen this page, or chosen an iPhone in it. Other apps' permission to read ends with this page.
 */
class SendActivity : ComponentActivity() {
    private var ui by mutableStateOf<SendUi>(SendUi.Loading)
    private var uris = emptyList<Uri>()
    private val main = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        uris = shared(intent)
        setContent {
            SimTheme { SendScreen(ui, ::send, openApp = { startActivity(Intent(this, LinkActivity::class.java)); finish() }, close = ::finish) }
        }
        when {
            uris.isEmpty() -> ui = SendUi.Done(0, 0, 0, 1)
            !SimBridgeLink.isEnabled(this) -> ui = SendUi.LinkOff
            savedInstanceState != null -> finish() // it was under way before this page was made anew
            else -> readPhones()
        }
    }

    private fun readPhones() {
        val context = applicationContext
        linkIo.execute {
            val phones = try {
                SimBridgeLink.pairedPhones(context).map { Facts.Phone(it.id, it.pairedAtMs) }
            } catch (e: Exception) {
                logFailure("reading the paired iPhones", e)
                emptyList()
            }
            main.post { ui = if (phones.isEmpty()) SendUi.NoPhone else SendUi.Choose(uris.size, phones) }
        }
    }

    private fun send(phone: String) {
        if (ui !is SendUi.Choose) return
        val all = uris
        val context = applicationContext
        ui = SendUi.Preparing(0, all.size)
        copying.execute {
            val results = all.mapIndexed { i, uri ->
                main.post { if (ui is SendUi.Preparing) ui = SendUi.Preparing(i, all.size) }
                try {
                    SimBridgeLink.sendFile(context, phone, uri)
                } catch (e: Exception) {
                    logFailure("sharing", e)
                    SimBridgeLink.Sent.UNREADABLE
                }
            }
            main.post {
                ui = SendUi.Done(
                    results.count { it == SimBridgeLink.Sent.OK }, results.count { it == SimBridgeLink.Sent.TOO_LARGE }, results.count { it == SimBridgeLink.Sent.TOO_MANY },
                    results.count { it == SimBridgeLink.Sent.UNREADABLE },
                )
            }
        }
    }

    /** `content:` only: a `file:` address would be read with our rights, not with those of who shares it. */
    private fun shared(intent: Intent): List<Uri> {
        @Suppress("DEPRECATION") // its replacement is of API 33
        val all: List<Uri?> = when (intent.action) {
            Intent.ACTION_SEND -> listOf(if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else intent.getParcelableExtra(Intent.EXTRA_STREAM))
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java) else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)).orEmpty()
            else -> emptyList()
        }
        // Nor what only our own permissions open: nobody has those to share.
        return all.filterNotNull().filter { it.scheme == "content" && !ours(it.authority) }.distinct().take(MOST)
    }

    /** "0@sms" is the sms of user 0. */
    private fun ours(authority: String?): Boolean = authority.orEmpty().substringAfterLast('@').lowercase().let { it.startsWith(packageName) || it in OURS }

    private companion object {
        const val MOST = 20
        val OURS = setOf("sms", "mms", "mms-sms", "telephony", "call_log", "contacts", "com.android.contacts", "com.android.blockednumber", "settings")
        val copying = Executors.newSingleThreadExecutor { Thread(it, "simbridge-share").apply { isDaemon = true } }
    }
}
