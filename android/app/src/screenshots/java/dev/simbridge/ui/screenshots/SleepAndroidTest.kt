package dev.simbridge.ui.screenshots

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import dev.simbridge.link.BatteryState
import dev.simbridge.ui.LinkActivity
import dev.simbridge.ui.linkIo
import dev.simbridge.ui.model.Facts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowInstrumentation
import java.util.concurrent.CountDownLatch

/** The Android side of battery and history. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [SleepAndroidTest.Missing::class])
class SleepAndroidTest {
    /** A phone that lacks some of Android's pages. */
    @Implements(android.app.Instrumentation::class)
    class Missing : ShadowInstrumentation() {
        companion object {
            var missing: Set<String> = emptySet()
        }

        @Implementation
        override fun execStartActivity(
            who: android.content.Context?, contextThread: android.os.IBinder?, token: android.os.IBinder?, target: android.app.Activity?,
            intent: Intent, requestCode: Int, options: android.os.Bundle?,
        ): android.app.Instrumentation.ActivityResult? {
            if (intent.action in missing) throw ActivityNotFoundException()
            return super.execStartActivity(who, contextThread, token, target, intent, requestCode, options)
        }
    }

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val power = shadowOf(app.getSystemService(PowerManager::class.java))
    init {
        // These screens are the SIM phone's.
        app.getSharedPreferences("simbridge_role", Application.MODE_PRIVATE).edit().putString("role", "SIM").commit()
    }

    private val screen = Robolectric.buildActivity(LinkActivity::class.java).also { Missing.missing = emptySet() }.create().start().resume()
    private val controller get() = screen.get().controller
    private val sleep get() = controller.facts.sleep

    private fun next(): Intent? = shadowOf(app).nextStartedActivity

    private fun comeBack() = screen.pause().resume()

    private fun settle() {
        val done = CountDownLatch(1)
        linkIo.execute(done::countDown)
        done.await()
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun `Android's question once, then its list, and the answer is seen on coming back`() {
        assertEquals(Facts.Sleep(BatteryState.NOT_ASKED), sleep)
        assertNull("nothing opens by itself", next())
        controller.exempt()
        val question = next()!!
        assertEquals(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, question.action)
        assertEquals(Uri.parse("package:${app.packageName}"), question.data)
        comeBack()
        assertEquals(BatteryState.ASKED, sleep.battery)
        controller.exempt()
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, next()!!.action)
        controller.exemptLater()
        assertTrue(sleep.later)
        power.setIgnoringBatteryOptimizations(app.packageName, true)
        comeBack()
        assertEquals("not now is over", Facts.Sleep(BatteryState.EXEMPT), sleep)
        power.setIgnoringBatteryOptimizations(app.packageName, false)
        comeBack()
        assertEquals("taken back: said again", Facts.Sleep(BatteryState.ASKED), sleep)
    }

    @Test
    fun `a restricted app is noticed`() {
        shadowOf(app.getSystemService(android.app.ActivityManager::class.java)).setBackgroundRestricted(true)
        comeBack()
        assertTrue(sleep.restricted)
        controller.openAppInfo()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, next()!!.action)
    }

    @Test
    fun `a page that is missing leads to the next one, and none to nothing`() {
        Missing.missing = setOf(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
        controller.exempt()
        assertEquals(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS, next()!!.action)
        Missing.missing += Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
        controller.openBatteryList()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, next()!!.action)
        controller.openBattery()
        assertEquals(Intent.ACTION_POWER_USAGE_SUMMARY, next()!!.action)
        Missing.missing += setOf(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Settings.ACTION_SETTINGS, Intent.ACTION_POWER_USAGE_SUMMARY, Intent.ACTION_CHOOSER)
        controller.exempt()
        controller.openBatteryList()
        controller.openBattery()
        controller.openAppInfo()
        controller.shareHistory()
        settle()
        assertNull(next())
    }

    @Test
    fun `the history is read when asked for, and shared as text through Android's sheet`() {
        assertEquals(Facts.History.Unread, controller.facts.history)
        controller.readHistory()
        settle()
        val entries = (controller.facts.history as Facts.History.Loaded).entries
        assertTrue(entries.isNotEmpty()) // the start of this process
        assertNull(next())
        controller.shareHistory()
        settle()
        val sheet = next()!!
        assertEquals(Intent.ACTION_CHOOSER, sheet.action)
        val sent = sheet.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        assertEquals("text/plain", sent.type)
        assertNull("the user chooses who gets it", sent.component ?: sent.`package`)
        assertEquals(entries.size, sent.getStringExtra(Intent.EXTRA_TEXT)!!.trim().lines().size)
        // Left before it was read: no sheet over another app.
        controller.shareHistory()
        screen.pause().stop()
        settle()
        assertNull(next())
    }
}
