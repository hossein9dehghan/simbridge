package dev.simbridge.boot

/**
 * What happens when Android says that the phone has started or the app was updated: what was on comes back, what was off stays
 * off. No Android here; [Phone] is the rest.
 */
internal class BootStart(private val phone: Phone) {
    enum class Event { BOOT, UPDATE }

    interface Phone {
        /** Before the first unlock after a restart neither our storage nor our keys can be read. */
        val unlocked: Boolean
        val linkOn: Boolean
        val helperOn: Boolean

        /** The broadcast has come for this start of the phone. */
        fun heard()

        /** Each may throw: Android may refuse a foreground service. */
        fun startLink()

        /** Wireless debugging may be turned on for the helper, if the user agreed to it. */
        fun recoverHelper()
        fun startHelper()
        fun refused(what: String, e: RuntimeException)
    }

    fun run(event: Event) {
        if (!phone.unlocked) return // nothing to read yet; Android calls again after the unlock
        if (event == Event.BOOT) phone.heard()
        if (phone.linkOn) attempt("link", phone::startLink)
        if (phone.helperOn) {
            attempt("recovery", phone::recoverHelper)
            attempt("helper", phone::startHelper)
        }
    }

    private fun attempt(what: String, action: () -> Unit) = try {
        action()
    } catch (e: RuntimeException) {
        phone.refused(what, e)
    }

    companion object {
        /** Nothing else of the broadcast is looked at. */
        fun eventOf(action: String?): Event? = when (action) {
            "android.intent.action.BOOT_COMPLETED" -> Event.BOOT
            "android.intent.action.MY_PACKAGE_REPLACED" -> Event.UPDATE
            else -> null
        }
    }
}

/**
 * Whether Android told us of the last start of the phone at all: it may not (the app was force-stopped, or Samsung put it to
 * sleep). [known]: the last start we were told of or the app was opened in; 0: none.
 */
internal data class BootNotes(val known: Int = 0, val missed: Int = 0) {
    fun heard(boot: Int) = BootNotes(maxOf(known, boot), if (missed == boot) 0 else missed)

    /** The app was opened by the user. */
    fun opened(boot: Int) = if (boot <= known || known == 0) copy(known = maxOf(known, boot)) else BootNotes(boot, boot)
}
