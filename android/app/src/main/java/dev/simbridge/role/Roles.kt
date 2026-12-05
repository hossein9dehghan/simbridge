package dev.simbridge.role

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ComponentInfo
import android.content.pm.PackageManager
import android.content.pm.ShortcutManager
import android.os.Build
import dev.simbridge.adb.AdbLog
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.remote.Remote
import dev.simbridge.remote.call.AndroidCalls
import dev.simbridge.server.ServerLink
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.KeyStore

/** What this phone is for SimBridge. */
enum class Role {
    /** It has the SIM: what SimBridge on Android was from the beginning. */
    SIM,

    /** It uses another phone's SIM. */
    SECOND,
}

/** The rules, without Android. */
object RoleRules {
    /** What is remembered: a [Role]'s name, or that the question is open. Null: nothing yet. */
    const val ASKED = "ASK"

    /** [signs]: SimBridge was used here before it knew roles. Then it is the SIM phone, and nobody is asked. */
    fun first(saved: String?, signs: Boolean): String = saved ?: if (signs) Role.SIM.name else ASKED

    fun role(saved: String?): Role? = Role.entries.firstOrNull { it.name == saved }

    /** Null: not ours (libraries), or for both. Otherwise whose this component is. */
    fun owner(className: String): Role? = when {
        !className.startsWith("dev.simbridge.") -> null
        className.startsWith("dev.simbridge.role.") || className == LAUNCHER -> null
        className.startsWith("dev.simbridge.remote.") || className.startsWith("dev.simbridge.ui.remote.") -> Role.SECOND
        else -> Role.SIM
    }

    /**
     * How the system should have this component. For the SIM phone everything is as the manifest says (true for what that enables, and off for the other role's),
     * as it always was.
     */
    fun state(role: Role, className: String): Int? {
        val owner = owner(className) ?: return null
        return when {
            role == Role.SIM -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
            owner == Role.SECOND -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
    }

    /** Whether something in the app's data directory is of an app that was used: what an update finds. */
    fun signs(sharedPreferences: List<String>, noBackup: List<String>): Boolean =
        sharedPreferences.any { it != "$PREFS.xml" && it.endsWith(".xml") } || noBackup.any { it == "simbridge_link" }

    /** What stays when the data of a role is deleted. */
    fun stays(path: String): Boolean = path == "lib" || path == "shared_prefs/$PREFS.xml" || path == "shared_prefs"

    const val PREFS = "simbridge_role"
    private const val LAUNCHER = "dev.simbridge.ui.LinkActivity"
}

/** Which role this phone has, and the change from one to the other. */
class Roles(private val context: Context) {
    private val prefs = context.getSharedPreferences(RoleRules.PREFS, Context.MODE_PRIVATE)

    val role: Role? get() = RoleRules.role(prefs.getString(ROLE, null))

    /** First thing in the process, before anything of either role exists: an interrupted change is finished, and a first start noticed. */
    @SuppressLint("ApplySharedPref")
    fun begin() {
        if (prefs.getBoolean(CLEANING, false)) {
            wipe()
            prefs.edit().putBoolean(CLEANING, false).commit()
        }
        val saved = prefs.getString(ROLE, null)
        if (saved == null) {
            val signs = RoleRules.signs(File(context.dataDir, "shared_prefs").list().orEmpty().toList(), context.noBackupFilesDir.list().orEmpty().toList())
            prefs.edit().putString(ROLE, RoleRules.first(null, signs)).commit()
        }
        // A new version may have new components. For the SIM phone they are right as they are.
        if (role == Role.SECOND) applyComponents(Role.SECOND)
    }

    /** The first choice: nothing is there yet to be deleted. */
    @SuppressLint("ApplySharedPref")
    fun choose(role: Role) {
        prefs.edit().putString(ROLE, role.name).commit()
        applyComponents(role)
    }

    /**
     * Blocking, some seconds: the other phones are told, if they are there, and everything of the old role is stopped. Then everything of it is
     * deleted at the next start of the process, which is [restart].
     */
    @SuppressLint("ApplySharedPref")
    fun change(to: Role) {
        val told = when (role) {
            Role.SIM -> leaveSim()
            Role.SECOND -> leaveSecond()
            null -> false
        }
        if (told) Thread.sleep(GOODBYE_MS)
        prefs.edit().putString(ROLE, to.name).putBoolean(CLEANING, true).commit()
        applyComponents(to)
        if (Build.VERSION.SDK_INT >= 33 && to == Role.SECOND) revoke()
    }

    /** True: somebody was there to be told. */
    private fun leaveSim(): Boolean {
        val connected = SimBridgeLink.state.connections.isNotEmpty()
        quietly { SimBridgeLink.pairedPhones(context).forEach { phone -> SimBridgeLink.unpair(context, phone) } }
        if (connected) Thread.sleep(GOODBYE_MS)
        quietly { SimBridgeLink.disable(context) }
        quietly { ServerLink.get(context).disable() }
        return false
    }

    private fun leaveSecond(): Boolean {
        val remote = Remote.get(context)
        // Returns when the phone was told.
        quietly { runBlocking { remote.link.phones.value.forEach { remote.link.unpair(it.id) } } }
        quietly { Remote.disable(context) }
        AndroidCalls.forget(context)
        return false
    }

    /** The other role never needs them. Android takes them when the process ends. */
    private fun revoke() = quietly {
        if (Build.VERSION.SDK_INT >= 33) context.revokeSelfPermissionsOnKill(SIM_PERMISSIONS.filter { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED })
    }

    /** Only what is not so already. */
    private fun applyComponents(role: Role) {
        val manager = context.packageManager
        val flags = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or PackageManager.GET_RECEIVERS or PackageManager.GET_PROVIDERS or
            PackageManager.MATCH_DISABLED_COMPONENTS or PackageManager.MATCH_DIRECT_BOOT_AWARE or PackageManager.MATCH_DIRECT_BOOT_UNAWARE
        val info = manager.getPackageInfo(context.packageName, flags)
        val all: List<ComponentInfo> = listOf(info.activities, info.services, info.receivers, info.providers).flatMap { it.orEmpty().toList() }
        for (component in all) {
            val wanted = RoleRules.state(role, component.name) ?: continue
            val name = ComponentName(context.packageName, component.name)
            if (manager.getComponentEnabledSetting(name) != wanted) manager.setComponentEnabledSetting(name, wanted, PackageManager.DONT_KILL_APP)
        }
    }

    /** Everything that either role keeps: files, databases, preferences, keys, notifications. */
    private fun wipe() {
        delete(context.dataDir, "")
        quietly {
            val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            keys.aliases().toList().forEach(keys::deleteEntry)
        }
        quietly {
            val notifications = context.getSystemService(NotificationManager::class.java)
            notifications.cancelAll()
            notifications.notificationChannels.forEach { notifications.deleteNotificationChannel(it.id) }
        }
        quietly { context.getSystemService(ShortcutManager::class.java).removeAllDynamicShortcuts() }
    }

    private fun delete(directory: File, prefix: String) {
        for (file in directory.listFiles().orEmpty()) {
            val path = prefix + file.name
            if (file.isDirectory && path != "lib") delete(file, "$path/")
            if (!RoleRules.stays(path)) file.delete() // a directory that is not empty stays
        }
    }

    private inline fun quietly(action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            AdbLog.e("change of the role: ${e.javaClass.simpleName}")
        }
    }

    companion object {
        private const val ROLE = "role"
        private const val CLEANING = "cleaning"

        /** The connection that carries the goodbye stays open for 2 s. */
        private const val GOODBYE_MS = 2_300L

        private val SIM_PERMISSIONS = listOf(
            Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS, Manifest.permission.READ_PHONE_STATE, Manifest.permission.READ_PHONE_NUMBERS,
            Manifest.permission.ANSWER_PHONE_CALLS, Manifest.permission.CALL_PHONE, Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG,
            Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS,
        )

        /** A new process, with nothing of the old role in its memory. */
        fun restart(activity: Activity) {
            val launch = activity.packageManager.getLaunchIntentForPackage(activity.packageName)?.component ?: return
            activity.startActivity(Intent.makeRestartActivityTask(launch))
            Runtime.getRuntime().exit(0)
        }
    }
}
