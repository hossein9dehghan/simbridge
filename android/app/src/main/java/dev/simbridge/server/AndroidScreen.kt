package dev.simbridge.server

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.PowerManager

/** [DarkScreen.Screen] on the real phone. [off] asks the helper, so it is watched only while that is there, on the main thread. */
internal class AndroidScreen(private val context: Context, private val off: () -> Unit) : DarkScreen.Screen {
    private val power = context.getSystemService(PowerManager::class.java)
    private val audio = context.getSystemService(AudioManager::class.java)
    private var news: BroadcastReceiver? = null

    override val on get() = power.isInteractive
    override val busy get() = audio.mode == AudioManager.MODE_IN_COMMUNICATION
    override fun sleep() = off()

    fun watch(dark: DarkScreen) {
        if (news != null) return
        news = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                SoundLog.out("screen ${intent.action?.substringAfterLast('.')}")
                when (intent.action) {
                    Intent.ACTION_SCREEN_ON -> dark.turnedOn()
                    Intent.ACTION_SCREEN_OFF -> dark.turnedOff()
                    Intent.ACTION_USER_PRESENT -> dark.unlocked()
                }
            }
        }.also {
            val changes = IntentFilter(Intent.ACTION_SCREEN_ON)
            changes.addAction(Intent.ACTION_SCREEN_OFF)
            changes.addAction(Intent.ACTION_USER_PRESENT)
            context.registerReceiver(it, changes) // the system only
        }
        dark.begin()
    }

    fun unwatch(dark: DarkScreen) {
        news?.let(context::unregisterReceiver)
        news = null
        dark.forget()
    }
}
