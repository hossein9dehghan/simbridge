package dev.simbridge.ui.remote

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import dev.simbridge.R
import dev.simbridge.remote.call.CallScreens
import dev.simbridge.ui.components.Body
import dev.simbridge.ui.components.Entry
import dev.simbridge.ui.components.Glyphs
import dev.simbridge.ui.components.Group
import dev.simbridge.ui.components.RowDivider
import dev.simbridge.ui.components.SectionTitle

/** What calls on this phone still need, with why. Each one has its fallback: without it calls work, only less well. */
internal enum class CallNeed(val title: Int, val text: Int) {
    MICROPHONE(R.string.call_setup_microphone, R.string.call_setup_microphone_text),
    NOTIFICATIONS(R.string.call_setup_notifications, R.string.call_setup_notifications_text),
    FULL_SCREEN(R.string.call_setup_screen, R.string.call_setup_screen_text),
}

/** Without Compose, so that every case has a test. */
internal object CallSetup {
    fun needs(microphone: Boolean, notifications: Boolean, fullScreen: Boolean): List<CallNeed> = listOfNotNull(
        CallNeed.MICROPHONE.takeIf { !microphone }, CallNeed.NOTIFICATIONS.takeIf { !notifications }, CallNeed.FULL_SCREEN.takeIf { !fullScreen },
    )

    fun needs(context: Context): List<CallNeed> = needs(
        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED,
        Build.VERSION.SDK_INT < 33 || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED,
        Build.VERSION.SDK_INT < 34 || context.getSystemService(NotificationManager::class.java).canUseFullScreenIntent(),
    )

    /** Where Android lets the user give it. The microphone and notifications are asked for in the app first; this is for when Android asks no more. */
    fun settings(context: Context, need: CallNeed?): Intent {
        val app = Uri.fromParts("package", context.packageName, null)
        return when {
            need == null -> Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName).putExtra(Settings.EXTRA_CHANNEL_ID, CallScreens.RINGING)
            need == CallNeed.FULL_SCREEN && Build.VERSION.SDK_INT >= 34 -> Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, app)
            need == CallNeed.NOTIFICATIONS -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app)
        }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}

/**
 * For the settings of the second phone: what calls still need, and the ringtone. [hasTelecom] false: this device has no calls at all. [onOpen] null: the
 * ringtone of calls.
 */
@Composable
internal fun CallSetupSection(needs: List<CallNeed>, hasTelecom: Boolean, onOpen: (CallNeed?) -> Unit) = Column {
    SectionTitle(stringResource(R.string.call_setup_title))
    if (!hasTelecom) return@Column Body(stringResource(R.string.call_setup_none))
    Group {
        for (need in needs) {
            Entry(stringResource(need.title), Glyphs.Warning, detail = stringResource(need.text), attention = true) { onOpen(need) }
            RowDivider()
        }
        Entry(stringResource(R.string.call_setup_sound), Glyphs.Bell, detail = stringResource(R.string.call_setup_sound_text)) { onOpen(null) }
    }
}
