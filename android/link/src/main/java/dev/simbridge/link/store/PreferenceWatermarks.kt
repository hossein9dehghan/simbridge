package dev.simbridge.link.store

import android.content.Context
import dev.simbridge.link.sms.WatermarkStore

/** Row ids and other marks only; nothing about the messages, calls or contacts themselves. Each [name] is its own store. */
internal class PreferenceWatermarks(context: Context, name: String) : WatermarkStore {
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun get(peer: String): Long? = if (prefs.contains(peer)) prefs.getLong(peer, 0) else null

    override fun set(peer: String, id: Long) = prefs.edit().putLong(peer, id).apply()

    override fun remove(peer: String) = prefs.edit().remove(peer).apply()
}
