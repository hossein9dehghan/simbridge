package dev.simbridge.role

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.simbridge.R
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.BrandMark
import dev.simbridge.ui.components.BridgeHero
import dev.simbridge.ui.components.Confirmation
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Footnote
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.Page
import dev.simbridge.ui.components.PrimaryButton
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.Title
import dev.simbridge.ui.theme.Sim

/** [role] null: the first start. Otherwise a change, which deletes what the old role kept and is asked for twice. */
@Composable
internal fun RoleScreen(role: Role?, changing: Boolean, onChoose: (Role) -> Unit, onChange: (Role) -> Unit, onBack: (() -> Unit)?) {
    if (role == null) First(onChoose) else Change(role, changing, onChange, onBack)
}

@Composable
private fun First(onChoose: (Role) -> Unit) {
    val room = LocalConfiguration.current.screenHeightDp
    Page(null, null, ambient = true) {
        Spacer(Modifier.height(20.dp))
        BridgeHero(Modifier.fillMaxWidth().height((room * 0.34f).dp.coerceIn(150.dp, 340.dp)))
        Row(Modifier.padding(top = 20.dp, bottom = 14.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
            BrandMark(30.dp)
            Text("SimBridge", color = Sim.colors.text, style = MaterialTheme.typography.titleMedium)
        }
        Title(stringResource(R.string.role_question))
        Body(stringResource(R.string.role_question_text), Modifier.padding(top = 12.dp, bottom = 20.dp))
        Group {
            Entry(stringResource(R.string.role_sim), Glyphs.Sim, detail = stringResource(R.string.role_sim_text)) { onChoose(Role.SIM) }
            RowDivider()
            Entry(stringResource(R.string.role_second), Glyphs.Call, detail = stringResource(R.string.role_second_text)) { onChoose(Role.SECOND) }
        }
        Footnote(stringResource(R.string.role_iphone_note))
    }
}

@Composable
private fun Change(role: Role, changing: Boolean, onChange: (Role) -> Unit, onBack: (() -> Unit)?) {
    val other = if (role == Role.SIM) Role.SECOND else Role.SIM
    var asking by rememberSaveable { mutableStateOf(false) }
    val button = stringResource(if (other == Role.SIM) R.string.role_to_sim else R.string.role_to_second)
    Page(stringResource(R.string.role_title), onBack.takeUnless { changing }, bottom = {
        PrimaryButton(button, busy = changing, enabled = !changing, danger = true) { asking = true }
    }) {
        Group { Entry(stringResource(if (role == Role.SIM) R.string.role_sim else R.string.role_second), if (role == Role.SIM) Glyphs.Sim else Glyphs.Call, stringResource(R.string.role_now)) }
        Body(stringResource(if (role == Role.SIM) R.string.role_leave_sim else R.string.role_leave_second), Modifier.padding(top = 20.dp))
    }
    if (asking) {
        Confirmation(
            stringResource(if (other == Role.SIM) R.string.role_to_sim_question else R.string.role_to_second_question),
            stringResource(if (role == Role.SIM) R.string.role_leave_sim else R.string.role_leave_second), button, danger = true,
            onConfirm = { onChange(other) }, onDismiss = { asking = false },
        )
    }
}
