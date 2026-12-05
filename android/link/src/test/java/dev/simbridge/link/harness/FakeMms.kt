package dev.simbridge.link.harness

import dev.simbridge.link.files.Blob
import dev.simbridge.link.files.PullSource
import dev.simbridge.link.mms.MmsRows
import dev.simbridge.link.mms.MmsStore
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.protocol.v1.MmsMessage

/** Invented picture messages. */
internal class FakeMms : MmsStore, PullSource {
    private val all = ArrayList<MmsMessage>()
    private var ids = 0L
    var denied = false

    /** The original of every picture; the thumbnail is a small part of it. */
    var picture = ByteArray(90_000) { (it * 7).toByte() }
    override val gattLimit = 300L * 1024

    @Synchronized
    fun add(
        text: String = "Harness picture", parts: Int = 1, dateS: Long = 1_700_000_000 + ids, downloaded: Boolean = true, group: Boolean = false, name: String = "harness.jpg",
        from: String = "+15550177", thread: Long = 7,
    ): Long {
        val id = ++ids
        val addresses = listOf(MmsRows.Address(from, MmsRows.FROM), MmsRows.Address("insert-address-token", MmsRows.TO)) +
            (if (group) listOf(MmsRows.Address("+15550188", MmsRows.TO), MmsRows.Address("+15550199", MmsRows.CC)) else emptyList())
        all += MmsRows.message(id, thread, dateS, 1, false, 1, "", downloaded, addresses, listOf(MmsRows.Part(id * 100, "text/plain", "", text, 0)) + pictures(id, parts, name), emptyList())
        return id
    }

    private fun pictures(id: Long, count: Int, name: String) = (1..count).map { MmsRows.Part(id * 100 + it, "image/jpeg", name, null, picture.size.toLong()) }

    @Synchronized
    fun complete(id: Long) {
        val at = all.indexOfFirst { it.id == id }
        val whole = MmsRows.message(id, 7, 0, 1, false, 1, "", true, emptyList(), pictures(id, 1, "late.jpg"), emptyList())
        all[at] = all[at].toBuilder().addAllParts(whole.partsList).build()
    }

    @Synchronized
    fun clear() {
        all.clear()
        ids = 0
    }

    private fun check() {
        if (denied) throw SecurityException("READ_SMS")
    }

    private fun fetched() = all.filter { !it.notDownloaded }

    @Synchronized
    override fun maxId(): Long {
        check()
        return fetched().maxOfOrNull { it.id } ?: 0
    }

    @Synchronized
    override fun after(id: Long, limit: Int) = check().let { fetched().filter { it.id > id }.sortedBy { it.id }.take(limit) }

    @Synchronized
    override fun rows(sinceMs: Long, beforeMs: Long, limit: Int) =
        check().let { all.filter { it.dateMs >= sinceMs && (beforeMs == 0L || it.dateMs < beforeMs) }.sortedWith(compareByDescending<MmsMessage> { it.dateMs }.thenByDescending { it.id }).take(limit) }

    @Synchronized
    override fun rowsAt(dateMs: Long, limit: Int) = check().let { all.filter { it.dateMs == dateMs }.sortedByDescending { it.id }.take(limit) }

    @Synchronized
    override fun open(peer: String, pull: FilePull): Blob? {
        check()
        if (all.none { m -> m.partsList.any { it.id == pull.mmsPartId } }) return null
        if (pull.thumbnail) return Blob(2_000) { picture.copyOf(2_000) }
        return Blob(picture.size.toLong()) { picture.copyOfRange(pull.offset.toInt(), minOf(picture.size, pull.offset.toInt() + pull.length)) }
    }
}
