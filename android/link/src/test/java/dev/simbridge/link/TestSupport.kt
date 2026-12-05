package dev.simbridge.link

import dev.simbridge.link.sms.SmsSender
import dev.simbridge.link.sms.SmsStore
import dev.simbridge.link.sms.WatermarkStore
import dev.simbridge.protocol.crypto.Channel
import dev.simbridge.protocol.crypto.Framing
import dev.simbridge.protocol.crypto.HandshakeMode
import dev.simbridge.protocol.crypto.Initiator
import dev.simbridge.protocol.crypto.Session
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.ControlSession
import dev.simbridge.protocol.link.LinkRequest
import dev.simbridge.protocol.link.Preface
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Ack
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.SendSms
import dev.simbridge.protocol.v1.SmsMessage
import org.junit.Assert.assertTrue
import java.io.File
import java.net.Inet4Address
import java.net.Socket
import java.net.SocketException
import java.nio.file.Files

fun tempDir(): File = Files.createTempDirectory("simbridge").toFile().apply { deleteOnExit() }

class FakeSession(override val kind: TransportKind = TransportKind.TCP, key: ByteArray = SoftwareKeyAgreement.generate().publicKey) : ControlSession {
    private val key = key.copyOf()
    private var ids = 100L
    val sent = ArrayList<Envelope>()
    override var isOpen = true
    override val peerStaticKey get() = key.copyOf()

    override fun send(envelope: Envelope.Builder): Long? {
        if (!isOpen) return null
        val id = ids++
        sent += envelope.setRequestId(id).build()
        return id
    }

    override fun sendRaw(envelope: Envelope): Boolean = isOpen.also { if (it) sent += envelope }

    override fun close() {
        isOpen = false
    }

    fun request(id: Long = 1, build: Envelope.Builder.() -> Unit) =
        LinkRequest(this, Envelope.newBuilder().setRequestId(id).apply(build).build())

    fun take(): List<Envelope> = sent.toList().also { sent.clear() }

    fun pushedSms(): List<SmsMessage> = sent.filter { it.hasSmsReceived() }.map { it.smsReceived.message }

    fun ackFor(envelope: Envelope): Envelope =
        Envelope.newBuilder().setRequestId(9).setInReplyTo(envelope.requestId).setAck(Ack.getDefaultInstance()).build()
}

fun sms(id: Long, date: Long = id * 1000, body: String = "text $id", thread: Long = 1, box: SmsMessage.Box = SmsMessage.Box.INBOX): SmsMessage =
    SmsMessage.newBuilder().setId(id).setThreadId(thread).setDateMs(date).setBody(body).setAddress("+15550100").setBox(box).build()

class FakeStore : SmsStore {
    val rows = ArrayList<SmsMessage>()
    var denied = false

    private fun check() {
        if (denied) throw SecurityException("READ_SMS")
    }

    override fun maxInboxId(): Long {
        check()
        return rows.filter { it.box == SmsMessage.Box.INBOX }.maxOfOrNull { it.id } ?: 0
    }

    override fun inboxAfter(id: Long, limit: Int): List<SmsMessage> {
        check()
        return rows.filter { it.box == SmsMessage.Box.INBOX && it.id > id }.sortedBy { it.id }.take(limit)
    }

    override fun history(threadId: Long, beforeDateMs: Long, limit: Int): List<SmsMessage> {
        check()
        return rows.filter { (threadId == 0L || it.threadId == threadId) && (beforeDateMs == 0L || it.dateMs < beforeDateMs) }
            .sortedWith(compareByDescending<SmsMessage> { it.dateMs }.thenByDescending { it.id }).take(limit)
    }

    override fun historyAt(threadId: Long, dateMs: Long, limit: Int): List<SmsMessage> {
        check()
        return rows.filter { (threadId == 0L || it.threadId == threadId) && it.dateMs == dateMs }.sortedByDescending { it.id }.take(limit)
    }

    override fun byId(id: Long): SmsMessage? {
        check()
        return rows.firstOrNull { it.id == id }
    }
}

class MapWatermarks : WatermarkStore {
    val map = HashMap<String, Long>()
    override fun get(peer: String) = map[peer]
    override fun set(peer: String, id: Long) {
        map[peer] = id
    }

    override fun remove(peer: String) {
        map.remove(peer)
    }
}

class FakeSender : SmsSender {
    class Sent(val token: Long, val subscription: Int, val address: String, val body: String)

    val sent = ArrayList<Sent>()
    var sims = setOf(1, 2)
    var default = 1
    var parts = 1
    var failure: RuntimeException? = null
    var resolveFailure: RuntimeException? = null
    var beforeSend: () -> Unit = {}

    override fun resolveSubscription(subscriptionId: Int): Int? {
        resolveFailure?.let { throw it }
        return (if (subscriptionId == 0) default else subscriptionId).takeIf { it in sims }
    }

    override fun partCount(subscriptionId: Int, body: String) = parts

    override fun send(token: Long, subscriptionId: Int, address: String, body: String) {
        beforeSend()
        failure?.let { throw it }
        sent += Sent(token, subscriptionId, address, body)
    }
}

fun sendSms(id: String = "c-1", address: String = "+15550100", body: String = "hello", subscription: Int = 0): SendSms =
    SendSms.newBuilder().setClientMessageId(id).setAddress(address).setBody(body).setSubscriptionId(subscription).build()

fun eventually(what: String = "condition", timeoutMs: Long = 20_000, condition: () -> Boolean) {
    val end = System.nanoTime() + timeoutMs * 1_000_000
    while (!condition()) {
        assertTrue("timed out waiting for $what", System.nanoTime() < end)
        Thread.sleep(5)
    }
}

/** The iPhone's side of one TCP control connection, with the Kotlin Initiator. */
class Remote(port: Int, private val key: SoftwareKeyAgreement, private val responderKey: ByteArray) : AutoCloseable {
    val socket = Socket(Inet4Address.getByName("127.0.0.1"), port).apply { soTimeout = 20_000 }
    private val input = socket.getInputStream().buffered()
    private val output = socket.getOutputStream()
    private lateinit var session: Session
    private var ids = 1L

    /** Null when the phone closed the connection. A timeout is not a close and fails the test. */
    fun receiveRaw(): ByteArray? = try {
        Framing.read(input)
    } catch (_: SocketException) {
        null
    }

    fun connect(mode: HandshakeMode = HandshakeMode.RESUME, secret: ByteArray? = null) = apply {
        output.write(byteArrayOf(Preface.CONTROL))
        val i = Initiator(key, responderKey, mode, secret)
        Framing.write(output, i.clientHello())
        i.readServerHello(receiveRaw()!!)
        val fin = i.readServerFinished(receiveRaw()!!)
        session = fin.session
        Framing.write(output, fin.clientFinished)
    }

    fun send(build: Envelope.Builder.() -> Unit): Long {
        val id = ids++
        val e = Envelope.newBuilder().setRequestId(id).apply(build).build()
        Framing.write(output, session.sealer(Channel.CONTROL).seal(e.toByteArray()))
        return id
    }

    fun receive(): Envelope = Envelope.parseFrom(session.opener(Channel.CONTROL).open(checkNotNull(receiveRaw()) { "closed" }))

    fun receiveUntil(match: (Envelope) -> Boolean): Envelope {
        while (true) receive().let { if (match(it)) return it }
    }

    fun reply(id: Long) = receiveUntil { it.inReplyTo == id }
    fun ack(e: Envelope) = send { inReplyTo = e.requestId; ack = Ack.getDefaultInstance() }
    override fun close() = socket.close()
}

/** The iPhone's side of one TCP audio connection. */
class AudioRemote(port: Int, key: SoftwareKeyAgreement, responderKey: ByteArray) : AutoCloseable {
    val socket = Socket(Inet4Address.getByName("127.0.0.1"), port).apply { soTimeout = 20_000 }
    private val input = socket.getInputStream().buffered()
    private val output = socket.getOutputStream()
    private val session: Session

    init {
        output.write(byteArrayOf(Preface.AUDIO))
        val i = Initiator(key, responderKey, HandshakeMode.RESUME, null)
        Framing.write(output, i.clientHello())
        i.readServerHello(Framing.read(input)!!)
        val fin = i.readServerFinished(Framing.read(input)!!)
        session = fin.session
        Framing.write(output, fin.clientFinished)
    }

    fun send(message: ByteArray) = Framing.write(output, session.sealer(Channel.AUDIO).seal(message))

    /** Null when the phone closed it. */
    fun receive(): ByteArray? = try {
        Framing.read(input)?.let { session.opener(Channel.AUDIO).open(it) }
    } catch (_: SocketException) {
        null
    }

    override fun close() = socket.close()
}

/** Time that moves only in [advance], with the actions that are due then. */
class FakeTime(var now: Long = 1_000_000) {
    private class Due(val at: Long, val action: () -> Unit)

    private val due = ArrayList<Due>()

    fun later(delayMs: Long, action: () -> Unit) {
        due += Due(now + delayMs, action)
    }

    val waiting get() = due.size

    /** Actions that were run. */
    var ran = 0
        private set

    fun advance(ms: Long) {
        val end = now + ms
        while (true) {
            val next = due.filter { it.at <= end }.minByOrNull { it.at } ?: break
            due.remove(next)
            now = maxOf(now, next.at)
            ran++
            next.action()
        }
        now = end
    }
}
