package dev.simbridge.ui.model

import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.TrafficStats
import android.os.Process
import dev.simbridge.link.LinkBytes
import dev.simbridge.link.SimBridgeLink
import java.text.Collator

/** Reads [Extras] from Android. */
internal object AndroidExtras {
    /** Android's count of this app's network bytes when this process began; -1: it does not say. */
    private var baseline = -1L
    private var since = 0L

    /** As early as possible in the process. */
    fun begin() {
        since = System.currentTimeMillis()
        baseline = counted()
    }

    private fun counted(): Long {
        val uid = Process.myUid()
        val rx = TrafficStats.getUidRxBytes(uid)
        val tx = TrafficStats.getUidTxBytes(uid)
        return if (rx < 0 || tx < 0) -1 else rx + tx
    }

    /** Without [Privacy.mobile], which takes longer. */
    fun privacy(before: Privacy): Privacy {
        val now = counted()
        return Privacy(
            since, LinkBytes.bluetooth.total, LinkBytes.localNetwork.total, if (now < 0 || baseline < 0) null else maxOf(0, now - baseline), before.mobile,
        )
    }

    /** Blocking. An app may ask about its own use without a permission. */
    fun mobile(context: Context): Long? = try {
        val now = System.currentTimeMillis()
        val manager = context.getSystemService(NetworkStatsManager::class.java)
        @Suppress("DEPRECATION") // the only way to name a kind of network here
        manager.queryDetailsForUid(ConnectivityManager.TYPE_MOBILE, null, now - 30L * 86_400_000, now, Process.myUid()).use { stats ->
            var bytes = 0L
            val bucket = NetworkStats.Bucket()
            while (stats.hasNextBucket()) {
                stats.getNextBucket(bucket)
                bytes += bucket.rxBytes + bucket.txBytes
            }
            bytes
        }
    } catch (_: RuntimeException) {
        null
    }

    private inline fun <T> NetworkStats.use(read: (NetworkStats) -> T): T = try {
        read(this)
    } finally {
        close()
    }

    /** Blocking: what has an icon in the launcher, by name, without SimBridge. */
    fun apps(context: Context): List<Mirror.App> {
        val manager = context.packageManager
        val chosen = SimBridgeLink.mirrorApps(context)
        val codes = SimBridgeLink.mirrorCodes(context)
        val order = Collator.getInstance()
        val names = manager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .associate { it.activityInfo.packageName to it.activityInfo.applicationInfo.loadLabel(manager).toString() }
        return (names.keys - context.packageName).map { Mirror.App(it, names.getValue(it), it in chosen, it in codes) }
            .sortedWith(compareByDescending<Mirror.App> { it.chosen }.thenComparator { a, b -> order.compare(a.name, b.name) })
    }
}
