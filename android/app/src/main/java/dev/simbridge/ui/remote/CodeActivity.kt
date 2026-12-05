package dev.simbridge.ui.remote

import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import dev.simbridge.R
import dev.simbridge.remote.Remote
import dev.simbridge.remote.sync.RequestProblem
import dev.simbridge.remote.sync.ServiceCode
import dev.simbridge.remote.sync.ServiceCodeRunner
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.Mono
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.SecondaryButton
import dev.simbridge.ui.theme.Sim
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * A service code of the carrier (USSD), run by the SIM phone once, after the user's yes to this very code (device.md). The answer stays in memory while it is looked at.
 * Not exported: only the keypad and the numbers in texts open it ([CallDoor.codes]).
 */
class CodeActivity : ComponentActivity() {
    private val remote by lazy { Remote.get(this) }
    private val none = MutableStateFlow<ServiceCodeRunner.Run?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val code = ServiceCode.cleaned(intent.getStringExtra(CODE).orEmpty())
        val subscription = intent.getIntExtra(SIM, 0)
        setContent {
            RemoteTheme {
                val phone by remote.phone.collectAsState()
                val run by (phone?.codes?.run ?: none).collectAsState()
                val connected = remote.link.state.collectAsState().value.phase == dev.simbridge.remote.link.RemoteState.Phase.CONNECTED
                CodePage(code, ServiceCode.kind(code), run?.takeIf { it.code == code }, connected, onRun = { changes ->
                    val runner = phone?.codes ?: return@CodePage
                    lifecycleScope.launch { runner.start(code, subscription, changes) }
                }, onDone = {
                    phone?.codes?.dismiss()
                    finish()
                })
            }
        }
    }

    override fun onStart() {
        super.onStart()
        remote.setForeground(true)
    }

    override fun onStop() {
        remote.setForeground(false)
        super.onStop()
    }

    companion object {
        private const val CODE = "code"
        private const val SIM = "sim"

        fun run(context: Context, code: String, subscription: Int) =
            context.startActivity(Intent(context, CodeActivity::class.java).putExtra(CODE, code).putExtra(SIM, subscription).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

@Composable
private fun changeText(change: ServiceCode.Change) = stringResource(
    when (change) {
        ServiceCode.Change.FORWARDING -> R.string.r_code_forwarding
        ServiceCode.Change.BARRING -> R.string.r_code_barring
        ServiceCode.Change.WAITING -> R.string.r_code_waiting
        ServiceCode.Change.CALLER_ID -> R.string.r_code_caller_id
        ServiceCode.Change.OTHER -> R.string.r_code_other
    },
)

@Composable
internal fun CodePage(code: String, kind: ServiceCode.Kind?, run: ServiceCodeRunner.Run?, connected: Boolean, onRun: (Boolean) -> Unit, onDone: () -> Unit) =
    RemotePage(stringResource(R.string.r_code_title), onDone, ground = Sim.colors.background) { space ->
        SettingsColumn(Modifier.padding(space)) {
            Spacer(Modifier.size(8.dp))
            Group { Column(Modifier.padding(16.dp)) { Mono(RemoteWords.number(code, appLocale)) } }
            Spacer(Modifier.size(16.dp))
            var sure by rememberSaveable { mutableStateOf(false) }
            when {
                kind == null || kind == ServiceCode.Kind.Refused -> {
                    Body(stringResource(R.string.r_code_refused))
                    Spacer(Modifier.size(16.dp))
                    PrimaryButton(stringResource(R.string.done), onClick = onDone)
                }
                run == null -> {
                    if (kind is ServiceCode.Kind.Changes) Body(stringResource(R.string.r_code_changes, changeText(kind.change)), color = Sim.colors.text)
                    else Body(stringResource(R.string.r_code_ask))
                    Footnote(stringResource(R.string.r_code_cost))
                    if (!connected) Footnote(stringResource(R.string.r_req_not_connected))
                    Spacer(Modifier.size(8.dp))
                    // What changes a service is said twice.
                    if (kind is ServiceCode.Kind.Changes && !sure) PrimaryButton(stringResource(R.string.r_code_change_yes), enabled = connected) { sure = true }
                    else PrimaryButton(stringResource(R.string.r_code_run), enabled = connected) { onRun(kind is ServiceCode.Kind.Changes) }
                    Spacer(Modifier.size(8.dp))
                    SecondaryButton(stringResource(R.string.cancel), onClick = onDone)
                }
                else -> {
                    val (text, final) = phaseText(run.phase)
                    Text(text, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, Sim.colors.text, style = MaterialTheme.typography.titleMedium)
                    (run.phase as? ServiceCodeRunner.Phase.Answered)?.let { answer ->
                        Spacer(Modifier.size(12.dp))
                        Group { SelectionContainer { Text(answer.text, Modifier.padding(16.dp), Sim.colors.text, style = MaterialTheme.typography.bodyLarge.merge(natural)) } }
                        Footnote(stringResource(R.string.r_code_menu))
                    }
                    Spacer(Modifier.size(16.dp))
                    if (final) PrimaryButton(stringResource(R.string.done), onClick = onDone)
                    else Footnote(stringResource(R.string.r_code_wait))
                }
            }
        }
    }

/** What became of it, and whether that is the end. */
@Composable
private fun phaseText(phase: ServiceCodeRunner.Phase): Pair<String, Boolean> = when (phase) {
    ServiceCodeRunner.Phase.Sending -> stringResource(R.string.r_code_sending) to false
    ServiceCodeRunner.Phase.Running -> stringResource(R.string.r_code_running) to false
    is ServiceCodeRunner.Phase.Answered -> stringResource(R.string.r_code_answered) to true
    ServiceCodeRunner.Phase.Refused -> stringResource(R.string.r_code_not_run) to true
    ServiceCodeRunner.Phase.NoService -> stringResource(R.string.r_code_no_service) to true
    ServiceCodeRunner.Phase.Timeout -> stringResource(R.string.r_code_timeout) to true
    ServiceCodeRunner.Phase.ChangesService -> stringResource(R.string.r_code_not_run) to true
    ServiceCodeRunner.Phase.Unknown -> stringResource(R.string.r_code_unknown) to true
    is ServiceCodeRunner.Phase.Failed -> stringResource(
        when (phase.problem) {
            RequestProblem.BUSY -> R.string.r_code_busy
            RequestProblem.NOT_CONNECTED -> R.string.r_req_not_connected
            RequestProblem.NEEDS_UPDATE -> R.string.r_needs_update
            RequestProblem.NOT_ALLOWED -> R.string.r_code_not_allowed
            RequestProblem.NOT_FOUND -> R.string.r_code_no_sim
            else -> R.string.r_code_not_run
        },
    ) to true
}
