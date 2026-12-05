package dev.simbridge.link.contacts

import com.google.protobuf.ByteString
import dev.simbridge.link.DatePager
import dev.simbridge.link.sms.WatermarkStore
import dev.simbridge.link.store.AtomicTextFile
import dev.simbridge.link.store.peerTag
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkClock
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Contact
import dev.simbridge.protocol.v1.ContactsPage
import dev.simbridge.protocol.v1.EmailAddress
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.PhoneNumber
import dev.simbridge.protocol.v1.Error as ProtoError

/**
 * The contacts for the iPhones (`sync.md`): answers pulls, and pushes changes on the active session.
 *
 * A token is a revision of the [ContactIndex]: "everything up to here". A full sync is the same as a change since the
 * beginning, so every page can be stored with its token and continued from, also in the middle and in a later session.
 * Only the contacts of one page are ever loaded.
 *
 * Pushes begin where the iPhone certainly is: the token of its last request, or the last push it acknowledged. Within a
 * session they go on from what was sent in it. An iPhone that never asked is never pushed to.
 *
 * Not thread-safe: use from one thread.
 */
internal class ContactSync(
    private val source: ContactSource,
    private val file: AtomicTextFile,
    private val marks: WatermarkStore,
    private val clock: LinkClock,
    /** Runs an action later on the same thread. */
    private val later: (delayMs: Long, action: () -> Unit) -> Unit,
    private val newEpoch: () -> Long,
    /** Whether an iPhone is still paired; asked when one was unpaired. */
    private val anyPaired: () -> Boolean,
    private val limits: Limits = Limits(),
) {
    class Limits(
        val maxContacts: Int = 60,
        val maxBytes: Int = DatePager.MAX_BYTES,
        /** On Bluetooth a page of [maxBytes] would keep a ringing call waiting for seconds. */
        val maxGattBytes: Int = 12 * 1024,
        val maxTombstones: Int = ContactIndex.MAX_TOMBSTONES,
        /** Between two pushes to one iPhone, and between two scans for them. */
        val pushGapMs: Long = 60_000,
        /** Android reports one edit several times. */
        val settleMs: Long = 5_000,
        /** Between two scans for requests. */
        val scanGapMs: Long = 10_000,
        /** Scanned again for a request or a new session even if Android reported nothing. */
        val scanAgeMs: Long = 3_600_000,
    )

    private class Feed(val peer: String) {
        var active: ControlSession? = null

        /** On [session] everything up to [revision] was sent. */
        var session: ControlSession? = null
        var revision = 0L

        /** The iPhone is in the middle of a pull there: what it has is not known until it is through. */
        var pulling = false
        var lastSentMs: Long? = null
        var waiting = false
        val unconfirmed = HashMap<Pair<ControlSession, Long>, Long>()
    }

    private class Page(val contacts: List<Contact>, val revision: Long, val hasMore: Boolean)

    private val feeds = HashMap<String, Feed>()
    private var loaded: ContactIndex? = null
    private var dirty = true
    private var lastScanMs: Long? = null

    // ------------------------------------------------------------ index

    private fun index(): ContactIndex = loaded ?: ContactIndex.load(file, newEpoch, limits.maxTombstones).also { loaded = it }

    /** Looks at the contacts if they may have changed and [gapMs] passed since the last time, or if that was long ago. */
    private fun refresh(gapMs: Long) {
        val age = lastScanMs?.let { clock.nowMs() - it }
        if (age != null && age < limits.scanAgeMs && !(dirty && age >= gapMs)) return
        dirty = false // changes during the scan come again
        try {
            index().update(source::scan)
            lastScanMs = clock.nowMs()
        } catch (e: Exception) {
            dirty = true
            lastScanMs = null
            throw e
        }
    }

    private fun token(revision: Long) = "$TOKEN.${java.lang.Long.toHexString(index().epoch)}.$revision"

    /** Null: not one of ours, or too old to know what was deleted since. */
    private fun revision(token: String): Long? {
        val revision = token.substringAfterLast('.').toLongOrNull() ?: return null
        return revision.takeIf { it >= 0 && token(it) == token && index().knows(it) }
    }

    // ------------------------------------------------------------ pull

    fun onRequest(request: LinkRequest) {
        try {
            source.checkPermission()
            answer(request)
        } catch (_: SecurityException) {
            request.error(ProtoError.Code.PERMISSION_DENIED)
        }
    }

    private fun answer(request: LinkRequest) {
        val session = request.session
        val peer = peerTag(session.peerStaticKey)
        refresh(limits.scanGapMs)
        val token = request.envelope.contactsSyncRequest.sinceToken
        val since = if (token.isEmpty()) 0 else revision(token)
        if (since == null) {
            request.error(ProtoError.Code.INVALID_ARGUMENT, "since_token")
            return
        }
        val page = if (token.isEmpty()) page(0, index().all(), session) else page(since, index().after(since), session)
        setMark(peer, since)
        val feed = feeds.getOrPut(peer) { Feed(peer) }
        request.reply(Envelope.newBuilder().setContactsPage(message(page)))
        feed.session = session
        feed.revision = page.revision
        feed.pulling = page.hasMore
        feed.lastSentMs = clock.nowMs()
        if (dirty && !page.hasMore) wake(feed)
    }

    private fun message(page: Page) =
        ContactsPage.newBuilder().addAllContacts(page.contacts).setHasMore(page.hasMore).setNextToken(token(page.revision))

    private fun page(since: Long, changes: Sequence<ContactIndex.Entry>, session: ControlSession): Page {
        val maxBytes = if (session.kind == TransportKind.GATT) limits.maxGattBytes else limits.maxBytes
        val out = ArrayList<Contact>()
        var bytes = 0
        var revision = since
        for (entries in changes.chunked(LOADED)) {
            val details = entries.filterNot { it.deleted }.map { it.id }.let { if (it.isEmpty()) emptyList() else source.details(it) }.associateBy { it.id }
            for (entry in entries) {
                val contact = contact(entry, details[entry.id])
                if (contact != null) {
                    val size = contact.serializedSize + DatePager.FIELD_OVERHEAD
                    if (out.size == limits.maxContacts || (out.isNotEmpty() && bytes + size > maxBytes)) return Page(out, revision, true)
                    out += contact
                    bytes += size
                } else {
                    dirty = true // gone since the scan; the next one makes a tombstone of it
                }
                revision = entry.revision
            }
        }
        return Page(out, index().last, false)
    }

    /** Under the key of the index, also if Android changed it a moment ago: then the old one becomes a tombstone next time. */
    private fun contact(entry: ContactIndex.Entry, details: ContactDetails?): Contact? {
        val contact = Contact.newBuilder().setLookupKey(entry.lookupKey)
        if (entry.deleted) return contact.setDeleted(true).build()
        if (details == null) return null
        contact.setDisplayName(clip(details.name, MAX_NAME)).setStarred(details.starred)
        val numbers = details.numbers.filter { it.number.isNotBlank() }.distinctBy { it.number to it.label }
        for (n in numbers.take(MAX_NUMBERS)) {
            contact.addNumbers(
                PhoneNumber.newBuilder().setNumber(clip(n.number, MAX_TEXT)).setLabel(clip(n.label, MAX_TEXT)).setId(n.id).setKind(n.word)
                    .setNormalized(ContactNumbers.normalize(clip(n.number, MAX_TEXT), n.e164, source::e164)),
            )
        }
        val emails = details.emails.filter { it.address.isNotBlank() }.distinctBy { it.address to it.label }
        for (e in emails.filter { it.address.length <= ContactEdits.MAX_EMAIL }.take(ContactEdits.MAX_EMAILS)) {
            contact.addEmails(EmailAddress.newBuilder().setAddress(e.address).setLabel(clip(e.label, MAX_TEXT)).setId(e.id).setKind(e.word))
        }
        // Who does not see all of it must not say how all of it should be.
        val whole = details.name.length <= MAX_NAME && contact.numbersCount == numbers.size && contact.emailsCount == emails.size &&
            numbers.all { it.number.length <= MAX_TEXT && it.label.length <= MAX_TEXT } && emails.all { it.label.length <= MAX_TEXT }
        if (details.editable && whole) {
            contact.setVersion(ContactCard.version(details.name, details.numbers.map { it.number to it.kind }, details.emails.map { it.address to it.kind }))
        }
        if (details.hasPhoto) source.thumbnail(entry.id)?.takeIf(Thumbnails::fits)?.let { contact.setThumbnailJpeg(ByteString.copyFrom(it)) }
        return contact.build()
    }

    // ------------------------------------------------------------ push

    /** A phone was paired (again): it knows nothing yet. */
    fun onPaired(peerStaticKey: ByteArray) = forget(peerTag(peerStaticKey))

    fun onUnpaired(peerStaticKey: ByteArray) {
        val peer = peerTag(peerStaticKey)
        forget(peer)
        feeds.remove(peer)
        if (anyPaired()) return
        file.delete()
        loaded = null
        lastScanMs = null
        dirty = true
    }

    private fun forget(peer: String) {
        marks.remove(peer)
        marks.remove(epochOf(peer))
        feeds[peer]?.let {
            it.session = null
            it.unconfirmed.clear()
        }
    }

    fun onActiveChanged(peerStaticKey: ByteArray, session: ControlSession?) {
        val peer = peerTag(peerStaticKey)
        val feed = feeds.getOrPut(peer) { Feed(peer) }
        feed.active = session
        if (session != null) wake(feed)
    }

    fun onClosed(session: ControlSession) {
        val feed = feeds[peerTag(session.peerStaticKey)] ?: return
        if (feed.active === session) feed.active = null
        if (feed.session === session) feed.session = null
        feed.unconfirmed.keys.removeAll { it.first === session }
    }

    /** The answer to a push. False if it belongs to something else. */
    fun onResponse(session: ControlSession, envelope: Envelope): Boolean {
        val feed = feeds[peerTag(session.peerStaticKey)] ?: return false
        val revision = feed.unconfirmed.remove(session to envelope.inReplyTo) ?: return false
        if (!envelope.hasAck()) {
            // It was not stored, so nothing may follow it: silence until the iPhone asks.
            forget(feed.peer)
        } else if (revision > (mark(feed.peer) ?: return true)) {
            setMark(feed.peer, revision)
        }
        return true
    }

    /** Contacts may have changed. Android says so often, also while an account synchronizes. */
    fun onChanged() {
        dirty = true
        feeds.values.forEach(::wake)
    }

    private fun wake(feed: Feed) {
        if (feed.waiting || feed.active == null) return
        feed.waiting = true
        val quiet = maxOf(feed.lastSentMs ?: -limits.pushGapMs, lastScanMs?.takeIf { dirty } ?: -limits.pushGapMs) + limits.pushGapMs - clock.nowMs()
        later(maxOf(limits.settleMs, quiet)) {
            feed.waiting = false
            push(feed)
        }
    }

    private fun push(feed: Feed) {
        val session = feed.active ?: return
        val mark = mark(feed.peer) ?: return
        if (feed.session === session && feed.pulling) return
        if (feed.lastSentMs.let { it != null && clock.nowMs() - it < limits.pushGapMs }) return wake(feed)
        try {
            source.checkPermission()
            refresh(limits.pushGapMs)
        } catch (_: SecurityException) {
            return // the iPhone learns it from its next request
        }
        val since = if (feed.session === session) feed.revision else mark
        if (!index().knows(since)) return // the iPhone learns it from its next request
        val page = page(since, index().after(since), session)
        if (dirty) wake(feed)
        if (page.contacts.isEmpty()) return
        val id = session.send(Envelope.newBuilder().setContactsPage(message(page))) ?: return
        feed.session = session
        feed.revision = page.revision
        feed.pulling = false
        feed.lastSentMs = clock.nowMs()
        feed.unconfirmed[session to id] = page.revision
        if (page.hasMore) wake(feed)
    }

    private fun epochOf(peer: String) = "$peer.epoch"

    private fun mark(peer: String): Long? = marks.get(peer)?.takeIf { marks.get(epochOf(peer)) == index().epoch }

    private fun setMark(peer: String, revision: Long) {
        marks.set(epochOf(peer), index().epoch)
        marks.set(peer, revision)
    }

    companion object {
        private const val TOKEN = "1"

        /** Contacts loaded at a time, because pictures may fill a page early. */
        private const val LOADED = 20
        const val MAX_NAME = 200
        const val MAX_TEXT = 64
        const val MAX_NUMBERS = 20

        /** At most [max] chars, not in the middle of a character. */
        fun clip(text: String, max: Int): String = when {
            text.length <= max -> text
            text[max - 1].isHighSurrogate() -> text.take(max - 1)
            else -> text.take(max)
        }
    }
}
