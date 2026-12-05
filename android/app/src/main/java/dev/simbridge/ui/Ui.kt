package dev.simbridge.ui

import android.util.Log
import dev.simbridge.report.RecentErrors
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * One thread for the link's blocking calls, shared by the screens, so that they run in the order they were made: the
 * end of one pairing cannot overtake the start of the next.
 */
internal val linkIo: Executor = Executors.newSingleThreadExecutor { Thread(it, "simbridge-ui-io").apply { isDaemon = true } }

/** Only which step failed and the kind of error: an error's message may quote anything. */
internal fun logFailure(step: String, e: Exception) {
    RecentErrors.note(RecentErrors.Place.SCREENS, e)
    Log.e("SimBridge.ui", "$step failed: ${e.javaClass.simpleName}")
}
