package dev.simbridge.shell

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Application
import android.content.AttributionSource
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.os.Looper
import android.os.Process

/**
 * A process started with `app_process` has no Application, no ActivityThread and no Context.
 * Audio APIs (AudioRecord/AudioTrack/AudioManager) expect those, so we fake just enough of
 * them, posing as the `com.android.shell` package that owns our UID.
 *
 * Same approach as scrcpy's Workarounds/FakeContext (Apache-2.0), reduced to what Phase 0 needs.
 */
@SuppressLint("PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi")
internal object Workarounds {
    const val PACKAGE_NAME = "com.android.shell"

    private val activityThreadClass = Class.forName("android.app.ActivityThread")
    private lateinit var activityThread: Any

    val systemContext: Context by lazy {
        activityThreadClass.getDeclaredMethod("getSystemContext")
            .apply { isAccessible = true }
            .invoke(activityThread) as Context
    }

    fun apply() {
        // ActivityThread's constructor creates a Handler, so a looper must exist first.
        if (Looper.getMainLooper() == null) {
            @Suppress("DEPRECATION")
            Looper.prepareMainLooper()
        }

        activityThread = activityThreadClass.getDeclaredConstructor()
            .apply { isAccessible = true }
            .newInstance()
        field("sCurrentActivityThread").set(null, activityThread)
        field("mSystemThread").setBoolean(activityThread, true)

        if (Build.VERSION.SDK_INT >= 31) fillConfigurationController()
        fillAppInfo()
        fillAppContext()
    }

    /**
     * Samsung's DisplayManagerGlobal calls ActivityThread.getConfiguration() while the system
     * context is being created, which NPEs unless mConfigurationController is set. The class came with Android 12.
     */
    private fun fillConfigurationController() {
        val controllerClass = Class.forName("android.app.ConfigurationController")
        val internalClass = Class.forName("android.app.ActivityThreadInternal")
        val controller = controllerClass.getDeclaredConstructor(internalClass)
            .apply { isAccessible = true }
            .newInstance(activityThread)
        field("mConfigurationController").set(activityThread, controller)
    }

    private fun fillAppInfo() {
        val appBindDataClass = Class.forName("android.app.ActivityThread\$AppBindData")
        val appBindData = appBindDataClass.getDeclaredConstructor()
            .apply { isAccessible = true }
            .newInstance()
        val appInfo = ApplicationInfo().apply { packageName = PACKAGE_NAME }
        appBindDataClass.getDeclaredField("appInfo")
            .apply { isAccessible = true }
            .set(appBindData, appInfo)
        field("mBoundApplication").set(activityThread, appBindData)
    }

    private fun fillAppContext() {
        val app = Application()
        ContextWrapper::class.java.getDeclaredField("mBase")
            .apply { isAccessible = true }
            .set(app, FakeContext.instance)
        field("mInitialApplication").set(activityThread, app)
    }

    private fun field(name: String) =
        activityThreadClass.getDeclaredField(name).apply { isAccessible = true }
}

internal class FakeContext private constructor() : ContextWrapper(Workarounds.systemContext) {
    override fun getPackageName(): String = Workarounds.PACKAGE_NAME

    override fun getOpPackageName(): String = Workarounds.PACKAGE_NAME

    @TargetApi(31)
    override fun getAttributionSource(): AttributionSource =
        AttributionSource.Builder(Process.myUid())
            .setPackageName(Workarounds.PACKAGE_NAME)
            .build()

    override fun getDeviceId(): Int = 0

    override fun getApplicationContext(): Context = this

    companion object {
        val instance: FakeContext by lazy { FakeContext() }
    }
}

/** Before Android 12 a recording belongs to the made-up application of [Workarounds]. */
internal fun AudioRecord.Builder.ofShell(): AudioRecord.Builder = if (Build.VERSION.SDK_INT >= 31) setContext(FakeContext.instance) else this

/** The type of the device that calls use, null before Android 12: there the speaker and the routes say what can be known. */
internal val AudioManager.callDevice: Int? get() = if (Build.VERSION.SDK_INT >= 31) communicationDevice?.type else null
