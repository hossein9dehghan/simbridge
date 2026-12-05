package dev.simbridge.role

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.simbridge.SimBridgeApp
import dev.simbridge.remote.Remote
import dev.simbridge.ui.LinkActivity
import dev.simbridge.ui.theme.SimTheme

/** The choice of the role: at the first start, and later from the settings of either role. */
class RoleActivity : ComponentActivity() {
    private lateinit var roles: Roles
    private var changing by mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        roles = Roles(applicationContext)
        setContent {
            SimTheme {
                RoleScreen(roles.role, changing, onChoose = ::choose, onChange = ::change, onBack = if (roles.role == null) null else ::finish)
            }
        }
    }

    private fun choose(role: Role) {
        roles.choose(role)
        (application as SimBridgeApp).begin(role)
        if (role == Role.SECOND) Remote.enable(this)
        startActivity(Intent(this, LinkActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
        finish()
    }

    private fun change(role: Role) {
        if (changing) return
        changing = true
        Thread({
            roles.change(role)
            runOnUiThread { Roles.restart(this) }
        }, "simbridge-role").start()
    }
}
