package dev.simbridge.report

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import dev.simbridge.BuildConfig
import dev.simbridge.checkup.AndroidCheckup
import dev.simbridge.controls.AndroidControls
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.link.checkup.ReportPort
import dev.simbridge.server.PhoneWorld
import dev.simbridge.server.ServerLink
import dev.simbridge.server.SoundLog
import dev.simbridge.ui.linkIo
import dev.simbridge.ui.logFailure
import java.time.ZoneId

/** Reads [ReportFacts] from Android, for this phone's user and, if they want it, for an iPhone. Nothing is sent by it. */
internal class AndroidReport private constructor(private val context: Context) : ReportPort {
    private val prefs = context.getSharedPreferences("report", Context.MODE_PRIVATE)

    /** Off until the user wants it. */
    override var allowed: Boolean
        get() = prefs.getBoolean(ALLOWED, false)
        set(value) = prefs.edit().putBoolean(ALLOWED, value).apply()

    override fun make(then: (String?) -> Unit) {
        val server = ServerLink.get(context)
        server.soundNumbers { helper ->
            linkIo.execute {
                val text = try {
                    ProblemReport.text(facts(server, helper.orEmpty()), ZoneId.systemDefault())
                } catch (e: Exception) {
                    logFailure("making a report", e)
                    null
                }
                then(text)
            }
        }
    }

    private fun facts(server: ServerLink, helperNumbers: String): ReportFacts {
        val helper = server.current
        val link = SimBridgeLink.state
        return ReportFacts(
            appVersion = BuildConfig.VERSION_NAME,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            release = Build.VERSION.RELEASE,
            sdk = Build.VERSION.SDK_INT,
            build = Build.DISPLAY,
            settings = settings(server),
            helper = helper.state,
            block = helper.block,
            link = link.phase,
            bluetooth = link.bluetooth,
            checkup = AndroidCheckup.report(context).itemsList,
            history = SimBridgeLink.history(context),
            numbers = SoundLog.numbers.text(),
            helperNumbers = helperNumbers,
            silence = server.silence.report,
            errors = RecentErrors.all(),
        )
    }

    private fun settings(server: ServerLink): Map<Switch, Boolean?> = linkedMapOf(
        Switch.LINK to SimBridgeLink.isEnabled(context),
        Switch.HELPER to server.wanted,
        Switch.SILENCE to server.silencePhone,
        Switch.DARK_SCREEN to server.darkScreen,
        Switch.RETURNS to server.current.recovery.allowed,
        Switch.RENEWS to server.current.renewal.on,
        Switch.CONTROLS to AndroidControls.get(context).allowed,
        Switch.MIRROR to SimBridgeLink.mirrorOn(context),
        Switch.ALL_FILES to SimBridgeLink.acceptsAllFiles(context),
        Switch.SCREENING to (SimBridgeLink.screening(context) == SimBridgeLink.Screening.ACTIVE),
        Switch.EXACT_ALARMS to SimBridgeLink.exactAlarms(context),
        Switch.SECURE_SETTINGS to (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED),
        Switch.CALL_CONTROL to AndroidCheckup.callControl(context),
        Switch.WIFI to runCatching { context.getSystemService(WifiManager::class.java).isWifiEnabled }.getOrNull(),
        Switch.DEVELOPER_OPTIONS to setting(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
        Switch.WIRELESS_DEBUGGING to setting(PhoneWorld.WIRELESS),
    )

    private fun setting(name: String): Boolean? = runCatching { Settings.Global.getInt(context.contentResolver, name, 0) != 0 }.getOrNull()

    /** The process is about to end; what kind of error it was is told by the next one. */
    @SuppressLint("ApplySharedPref")
    private fun crashed(error: Throwable) {
        prefs.edit().putString(CRASH, error.javaClass.simpleName).commit()
    }

    private fun watchCrashes() {
        prefs.getString(CRASH, null)?.let { RecentErrors.note(RecentErrors.Place.CRASH, it) }
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { crashed(error) }
            before?.uncaughtException(thread, error)
        }
    }

    companion object {
        private const val ALLOWED = "allowed"
        private const val CRASH = "crash"

        @SuppressLint("StaticFieldLeak") // the application context
        @Volatile private var instance: AndroidReport? = null

        fun get(context: Context): AndroidReport = instance ?: synchronized(this) {
            instance ?: AndroidReport(context.applicationContext).also {
                instance = it
                it.watchCrashes()
            }
        }
    }
}
