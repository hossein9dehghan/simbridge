package dev.simbridge.report

/** Which kinds of errors came, where and how often, since the process began. Never what they say, which may quote anything. Thread-safe. No Android classes. */
internal object RecentErrors {
    enum class Place { SCREENS, HELPER, CRASH }

    data class Kind(val place: Place, val type: String)

    private val counts = LinkedHashMap<Kind, Int>()

    @Synchronized
    fun note(place: Place, error: Throwable) = note(place, error.javaClass.simpleName)

    /** [type]: the name of a class. */
    @Synchronized
    fun note(place: Place, type: String) {
        val kind = Kind(place, type)
        // The newest last.
        counts[kind] = (counts.remove(kind) ?: 0) + 1
        if (counts.size > MOST) counts.remove(counts.keys.first())
    }

    @Synchronized
    fun all(): Map<Kind, Int> = LinkedHashMap(counts)

    private const val MOST = 20
}
