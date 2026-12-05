package dev.simbridge.ui.model

import dev.simbridge.link.files.FileTransfer
import dev.simbridge.server.SilenceReport
import dev.simbridge.ui.PermissionStep

/** What the screens can ask for. Each of them is one tap of the user; nothing here happens by itself. */
internal interface Actions {
    fun turnOn() = Unit
    fun turnOff() = Unit
    fun restartLink() = Unit

    /** Android's own question, or its settings page when it does not ask any more. */
    fun ask(step: PermissionStep) = Unit
    fun openPermissionSettings(step: PermissionStep) = Unit

    /** Android's own question whether the link may run while this phone sleeps, once; after that, its list of such apps. */
    fun exempt() = Unit
    fun exemptLater() = Unit
    fun openBatteryList() = Unit
    fun openBattery() = Unit

    /** Android's page about SimBridge, with its battery use. */
    fun openAppInfo() = Unit

    fun readHistory() = Unit

    /** Opens the share sheet; who gets it is chosen there. */
    fun shareHistory() = Unit

    fun pair() = Unit
    fun readPhones() = Unit
    fun unpair(id: String) = Unit

    fun openBluetooth() = Unit
    fun openWifi() = Unit
    fun openAboutPhone() = Unit
    fun openDeveloperOptions() = Unit
    fun allowCodeNotifications() = Unit
    fun openLanguage() = Unit

    /** Where the role of this phone is changed. */
    fun openRole() = Unit

    /** Waits for the dialog "Pair device with pairing code", then asks for its code in a notification. */
    fun startPairing() = Unit

    /** Connects to this phone's Wireless debugging once and looks whether commands run. */
    fun testConnection() = Unit
    fun stopPairing() = Unit

    fun startSound() = Unit
    fun stopSound() = Unit
    fun restartSound() = Unit
    fun checkServer() = Unit
    fun soundLater() = Unit

    /** Whether this phone is silent while a call is on the iPhone. */
    fun silencePhone(on: Boolean) = Unit

    /** Whether its display stays dark then. */
    fun darkScreen(on: Boolean) = Unit

    /** The page about the sound of calls is on the screen. */
    fun showSoundTest(shown: Boolean) = Unit
    fun startSoundTest() = Unit
    fun stopSoundTest() = Unit

    /** What the user heard of this phone in a step of it. */
    fun heardSilence(step: SilenceReport.TestStep, silent: Boolean) = Unit

    /** Only after a confirmation. */
    fun forgetSilence() = Unit

    fun makeReport() = Unit

    /** Opens the share sheet with what the page shows. */
    fun shareReport(text: String) = Unit
    fun copyReport(text: String) = Unit

    /** Switching it on only after a confirmation. */
    fun allowReport(on: Boolean) = Unit

    /** The hotspot of this phone, through the helper. */
    fun share(on: Boolean) = Unit

    /** The same over Bluetooth. */
    fun shareBluetooth(on: Boolean) = Unit

    /** The VPN of this phone for the devices that share its internet. */
    fun shareVpn(on: Boolean) = Unit

    /** 0: it stays on until somebody turns it off. */
    fun shareMinutes(minutes: Int) = Unit

    /** The page about it is on the screen: it is kept up to date. */
    fun showSharing(shown: Boolean) = Unit

    /** Android's own page. */
    fun openHotspot() = Unit

    fun answerFile(file: FileTransfer, yes: Boolean) = Unit
    fun cancelFile(file: FileTransfer) = Unit
    fun dismissFile(file: FileTransfer) = Unit
    fun acceptAllFiles(on: Boolean) = Unit
    fun openDownloads() = Unit

    /** Android's own question whether SimBridge may screen calls. */
    fun askScreening() = Unit
    fun openExactAlarms() = Unit

    /** Only after a confirmation that says what it means. */
    fun mirror(on: Boolean) = Unit
    fun mirrorApp(id: String, on: Boolean) = Unit

    /** Switching it on only after a confirmation. */
    fun mirrorCodes(id: String, on: Boolean) = Unit
    fun openMirrorAccess() = Unit
    fun readApps() = Unit

    /** The iPhone may change settings of this phone. Switching it on only after a confirmation. */
    fun allowControls(on: Boolean) = Unit

    /** The iPhone may mark messages read and delete them, and delete calls. Switching on only after a confirmation. */
    fun allowMessages(on: Boolean) = Unit

    /** Then Android asks for its permission, if it is missing. */
    fun allowCalls(on: Boolean) = Unit

    fun readPrivacy() = Unit
    fun readMobileData() = Unit

    /** The helper's own pairing renews itself. Switching it on only after a confirmation. */
    fun renewKey(on: Boolean) = Unit

    /** SimBridge does not turn on Wireless debugging by itself any more. */
    fun stopRecovery() = Unit

    /** The next two only after a confirmation that says what they do. The first also lets SimBridge use the permission. */
    fun grantSecureSettings() = Unit
    fun grantCallControl() = Unit
}
