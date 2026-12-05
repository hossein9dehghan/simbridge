package dev.simbridge.ui.remote

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.simbridge.R
import dev.simbridge.remote.Remote
import dev.simbridge.ui.theme.Sim
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Other apps' share sheets open it in the role "second phone" (enabled with the role, off as it comes). It copies what is shared, so that it can be offered to the SIM
 * phone, whose user accepts it there. Nothing else is done with it, and nothing of it is logged.
 */
class RemoteShareActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            RemoteTheme {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.r_files_preparing), Modifier.padding(24.dp), Sim.colors.text)
                }
            }
        }
        // Not again after a change of the configuration: the first one is still copying.
        if (savedInstanceState != null) return
        val uris = shared(intent)
        val remote = Remote.get(this)
        if (uris.isEmpty() || remote.link.phones.value.isEmpty()) {
            Toast.makeText(this, if (uris.isEmpty()) R.string.r_files_nothing else R.string.r_files_pair_first, Toast.LENGTH_LONG).show()
            return finish()
        }
        // The phone's store opens with the connection.
        if (Remote.isOn(this)) Remote.enable(this)
        // The right to read them ends with this screen: copied before it closes.
        lifecycleScope.launch {
            val phone = withTimeoutOrNull(OPEN_MS) { remote.phone.filterNotNull().first() }
            val problem = if (phone == null) R.string.files_failed else uris.mapNotNull { RemoteFiles.offer(this@RemoteShareActivity, phone.files, it) }.firstOrNull()?.let(RemoteFiles::problem)
            Toast.makeText(this@RemoteShareActivity, problem ?: R.string.r_files_offered_there, Toast.LENGTH_LONG).show()
            if (problem == null) startActivity(Intent(this@RemoteShareActivity, RemoteActivity::class.java).putExtra(RemoteActivity.SETTING, RemoteSettings.FILES).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            finish()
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
        return all.filterNotNull().filter { it.scheme == "content" && !it.authority.orEmpty().substringAfterLast('@').startsWith(packageName) }.distinct().take(MOST)
    }

    private companion object {
        const val MOST = 20
        const val OPEN_MS = 10_000L
    }
}
