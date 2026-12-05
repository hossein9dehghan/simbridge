package dev.simbridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import dev.simbridge.ui.LinkActivity

/** Where the notifications of the shell server lead: the call audio page. */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, LinkActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(LinkActivity.EXTRA_SOUND, true),
        )
        finish()
    }
}
