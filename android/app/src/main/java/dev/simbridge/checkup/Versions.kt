package dev.simbridge.checkup

/** What a version of Android has at all, whatever the phone: the reasons are in `docs/android-versions.md`. No Android types. */
internal data class Versions(val sdk: Int = NEWEST) {
    /** Wireless debugging, with which this phone starts the helper itself, and a shell that may hear calls: neither is in Android 10 or older. */
    val helper: Boolean get() = sdk >= 30

    /** Android 11 lets the shell record only while something of it is on the screen, as far as its source says. Nobody has tried it. */
    val captureKnown: Boolean get() = sdk >= 31

    /** "Manage ongoing calls" for apps that are not the dialer. */
    val callControl: Boolean get() = sdk >= 31

    /** Bluetooth has a question of its own; before that it comes with the install. */
    val bluetoothAsks: Boolean get() = sdk >= 31

    /** Bluetooth LE channels (L2CAP CoC) for call sound; Android 8 and 9 have only GATT, so sound goes over Wi-Fi or not at all. */
    val l2cap: Boolean get() = sdk >= 29

    /** The role "call screening" for an app that is not the dialer: refusing calls of the block list before they ring. */
    val screening: Boolean get() = sdk >= 29

    /** Received files go to Downloads (MediaStore). Before Android 10, SimBridge's own folder (`OldDownloads`). */
    val downloads: Boolean get() = sdk >= 29

    /** A public way to end or decline a call (`TelecomManager.endCall`); Android 8.0 and 8.1 only have the phone's hidden one. */
    val endCall: Boolean get() = sdk >= 28

    /** The signal level of each SIM. */
    val signalOfSim: Boolean get() = sdk >= 28

    companion object {
        const val NEWEST = 36

        /** minSdk: Android 8.0. */
        const val OLDEST = 26
    }
}
