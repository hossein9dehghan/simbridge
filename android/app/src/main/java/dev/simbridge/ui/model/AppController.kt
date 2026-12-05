package dev.simbridge.ui.model

import android.Manifest
import android.app.DownloadManager
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.simbridge.adb.AdbSetupService
import dev.simbridge.adb.AdbSetupState
import dev.simbridge.boot.RestartNotes
import dev.simbridge.checkup.AndroidCheckup
import dev.simbridge.controls.AndroidControls
import dev.simbridge.link.BatteryState
import dev.simbridge.link.LinkState
import dev.simbridge.link.SimBridgeLink
import dev.simbridge.link.files.FileTransfer
import dev.simbridge.link.store.PairedPhone
import dev.simbridge.protocol.v1.PhoneAccess
import dev.simbridge.report.AndroidReport
import dev.simbridge.role.RoleActivity
import dev.simbridge.rows.AndroidRowAccess
import dev.simbridge.server.AndroidSharing
import dev.simbridge.vpn.AndroidVpnShare
import dev.simbridge.server.ServerLink
import dev.simbridge.server.ServerLinkService
import dev.simbridge.server.SilenceReport
import dev.simbridge.server.Supervisor
import dev.simbridge.shell.SilenceMethods
import dev.simbridge.ui.LinkActivity
import dev.simbridge.ui.PairActivity
import dev.simbridge.ui.PermissionStep
import dev.simbridge.ui.linkIo
import dev.simbridge.ui.logFailure

/** Reads [Facts] while the app is visible and carries out [Actions]. Main thread only. */
internal class AppController(private val activity: LinkActivity) : Actions {
    var facts by mutableStateOf(Facts())
        private set

    private val main = Handler(Looper.getMainLooper())
    private val server = ServerLink.get(activity)
    private val sharing = AndroidSharing.get(activity)
    private val vpn = AndroidVpnShare.get(activity)
    private val controls = AndroidControls.get(activity)
    private val report = AndroidReport.get(activity)
    private val rows = AndroidRowAccess.get(activity)
    private val answers = activity.getSharedPreferences("link_permissions", Context.MODE_PRIVATE)
    private val prefs = activity.getSharedPreferences("ui", Context.MODE_PRIVATE)
    private var paired: Map<String, PairedPhone> = emptyMap()
    private var grantedBefore: Set<PermissionStep>? = null
    private var visible = false

    private val onLink: (LinkState) -> Unit = { state ->
        val was = facts.link.connections.keys
        showLink(state)
        if (state.connections.keys != was) readPhones() // also a phone that has just been paired
        if (facts.history != Facts.History.Unread) readHistory()
    }
    private val onServer: (ServerLink.Snapshot) -> Unit = { s ->
        if (s.state == Supervisor.State.CONNECTED) adbWorked()
        facts = facts.copy(server = Facts.Server(server.wanted, s.state, s.detail, s.output, s.block), renewal = s.renewal)
        readAndroid()
    }
    private val onSetup: (AdbSetupState.Snapshot) -> Unit = { s ->
        if (s.phase == AdbSetupState.Phase.DONE) adbWorked()
        facts = facts.copy(setup = s)
        readAndroid()
    }

    private val onSharing: () -> Unit = { facts = facts.copy(sharing = readSharing()) }
    private val onRows: () -> Unit = { facts = facts.copy(extras = facts.extras.copy(rows = readRows())) }
    private val onControls: () -> Unit = { facts = facts.copy(extras = facts.extras.copy(controls = readControls())) }

    /** Switches in Android's quick settings do not pause us, so look again now and then. */
    private val tick = object : Runnable {
        override fun run() {
            readAndroid()
            main.postDelayed(this, 5_000)
        }
    }
    private val onBattery = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = readAndroid()
    }
    private val wifiNetworks = HashSet<Network>()
    private val onNetwork = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = changed { wifiNetworks.add(network) }
        override fun onLost(network: Network) = changed { wifiNetworks.remove(network) }

        private fun changed(change: () -> Unit) {
            main.post {
                change()
                facts = facts.copy(wifi = wifiNetworks.isNotEmpty())
            }
        }
    }

    // --- Life

    fun start() {
        visible = true
        SimBridgeLink.phoneInHand()
        SimBridgeLink.listen(onLink)
        AdbSetupState.listener = onSetup
        onSetup(AdbSetupState.current)
        server.listen(onServer) // also shows it at once
        // What should run but does not, for example after an update. Both do nothing when it runs already.
        if (SimBridgeLink.isEnabled(activity)) SimBridgeLink.enable(activity)
        if (server.wanted) ServerLinkService.resume(activity)
        sharing.listen(onSharing)
        vpn.listen(onSharing)
        controls.listen(onControls)
        rows.listen(onRows)
        sharing.ways.look()
        onSharing()
        RestartNotes.opened(activity)
        wifiNetworks.clear()
        connectivity?.registerNetworkCallback(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).build(), onNetwork)
        activity.registerReceiver(onBattery, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        showLink(SimBridgeLink.state)
        readPhones()
        main.postDelayed(tick, 5_000)
    }

    /** Also after a visit to the settings. */
    fun resume() {
        val granted = PermissionStep.entries.filter(::granted).toSet()
        val before = grantedBefore
        grantedBefore = granted
        if (before != null && before != granted) permissionsChanged()
        readAndroid()
        SimBridgeLink.onCheckupChanged()
    }

    fun stop() {
        visible = false
        main.removeCallbacks(tick)
        activity.unregisterReceiver(onBattery)
        connectivity?.unregisterNetworkCallback(onNetwork)
        server.unlisten(onServer)
        sharing.unlisten(onSharing)
        vpn.unlisten(onSharing)
        controls.unlisten(onControls)
        rows.unlisten(onRows)
        AdbSetupState.listener = null
        SimBridgeLink.unlisten(onLink)
    }

    private val connectivity get() = activity.getSystemService(ConnectivityManager::class.java)

    // --- Reading

    private fun showLink(state: LinkState) {
        facts = facts.copy(linkEnabled = SimBridgeLink.isEnabled(activity), link = state)
    }

    private fun readAndroid() {
        if (!visible) return
        for (step in PermissionStep.entries) if (granted(step)) answers.edit().remove(step.name).apply() // if Android takes it back, it asks again
        facts = facts.copy(
            permissions = PermissionStep.entries.associateWith(::permission),
            callControl = AndroidCheckup.callControl(activity),
            adbPaired = prefs.getBoolean(ADB_PAIRED, false),
            soundLater = prefs.getBoolean(SOUND_LATER, false),
            developerOptions = globalSetting(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
            wirelessDebugging = globalSetting("adb_wifi_enabled"),
            secureSettings = allowed(Manifest.permission.WRITE_SECURE_SETTINGS),
            recovery = server.current.recovery.let {
                Facts.Recovery(it.allowed, it.did, missed = (facts.linkEnabled || server.wanted) && RestartNotes.missed(activity), pairingExpires = AndroidCheckup.keyExpires(activity))
            },
            silence = silence(),
            reportAllowed = report.allowed,
            darkScreen = server.darkScreen,
            versions = AndroidCheckup.versions,
            codeNotifications = codeNotifications(),
            device = device(),
            sleep = sleep(),
            sharing = readSharing(),
            checkup = AndroidCheckup.report(activity).itemsList,
            extras = facts.extras.copy(
                acceptAll = SimBridgeLink.acceptsAllFiles(activity),
                screening = SimBridgeLink.screening(activity),
                exactAlarms = SimBridgeLink.exactAlarms(activity),
                controls = readControls(),
                rows = readRows(),
                mirror = facts.extras.mirror.copy(on = SimBridgeLink.mirrorOn(activity), allowed = SimBridgeLink.mirrorAllowed(activity)),
            ),
        )
    }

    // --- Files, rules, notifications, privacy

    override fun answerFile(file: FileTransfer, yes: Boolean) = SimBridgeLink.answerFile(file.phone, file.id, yes)
    override fun cancelFile(file: FileTransfer) = SimBridgeLink.cancelFile(file.phone, file.id)
    override fun dismissFile(file: FileTransfer) = SimBridgeLink.dismissFile(file.phone, file.id)

    override fun acceptAllFiles(on: Boolean) {
        SimBridgeLink.acceptAllFiles(activity, on)
        readAndroid()
    }

    override fun openDownloads() = open(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS))

    override fun askScreening() {
        SimBridgeLink.askScreening(activity)?.let(activity::askScreening)
    }

    override fun allowControls(on: Boolean) = controls.control.allow(on)

    private fun readControls() = Controls(controls.allowed, controls.helper, ControlsUi.last(controls.control.last))

    override fun allowMessages(on: Boolean) = rows.access.allowMessages(on)

    override fun allowCalls(on: Boolean) {
        rows.access.allowCalls(on)
        if (on && !rows.mayWriteCalls) activity.askToDeleteCalls()
    }

    /** Android does not ask any more after two refusals: then only its page helps. */
    fun answeredDeleteCalls() {
        rows.access.onHint()
        readAndroid()
        if (!rows.mayWriteCalls && !activity.shouldShowRequestPermissionRationale(Manifest.permission.WRITE_CALL_LOG)) openAppInfo()
    }

    private fun readRows() = Rows(
        rows.messagesWanted, rows.access.messages == PhoneAccess.State.ON, rows.callsWanted, rows.access.calls == PhoneAccess.State.ON, rows.helper,
    )

    override fun openExactAlarms() = open(SimBridgeLink.exactAlarmSettings(activity), appInfo(), Intent(Settings.ACTION_SETTINGS))

    override fun mirror(on: Boolean) {
        SimBridgeLink.setMirror(activity, on)
        readAndroid()
    }

    override fun mirrorApp(id: String, on: Boolean) {
        SimBridgeLink.mirrorApp(activity, id, on)
        // The list keeps its order while the user is in it.
        showApps(facts.extras.mirror.apps?.map { if (it.id == id) it.copy(chosen = on, codes = it.codes && on) else it })
    }

    override fun mirrorCodes(id: String, on: Boolean) {
        SimBridgeLink.mirrorCodes(activity, id, on)
        showApps(facts.extras.mirror.apps?.map { if (it.id == id) it.copy(codes = on) else it })
    }

    private fun showApps(apps: List<Mirror.App>?) {
        facts = facts.copy(extras = facts.extras.run { copy(mirror = mirror.copy(apps = apps)) })
    }

    override fun openMirrorAccess() = open(SimBridgeLink.mirrorSettings(activity), Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), Intent(Settings.ACTION_SETTINGS))

    override fun readApps() = inBackground({ AndroidExtras.apps(it) }, ::showApps)

    override fun readPrivacy() {
        facts = facts.copy(extras = facts.extras.run { copy(privacy = AndroidExtras.privacy(privacy)) })
    }

    override fun readMobileData() = inBackground({ AndroidExtras.mobile(it) }) { bytes ->
        facts = facts.copy(extras = facts.extras.run { copy(privacy = privacy.copy(mobile = bytes)) })
    }

    private fun <T> inBackground(read: (Context) -> T, then: (T) -> Unit) {
        val context = activity.applicationContext
        linkIo.execute {
            val result = try {
                read(context)
            } catch (e: Exception) {
                logFailure("reading for a page", e)
                return@execute
            }
            main.post { if (!activity.isDestroyed) then(result) }
        }
    }

    private fun readSharing(): Facts.Sharing {
        val s = sharing.wifi.state()
        val b = sharing.ways.bluetooth()
        val v = vpn.share.state()
        return Facts.Sharing(
            s.state, s.failure, s.failureCode,
            network = if (s.networkUnknown) null else Facts.Network(s.ssid, s.passphrase, s.security),
            clients = s.clients.takeIf { s.clientsKnown },
            s.internet, s.mayDropWifi, sharing.wifi.minutes,
            endsInMinutes = minutes(s.endsInS),
            switchable = sharing.canShare,
            bluetooth = Facts.Sharing.Bluetooth(
                b.state, b.failure, b.clients.takeIf { b.clientsKnown }, minutes(b.endsInS), proving = b.undoInS > 0, b.name, switchable = sharing.canShareBluetooth,
            ),
            vpn = Facts.Sharing.Vpn(v.state, v.pacUrl, v.bluetoothPacUrl),
        )
    }

    private fun silence(): Facts.Silence {
        val known = server.silence.report
        val written = SilenceMethods.of(Build.MODEL).known
        return Facts.Silence(written || known?.isKnown == true, server.silencePhone, !written && known?.isHopeless == true, known, server.silence.unavailable)
    }

    /** Rounded up. */
    private fun minutes(seconds: Int): Int? = if (seconds > 0) (seconds + 59) / 60 else null

    private fun sleep(): Facts.Sleep {
        val battery = SimBridgeLink.batteryState(activity)
        if (battery == BatteryState.EXEMPT) prefs.edit().remove(SLEEP_LATER).apply() // if Android takes it back, that is said again
        return Facts.Sleep(battery, SimBridgeLink.isBackgroundRestricted(activity), prefs.getBoolean(SLEEP_LATER, false))
    }

    private fun globalSetting(name: String): Boolean? = try {
        Settings.Global.getInt(activity.contentResolver, name, 0) != 0
    } catch (_: RuntimeException) {
        null
    }

    private fun allowed(permission: String) = activity.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private val notifications get() = activity.getSystemService(NotificationManager::class.java)

    /** Also false when the user muted only the channel that asks for the code. */
    private fun codeNotifications() = notifications.areNotificationsEnabled() &&
        notifications.getNotificationChannel(AdbSetupService.CHANNEL_CODE)?.importance != NotificationManager.IMPORTANCE_NONE

    private fun device(): Facts.Device {
        val battery = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return Facts.Device(
            name = Settings.Global.getString(activity.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL,
            battery = if (level >= 0 && scale > 0) {
                Facts.Battery((level * 100 / scale).coerceIn(0, 100), status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
            } else {
                null
            },
            sims = sims(),
        )
    }

    /** Carrier names and signal only: a number is never read here. */
    private fun sims(): Facts.Sims {
        if (activity.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) return Facts.Sims.NotAllowed
        return try {
            val telephony = activity.getSystemService(TelephonyManager::class.java)
            val list = activity.getSystemService(SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
            Facts.Sims.Known(
                list.sortedBy { it.simSlotIndex }.map { info ->
                    Facts.Sim(
                        slot = maxOf(0, info.simSlotIndex) + 1,
                        name = (info.displayName?.takeIf { it.isNotBlank() } ?: info.carrierName)?.toString().orEmpty(),
                        level = if (Build.VERSION.SDK_INT < 28) null else telephony?.createForSubscriptionId(info.subscriptionId)?.signalStrength?.level?.coerceIn(0, 4), // Android 8 has no level of one SIM
                    )
                },
            )
        } catch (_: SecurityException) {
            Facts.Sims.NotAllowed
        } catch (_: UnsupportedOperationException) { // no telephony
            Facts.Sims.Known(emptyList())
        }
    }

    private fun adbWorked() {
        if (!prefs.getBoolean(ADB_PAIRED, false)) prefs.edit().putBoolean(ADB_PAIRED, true).apply()
    }

    // --- Link

    override fun turnOn() {
        SimBridgeLink.enable(activity)
        showLink(SimBridgeLink.state)
    }

    override fun turnOff() {
        SimBridgeLink.disable(activity)
        showLink(SimBridgeLink.state)
    }

    override fun restartLink() {
        turnOff()
        turnOn()
    }

    // --- Permissions: each one is asked for by its own button only

    private fun granted(step: PermissionStep): Boolean = when (step) {
        // Also false when the user switched the notifications off.
        PermissionStep.NOTIFICATIONS -> notifications.areNotificationsEnabled()
        else -> step.permissions(AndroidCheckup.versions).all(::allowed)
    }

    private fun permission(step: PermissionStep): Facts.Permission {
        val answered = answers.getBoolean(step.name, false)
        val rationale = step.permissions.any(activity::shouldShowRequestPermissionRationale)
        val state = PermissionStep.state(
            granted = granted(step),
            answered = answered,
            rationale = rationale,
            // A granted permission with notifications switched off cannot be asked for.
            askable = step != PermissionStep.NOTIFICATIONS || (Build.VERSION.SDK_INT >= 33 && !step.permissions.all(::allowed)),
        )
        return Facts.Permission(state, refused = state != PermissionStep.State.GRANTED && (answered || rationale))
    }

    override fun ask(step: PermissionStep) {
        if (permission(step).state == PermissionStep.State.SETTINGS) openPermissionSettings(step) else activity.askAndroid(step)
    }

    fun answered(step: PermissionStep) {
        answers.edit().putBoolean(step.name, true).apply()
        grantedBefore = PermissionStep.entries.filter(::granted).toSet()
        permissionsChanged()
        readAndroid()
    }

    override fun openPermissionSettings(step: PermissionStep) {
        if (step == PermissionStep.NOTIFICATIONS) {
            open(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName))
        } else {
            openAppInfo()
        }
    }

    // --- While this phone sleeps

    override fun exempt() {
        if (SimBridgeLink.batteryState(activity) != BatteryState.NOT_ASKED) return openBatteryList()
        open(SimBridgeLink.askBatteryExemption(activity), *batteryList())
    }

    override fun exemptLater() {
        prefs.edit().putBoolean(SLEEP_LATER, true).apply()
        readAndroid()
    }

    override fun openBatteryList() = open(*batteryList())

    private fun batteryList() = arrayOf(SimBridgeLink.batterySettings(), appInfo(), Intent(Settings.ACTION_SETTINGS))

    override fun openBattery() = open(Intent(Intent.ACTION_POWER_USAGE_SUMMARY), Intent(Settings.ACTION_SETTINGS))

    override fun openAppInfo() = open(appInfo(), Intent(Settings.ACTION_SETTINGS))

    private fun appInfo() = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, self())

    // --- Connection history

    override fun readHistory() = onHistory({ SimBridgeLink.history(it) }) { entries ->
        facts = facts.copy(history = if (entries == null) Facts.History.Unreadable else Facts.History.Loaded(entries))
    }

    override fun shareHistory() = onHistory({ SimBridgeLink.historyText(it) }) { text ->
        if (text.isNullOrEmpty() || !visible) return@onHistory // a sheet over another app would be a surprise
        open(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))
    }

    // --- Problem report

    override fun makeReport() = report.make { text ->
        main.post { if (!activity.isDestroyed) facts = facts.copy(report = if (text == null) Facts.Report.Failed else Facts.Report.Made(text)) }
    }

    override fun shareReport(text: String) = open(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), null))

    override fun copyReport(text: String) = activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("SimBridge", text))

    override fun allowReport(on: Boolean) {
        report.allowed = on
        readAndroid()
    }

    private fun <T> onHistory(read: (Context) -> T, then: (T?) -> Unit) {
        val context = activity.applicationContext
        linkIo.execute {
            val result = try {
                read(context)
            } catch (e: Exception) {
                logFailure("reading the history", e)
                null
            }
            main.post { if (!activity.isDestroyed) then(result) }
        }
    }

    private fun permissionsChanged() {
        rows.access.onHint()
        if (SimBridgeLink.isEnabled(activity)) SimBridgeLink.onPermissionsChanged(activity)
    }

    // --- Paired iPhones

    override fun pair() {
        if (!SimBridgeLink.isEnabled(activity) || SimBridgeLink.state.phase != LinkState.Phase.ON) return
        // The other phone would scan a code that nobody answers.
        if (SimBridgeLink.state.bluetooth == LinkState.Bluetooth.ADAPTER_OFF) openBluetooth()
        else activity.startActivity(Intent(activity, PairActivity::class.java))
    }

    override fun readPhones() = onPhones("reading the paired iPhones") {}

    override fun unpair(id: String) {
        val phone = paired[id] ?: return
        onPhones("unpairing") { SimBridgeLink.unpair(activity.applicationContext, phone) }
    }

    /** Runs [change], then reads the list again, also if it failed. */
    private fun onPhones(step: String, change: () -> Unit) {
        val context = activity.applicationContext
        linkIo.execute {
            try {
                change()
            } catch (e: Exception) {
                logFailure(step, e)
            }
            val list = try {
                SimBridgeLink.pairedPhones(context)
            } catch (e: Exception) {
                logFailure("reading the paired iPhones", e)
                null
            }
            main.post {
                if (activity.isDestroyed) return@post
                paired = list.orEmpty().associateBy { it.id }
                if (list?.isEmpty() == true && facts.renewal.on) server.renewKey(false) // the last iPhone is unpaired
                facts = facts.copy(phones = if (list == null) Facts.Phones.Unreadable else Facts.Phones.Loaded(list.map { Facts.Phone(it.id, it.pairedAtMs) }))
            }
        }
    }

    // --- Android's own pages

    private fun self() = Uri.fromParts("package", activity.packageName, null)

    private fun open(vararg intents: Intent) {
        for (intent in intents) {
            try {
                return activity.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (_: SecurityException) {
                continue
            }
        }
    }

    override fun openBluetooth() = open(Intent(Settings.ACTION_BLUETOOTH_SETTINGS), Intent(Settings.ACTION_SETTINGS))

    override fun openWifi() = open(Intent(Settings.Panel.ACTION_WIFI), Intent(Settings.ACTION_WIFI_SETTINGS), Intent(Settings.ACTION_SETTINGS))

    override fun openAboutPhone() = open(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS), Intent(Settings.ACTION_SETTINGS))

    override fun openDeveloperOptions() = open(
        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).putExtra(":settings:fragment_args_key", "toggle_adb_wireless"), // scrolls to Wireless debugging
        Intent(Settings.ACTION_DEVICE_INFO_SETTINGS),
    )

    override fun allowCodeNotifications() = when {
        !granted(PermissionStep.NOTIFICATIONS) -> ask(PermissionStep.NOTIFICATIONS)
        else -> open(
            Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, activity.packageName)
                .putExtra(Settings.EXTRA_CHANNEL_ID, AdbSetupService.CHANNEL_CODE),
        )
    }

    override fun openRole() = activity.startActivity(Intent(activity, RoleActivity::class.java))

    override fun openLanguage() = if (Build.VERSION.SDK_INT >= 33) {
        open(Intent(Settings.ACTION_APP_LOCALE_SETTINGS, self()), Intent(Settings.ACTION_LOCALE_SETTINGS))
    } else {
        open(Intent(Settings.ACTION_LOCALE_SETTINGS))
    }

    // --- Call audio

    override fun startPairing() {
        if (codeNotifications()) AdbSetupService.pair(activity) else allowCodeNotifications()
    }

    override fun testConnection() = AdbSetupService.startServer(activity)

    override fun stopPairing() = AdbSetupService.stop(activity)

    override fun startSound() {
        prefs.edit().remove(SOUND_LATER).apply()
        if (facts.versions.helper) ServerLinkService.start(activity)
    }

    override fun stopSound() {
        server.renewKey(false) // with the helper; a restart of it leaves the switch alone
        ServerLinkService.stop(activity)
    }

    override fun renewKey(on: Boolean) = server.renewKey(on)

    /** Both at once: the server keeps the order, so it runs in the end even if this page is left. */
    override fun restartSound() {
        ServerLinkService.stop(activity)
        ServerLinkService.start(activity)
    }

    override fun checkServer() = server.showStatus()

    override fun soundLater() {
        prefs.edit().putBoolean(SOUND_LATER, true).apply()
        readAndroid()
    }

    override fun grantSecureSettings() = server.grantSecureSettings()

    override fun silencePhone(on: Boolean) {
        server.silencePhone = on
        readAndroid()
        SimBridgeLink.onCheckupChanged()
    }

    override fun showSoundTest(shown: Boolean) = server.silence.watch(shown)
    override fun startSoundTest() = server.silence.start()
    override fun stopSoundTest() = server.silence.stop()
    override fun heardSilence(step: SilenceReport.TestStep, silent: Boolean) = server.silence.listened(step, silent)
    override fun forgetSilence() = server.silence.forget()

    override fun darkScreen(on: Boolean) {
        server.darkScreen = on
        readAndroid()
    }

    override fun share(on: Boolean) = sharing.wifi.switchHere(on)
    override fun shareBluetooth(on: Boolean) = sharing.bluetooth.switchHere(on)
    override fun shareVpn(on: Boolean) = vpn.allow(on)

    override fun shareMinutes(minutes: Int) {
        sharing.ways.setMinutes(minutes)
        onSharing()
    }

    override fun showSharing(shown: Boolean) = sharing.ways.show(shown)

    /** The page has no public name; the last one leads there on every phone. */
    override fun openHotspot() = open(
        Intent("android.settings.TETHER_SETTINGS"), Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
        Intent(Settings.ACTION_WIRELESS_SETTINGS), Intent(Settings.ACTION_SETTINGS),
    )

    override fun stopRecovery() = server.stopRecovery()

    override fun grantCallControl() = server.grantCallControl()

    var welcomed: Boolean
        get() = prefs.getBoolean(WELCOMED, false)
        set(value) = prefs.edit().putBoolean(WELCOMED, value).apply()

    private companion object {
        const val ADB_PAIRED = "adb_paired"
        const val SOUND_LATER = "sound_later"
        const val SLEEP_LATER = "sleep_later"
        const val WELCOMED = "welcomed"
    }
}
