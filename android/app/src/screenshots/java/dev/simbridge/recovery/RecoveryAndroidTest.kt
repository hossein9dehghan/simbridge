package dev.simbridge.recovery

import android.Manifest
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.InetAddresses
import android.net.LinkProperties
import android.net.Network
import android.os.Handler
import android.os.Looper
import android.os.UserManager
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import dev.simbridge.boot.BootReceiver
import dev.simbridge.link.LinkService
import dev.simbridge.server.Did
import dev.simbridge.server.DoorMemory
import dev.simbridge.server.PhoneWorld
import dev.simbridge.server.ServerLink
import dev.simbridge.server.ServerLinkService
import dev.simbridge.server.WirelessDoor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork

/** The Android side of the recovery after a restart. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class RecoveryAndroidTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val wifi = mutableListOf<WirelessDoor.Wifi?>()
    private var settingChanges = 0
    private var shutdowns = 0

    private fun world() = PhoneWorld(app, Handler(Looper.getMainLooper()), {}, { wifi += it }, { settingChanges++ }, { shutdowns++ }, {})

    private val wireless get() = Settings.Global.getInt(app.contentResolver, "adb_wifi_enabled", 0)

    private fun allow() = shadowOf(app).grantPermissions(Manifest.permission.WRITE_SECURE_SETTINGS)

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** The helper's side is one object for the life of the process: a new process for each test. */
    @Before
    fun newProcess() {
        ServerLink::class.java.getDeclaredField("instance").apply { isAccessible = true }.set(null, null)
    }

    // --- The setting

    @Test
    fun `the setting is written only with the permission and the consent`() {
        val world = world()
        assertFalse(world.write(true))
        world.consent = true
        assertFalse(world.write(true))
        world.consent = false
        allow()
        assertFalse(world.write(true))
        assertEquals(0, wireless)
        world.consent = true
        assertTrue(world.write(true))
        assertEquals(1, wireless)
        // Switching off again does not depend on the consent.
        world.consent = false
        assertTrue(world.write(false))
        assertEquals(0, wireless)
        for (other in listOf("adb_enabled", "adb_allowed_connection_time", "development_settings_enabled")) assertEquals(other, null, Settings.Global.getString(app.contentResolver, other))
    }

    @Test
    fun `what must be remembered survives the process`() {
        for (memory in listOf(DoorMemory(), DoorMemory(7, true, true, true, true, 2, Did.OFF_AGAIN, listOf("ab", "cd")), DoorMemory(8, false))) {
            world().memory = memory
            assertEquals(memory, world().memory)
        }
        world().consent = true
        assertTrue(world().consent)
    }

    @Test
    fun `Wi-Fi, the setting and the shutdown are listened to only while started`() {
        val connectivity = shadowOf(app.getSystemService(ConnectivityManager::class.java))
        val world = world()
        assertTrue(connectivity.networkCallbacks.isEmpty())
        world.start()
        world.start()
        val callback = connectivity.networkCallbacks.single()
        val home = ShadowNetwork.newInstance(1)
        val link = LinkProperties().apply { dhcpServerAddress = InetAddresses.parseNumericAddress("192.0.2.1") as java.net.Inet4Address }
        callback.onAvailable(home)
        callback.onLinkPropertiesChanged(home, link)
        callback.onLost(home)
        assertEquals(listOf(home.networkHandle, home.networkHandle, null), wifi.map { it?.id })
        assertEquals("", wifi[0]?.print)
        assertEquals(PhoneWorld.print(link), wifi[1]?.print)
        Settings.Global.putInt(app.contentResolver, "adb_wifi_enabled", 1)
        app.contentResolver.notifyChange(Settings.Global.getUriFor("adb_wifi_enabled"), null)
        idle()
        assertTrue(settingChanges > 0)
        app.sendBroadcast(Intent(Intent.ACTION_SHUTDOWN))
        idle()
        assertEquals(1, shutdowns)
        world.stop()
        assertTrue(connectivity.networkCallbacks.isEmpty())
        val before = settingChanges to wifi.size
        app.contentResolver.notifyChange(Settings.Global.getUriFor("adb_wifi_enabled"), null)
        app.sendBroadcast(Intent(Intent.ACTION_SHUTDOWN))
        callback.onAvailable(home)
        idle()
        assertEquals(before, settingChanges to wifi.size)
        assertEquals(1, shutdowns)
    }

    @Test
    fun `a network is remembered as a hash`() {
        fun link(address: String, domain: String? = null) = LinkProperties().apply {
            dhcpServerAddress = InetAddresses.parseNumericAddress(address) as java.net.Inet4Address
            domains = domain
        }
        val home = PhoneWorld.print(link("192.0.2.1", "lan"))
        assertEquals(home, PhoneWorld.print(link("192.0.2.1", "lan")))
        assertNotEquals(home, PhoneWorld.print(link("192.0.2.2", "lan")))
        assertNotEquals(home, PhoneWorld.print(link("192.0.2.1", "office")))
        assertTrue(home, Regex("[0-9a-f]{16}").matches(home))
        assertEquals("", PhoneWorld.print(LinkProperties()))
    }

    // --- The broadcast

    private fun set(link: Boolean, helper: Boolean) {
        app.getSharedPreferences("simbridge_link", Context.MODE_PRIVATE).edit().putBoolean("enabled", link).commit()
        app.getSharedPreferences("server", Context.MODE_PRIVATE).edit().putBoolean("wanted", helper).commit()
    }

    private fun startedBy(intent: Intent): List<String?> {
        BootReceiver().onReceive(app, intent)
        return generateSequence { shadowOf(app).nextStartedService }.map { it.component?.className }.toList()
    }

    private val both = listOf(LinkService::class.java.name, ServerLinkService::class.java.name)

    @Test
    fun `what was on is started`() {
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            set(link = true, helper = true)
            assertEquals(both, startedBy(Intent(action)))
            set(link = true, helper = false)
            assertEquals(both.take(1), startedBy(Intent(action)))
            set(link = false, helper = true)
            assertEquals(both.drop(1), startedBy(Intent(action)))
            set(link = false, helper = false)
            assertEquals(emptyList<String>(), startedBy(Intent(action)))
        }
    }

    @Test
    fun `other broadcasts do nothing and extras change nothing`() {
        set(link = true, helper = true)
        for (action in listOf(null, Intent.ACTION_LOCKED_BOOT_COMPLETED, Intent.ACTION_USER_PRESENT, "dev.simbridge.server.START")) {
            assertEquals(emptyList<String>(), startedBy(Intent(action)))
        }
        set(link = false, helper = false)
        assertEquals(emptyList<String>(), startedBy(Intent(Intent.ACTION_BOOT_COMPLETED).putExtra("wanted", true).putExtra("enabled", true)))
        assertFalse(ServerLink.get(app).wanted)
    }

    @Test
    fun `before the first unlock nothing starts`() {
        set(link = true, helper = true)
        val users = shadowOf(app.getSystemService(UserManager::class.java))
        users.setUserUnlocked(false)
        assertEquals(emptyList<String>(), startedBy(Intent(Intent.ACTION_BOOT_COMPLETED)))
        users.setUserUnlocked(true)
        assertEquals(both, startedBy(Intent(Intent.ACTION_BOOT_COMPLETED)))
    }

    @Test
    fun `the receiver is in the merged manifest, for us alone`() {
        val packages = app.packageManager
        val info = packages.getReceiverInfo(ComponentName(app, BootReceiver::class.java), 0)
        assertFalse(info.exported)
        assertFalse(info.directBootAware)
        for (action in listOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED)) {
            val all = packages.queryBroadcastReceivers(Intent(action).setPackage(app.packageName), 0).map { it.activityInfo.name }
            assertEquals(listOf(BootReceiver::class.java.name), all)
        }
    }

    // --- The helper's side as a whole

    @Test
    fun `wanted, without Wi-Fi, it waits and has no timer that does anything`() {
        set(link = false, helper = true)
        val server = ServerLink.get(app)
        server.recover()
        server.enable()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(60))
        assertEquals(dev.simbridge.server.Supervisor.State.WAITING, server.current.state)
        assertEquals(dev.simbridge.server.Block.NO_WIFI, server.current.block)
        assertEquals(0, wireless)
        server.disable()
        idle()
        assertTrue(shadowOf(app.getSystemService(ConnectivityManager::class.java)).networkCallbacks.isEmpty())
        assertFalse(server.wanted)
    }

    @Test
    fun `after a restart, with the permission, Wi-Fi comes and Wireless debugging is turned on`() {
        Settings.Global.putInt(app.contentResolver, "development_settings_enabled", 1)
        allow()
        world().apply { consent = true; memory = DoorMemory(seenBoot = 1, seenOn = true) }
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 2)
        set(link = false, helper = true)
        val server = ServerLink.get(app)
        server.recover()
        server.enable()
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(5))
        assertEquals(0, wireless)
        shadowOf(app.getSystemService(ConnectivityManager::class.java)).networkCallbacks.single().onAvailable(ShadowNetwork.newInstance(3))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(6))
        assertEquals(1, wireless)
        assertEquals(Did.TURNED_ON, server.current.recovery.did)
        server.disable()
    }

    @Test
    fun `the same without the consent leaves it alone`() {
        Settings.Global.putInt(app.contentResolver, "development_settings_enabled", 1)
        allow()
        world().memory = DoorMemory(seenBoot = 1, seenOn = true)
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, 2)
        set(link = false, helper = true)
        val server = ServerLink.get(app)
        server.enable()
        shadowOf(app.getSystemService(ConnectivityManager::class.java)).networkCallbacks.single().onAvailable(ShadowNetwork.newInstance(3))
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMinutes(5))
        assertEquals(0, wireless)
        assertEquals(dev.simbridge.server.Block.OFF, server.current.block)
        server.disable()
    }
}
