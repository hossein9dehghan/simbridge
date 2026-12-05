package dev.simbridge.remote

import android.content.Context

/** The way from the screens to calls. The parts that have calls and service codes set it when the role begins (SimBridgeApp.begin); the screens only ask. */
object CallDoor {
    /** [subscription] 0: the phone's own choice. The number was looked at before: no emergency number, no code. Main thread. */
    fun interface Calls {
        fun place(context: Context, number: String, subscription: Int)
    }

    /** USSD and other service codes, as they were typed. Main thread. */
    fun interface Codes {
        fun run(context: Context, code: String, subscription: Int)
    }

    /** Null: calls come with a later version, and the screens say so. */
    @Volatile
    var calls: Calls? = null

    @Volatile
    var codes: Codes? = null
}
