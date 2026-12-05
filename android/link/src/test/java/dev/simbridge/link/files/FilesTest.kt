package dev.simbridge.link.files

import com.google.protobuf.ByteString
import dev.simbridge.link.FakeSession
import dev.simbridge.link.FakeTime
import dev.simbridge.link.store.peerTag
import dev.simbridge.link.tempDir
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error
import dev.simbridge.protocol.v1.Error.Code
import dev.simbridge.protocol.v1.FileChunk
import dev.simbridge.protocol.v1.FileOffer
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.protocol.v1.FileState
import dev.simbridge.protocol.v1.FileState.Failure
import dev.simbridge.protocol.v1.FileState.State
import dev.simbridge.protocol.v1.FilesRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import kotlin.random.Random

class FilesTest {
    private val time = FakeTime()
    private val dir = tempDir()
    private val published = ArrayList<Triple<ByteArray, String, String>>()
    private var free = 1L shl 40
    private var publishFails = false
    private var all = false
    private val sink = object : FileSink {
        override fun freeBytes() = free
        override fun publish(file: File, name: String, contentType: String) {
            if (publishFails) throw IOException("no")
            published += Triple(file.readBytes(), name, contentType)
        }
    }
    private var ids = 0
    private var parts: PullSource? = null
    private lateinit var incoming: IncomingFiles
    private lateinit var outgoing: OutgoingFiles
    private lateinit var desk: FileDesk
    private val ip = FakeSession()
    private val ble = FakeSession(TransportKind.GATT, ip.peerStaticKey)
    private val peer = peerTag(ip.peerStaticKey)

    init {
        start()
        active(ip)
    }

    /** Also what a new process finds. */
    private fun start() {
        incoming = IncomingFiles(dir, sink, { time.now }, { time.now }, time::later, { all }) {}
        outgoing = OutgoingFiles(dir, { time.now }, time::later, { "out-${++ids}" }) {}
        desk = FileDesk(incoming, outgoing, parts, null) { it() }
    }

    private fun active(session: FakeSession?) = desk.onActiveChanged(ip.peerStaticKey, session)

    private val content = Random(1).nextBytes(300_000)

    private fun offer(id: String = "t-1", bytes: ByteArray = content, name: String = "IMG 1.jpg", size: Long = bytes.size.toLong()): FileOffer =
        FileOffer.newBuilder().setTransferId(id).setName(name).setContentType("image/jpeg").setSize(size)
            .setSha256(ByteString.copyFrom(MessageDigest.getInstance("SHA-256").digest(bytes))).build()

    private var requests = 50L

    private fun ask(s: FakeSession, build: Envelope.Builder.() -> Unit): Envelope {
        val id = requests++
        desk.onRequest(s.request(id, build))
        return s.sent.last { it.inReplyTo == id }
    }

    private fun send(s: FakeSession = ip, o: FileOffer = offer()): Envelope = ask(s) { fileOffer = o }

    private fun FakeSession.pulls(): List<Envelope> = sent.filter { it.hasFilePull() }.also { sent.removeAll(it) }
    private fun FakeSession.told(): List<FileState> = sent.filter { it.hasFileState() && it.inReplyTo == 0L }.map { it.fileState }

    private fun answer(s: FakeSession, pull: Envelope, bytes: ByteArray = content, shorter: Int = 0): Int {
        val p = pull.filePull
        val end = minOf(p.offset.toInt() + p.length, bytes.size) - shorter
        val chunk = FileChunk.newBuilder().setOffset(p.offset).setTotal(bytes.size.toLong()).setData(ByteString.copyFrom(bytes, p.offset.toInt(), end - p.offset.toInt())).build()
        desk.onResponse(s, Envelope.newBuilder().setRequestId(1).setInReplyTo(pull.requestId).setFileChunk(chunk).build())
        return end - p.offset.toInt()
    }

    private fun error(s: FakeSession, pull: Envelope, code: Code) =
        desk.onResponse(s, Envelope.newBuilder().setRequestId(1).setInReplyTo(pull.requestId).setError(Error.newBuilder().setCode(code)).build())

    /** The iPhone answers everything that is asked. */
    private fun serve(s: FakeSession, bytes: ByteArray = content, rounds: Int = 1_000) {
        repeat(rounds) {
            val due = s.pulls()
            if (due.isEmpty()) return
            due.forEach { answer(s, it, bytes) }
        }
    }

    private fun one() = incoming.list().single()

    @Test
    fun `nothing is asked for before the user of this phone said yes`() {
        assertEquals(State.ASKING, send().fileState.state)
        time.advance(1_000)
        assertTrue(ip.pulls().isEmpty())
        incoming.accept(peer, "t-1")
        val pulls = ip.pulls()
        assertEquals("two at a time", listOf(0L, 65_536L), pulls.map { it.filePull.offset })
        assertTrue(pulls.all { it.filePull.length == 65_536 && it.inReplyTo == 0L })
        pulls.forEach { answer(ip, it) }
        serve(ip)
        assertArrayEquals(content, published.single().first)
        assertEquals("IMG 1.jpg" to "image/jpeg", published.single().let { it.second to it.third })
        assertEquals(State.DONE, one().state)
        assertEquals(State.DONE, ip.told().last().state)
        assertEquals(content.size.toLong(), ip.told().last().received)
        assertTrue("nothing is left over", dir.listFiles()!!.none { it.name.endsWith(".part") })
        assertEquals("a repeat of the offer is answered with how it ended", State.DONE, send().fileState.state)
        assertTrue(ip.pulls().isEmpty())
    }

    @Test
    fun `refused, taken back and forgotten`() {
        send()
        incoming.refuse(peer, "t-1")
        assertEquals(State.REFUSED, ip.told().last().state)
        send(o = offer("t-2"))
        time.advance(FileRules.ANSWER_MS)
        assertEquals(State.EXPIRED, ip.told().last().state)
        all = true
        assertEquals(State.RUNNING, send(o = offer("t-3")).fileState.state)
        ip.pulls()
        val list = ask(ip) { filesRequest = FilesRequest.newBuilder().setEnd(FileState.newBuilder().setTransferId("t-3").setState(State.CANCELLED)).build() }.fileList
        assertEquals(State.CANCELLED, list.statesList.single { it.transferId == "t-3" }.state)
        incoming.accept(peer, "t-3")
        assertEquals("final", State.CANCELLED, incoming.list().single { it.id == "t-3" }.state)
        assertTrue(ip.pulls().isEmpty())
        time.advance(2 * FileRules.REMEMBER_MS)
        assertTrue(incoming.list().isEmpty())
        // Our user changes his mind in the middle.
        send(o = offer("t-4"))
        incoming.cancel(peer, "t-4")
        assertEquals(State.CANCELLED, ip.told().last().state)
        assertEquals(Code.NOT_FOUND, ask(ip) { filesRequest = FilesRequest.newBuilder().setEnd(FileState.newBuilder().setTransferId("x").setState(State.CANCELLED)).build() }.error.code)
        assertEquals(Code.INVALID_ARGUMENT, ask(ip) { filesRequest = FilesRequest.newBuilder().setEnd(FileState.newBuilder().setTransferId("t-4").setState(State.RUNNING)).build() }.error.code)
    }

    @Test
    fun `it goes on after a lost session and after a new process`() {
        all = true
        send()
        val first = ip.pulls()
        answer(ip, first[0])
        desk.onClosed(ip)
        active(null)
        answer(ip, first[1]) // late: of a session that is gone
        assertEquals(65_536L, one().moved)
        start()
        assertEquals(State.RUNNING, one().state)
        assertEquals(65_536L, one().moved)
        val second = FakeSession(TransportKind.TCP, ip.peerStaticKey)
        active(second)
        assertTrue("not before it is offered there", second.pulls().isEmpty())
        assertEquals(65_536L, send(second).fileState.received)
        assertEquals(65_536L, second.sent.first { it.hasFilePull() }.filePull.offset)
        serve(second)
        assertArrayEquals(content, published.single().first)
    }

    @Test
    fun `what was whole when the process died is checked by the next`() {
        all = true
        send()
        val bytes = content
        publishFails = false
        val part = dir.listFiles()!!.singleOrNull { it.name.endsWith(".part") }
        assertEquals("nothing received, no file", null, part)
        File(dir, "${peer.take(8)}-t-1.part").writeBytes(bytes)
        start()
        time.advance(1)
        assertEquals(State.DONE, one().state)
        assertArrayEquals(bytes, published.single().first)
    }

    @Test
    fun `only the hash of the offer counts`() {
        all = true
        send()
        serve(ip, Random(2).nextBytes(content.size))
        assertTrue(published.isEmpty())
        assertEquals(State.FAILED to Failure.DAMAGED, one().run { state to failure })
        assertEquals(Failure.DAMAGED, ip.told().last().failure)
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".part") })
    }

    @Test
    fun `answers that break the rules end it`() {
        val wrongs = listOf<(FileChunk.Builder) -> Unit>({ it.offset = 1 }, { it.total = 5 }, { it.data = ByteString.copyFrom(ByteArray(65_537)) }, { it.data = ByteString.EMPTY })
        all = true
        for ((n, wrong) in wrongs.withIndex()) {
            send(o = offer("w-$n"))
            val pull = ip.pulls().first()
            val chunk = FileChunk.newBuilder().setOffset(0).setTotal(content.size.toLong()).setData(ByteString.copyFrom(content, 0, 65_536)).also(wrong)
            desk.onResponse(ip, Envelope.newBuilder().setRequestId(1).setInReplyTo(pull.requestId).setFileChunk(chunk).build())
            assertEquals("$n", Failure.DAMAGED, incoming.list().single { it.id == "w-$n" }.failure)
            ip.pulls()
            desk.onClosed(ip) // the second answer never comes
            active(ip)
        }
        send(o = offer("gone"))
        error(ip, ip.pulls().first(), Code.NOT_FOUND)
        assertEquals(Failure.SOURCE_GONE, incoming.list().single { it.id == "gone" }.failure)
    }

    @Test
    fun `fewer bytes than asked are taken, and what was asked behind them again`() {
        all = true
        send()
        val first = ip.pulls()
        answer(ip, first[0], shorter = 1_000)
        assertEquals("the window is full", 64_536L, one().moved)
        answer(ip, first[1])
        assertEquals("its bytes do not fit there", 64_536L, one().moved)
        val next = ip.pulls()
        assertEquals(64_536L, next.first().filePull.offset)
        next.forEach { answer(ip, it) }
        serve(ip)
        assertArrayEquals(content, published.single().first)
    }

    @Test
    fun `answers in the wrong order do not spoil the file`() {
        all = true
        send()
        val first = ip.pulls()
        answer(ip, first[1])
        assertEquals(0L, one().moved)
        answer(ip, first[0])
        assertEquals(65_536L, one().moved)
        serve(ip)
        assertArrayEquals(content, published.single().first)
    }

    @Test
    fun `an answer that never comes is asked for again`() {
        all = true
        send()
        ip.pulls()
        time.advance(FileRules.REPLY_MS + 1)
        assertEquals(0L, ip.pulls().first().filePull.offset)
        val due = ip.sent
        assertTrue(due.none { it.hasFilePull() })
    }

    @Test
    fun `Bluetooth has small pieces, one at a time, and no large files`() {
        all = true
        active(ble)
        send(ble)
        val pulls = ble.pulls()
        assertEquals(4_096, pulls.single().filePull.length)
        serve(ble.also { answer(it, pulls.single()) })
        assertEquals(1, published.size)
        val large = ByteArray(FileRules.MAX_GATT_FILE.toInt() + 1) { it.toByte() }
        send(ble, offer("large", large))
        assertTrue(ble.pulls().isEmpty())
        assertEquals(State.WAITING_FOR_WIFI, ble.told().last().state)
        active(ip)
        assertTrue("not offered there", ip.pulls().isEmpty())
        send(ip, offer("large", large))
        assertEquals(State.RUNNING, incoming.list().single { it.id == "large" }.state)
        serve(ip, large)
        assertArrayEquals(large, published.last().first)
    }

    @Test
    fun `a call comes first`() {
        all = true
        desk.onCalls(true)
        active(ble)
        send(ble)
        assertTrue("nothing over Bluetooth", ble.pulls().isEmpty())
        active(ip)
        send(ip)
        val one = ip.pulls().single()
        assertEquals(16_384, one.filePull.length)
        answer(ip, one)
        assertTrue(ip.pulls().isEmpty())
        time.advance(FileRules.CALL_GAP_MS)
        assertEquals(16_384L, ip.pulls().single().filePull.offset)
        desk.onCalls(false)
        assertEquals("and then as before", 65_536, ip.pulls().single().filePull.length)
        // Pulling from us.
        desk.onCalls(true)
        outgoing.add(peer, "a.txt", "text/plain", ByteArray(100_000).inputStream())
        assertEquals(Code.BUSY, pull(ble, "out-1").error.code)
        assertEquals(16_384, pull(ip, "out-1").fileChunk.data.size())
    }

    @Test
    fun `files stay on Wi-Fi while the iPhone has its messages on Bluetooth`() {
        all = true
        send()
        val first = ip.pulls()
        active(ble)
        answer(ip, first[0])
        assertTrue("it goes on there", ip.pulls().isNotEmpty() && ble.pulls().isEmpty())
        ip.isOpen = false
        desk.onClosed(ip)
        assertTrue("not offered there", ble.pulls().isEmpty())
        send(ble)
        assertEquals(65_536L, ble.pulls().single().filePull.offset)
    }

    @Test
    fun `BUSY means later`() {
        all = true
        send()
        val first = ip.pulls()
        error(ip, first[0], Code.BUSY)
        error(ip, first[1], Code.BUSY)
        assertTrue(ip.pulls().isEmpty())
        time.advance(FileRules.BUSY_MS)
        assertEquals(0L, ip.pulls().first().filePull.offset)
        assertEquals(State.RUNNING, one().state)
    }

    @Test
    fun `one file after the other`() {
        all = true
        send()
        send(o = offer("t-2"))
        assertTrue(ip.pulls().all { it.filePull.transferId == "t-1" })
        incoming.cancel(peer, "t-1")
        desk.onClosed(ip)
        active(ip)
        send(o = offer("t-2"))
        assertTrue(ip.pulls().let { p -> p.isNotEmpty() && p.all { it.filePull.transferId == "t-2" } })
    }

    @Test
    fun limits() {
        assertEquals(Failure.TOO_LARGE, send(o = offer("a", size = FileRules.MAX_FILE + 1)).fileState.failure)
        free = 2 * content.size + FileRules.SPARE_BYTES - 1
        assertEquals(Failure.NO_SPACE, send(o = offer("b")).fileState.failure)
        free = 1L shl 40
        repeat(FileRules.MAX_WAITING) { assertEquals(State.ASKING, send(o = offer("c$it")).fileState.state) }
        assertEquals(Failure.TOO_MANY, send(o = offer("d")).fileState.failure)
        for (bad in listOf(offer("bad id"), offer(""), offer("e", size = 0), offer("f", name = " "), offer("g").toBuilder().setSha256(ByteString.copyFrom(ByteArray(31))).build())) {
            assertEquals(Code.INVALID_ARGUMENT, send(o = bad).error.code)
        }
        assertEquals("another file under a known id", Code.INVALID_ARGUMENT, send(o = offer("c1", ByteArray(5))).error.code)
        val other = FakeSession()
        assertEquals("ids are each iPhone's own", State.ASKING, send(other, offer("c1", ByteArray(5))).fileState.state)
    }

    @Test
    fun `a disk that fails`() {
        all = true
        publishFails = true
        send()
        serve(ip)
        assertEquals(Failure.STORAGE, one().failure)
    }

    @Test
    fun `progress is told once a second and only where files are known`() {
        all = true
        val big = ByteArray(4_000_000) { it.toByte() }
        send(o = offer("p", big))
        serve(ip, big, rounds = 10)
        assertTrue(ip.told().size <= 1)
        val before = ip.told().size
        time.advance(1_000)
        assertEquals(before + 1, ip.told().size)
        val silent = FakeSession(TransportKind.TCP, ip.peerStaticKey)
        active(silent)
        incoming.cancel(peer, "p")
        assertTrue("this one never asked", silent.sent.isEmpty())
    }

    @Test
    fun `names cannot lead anywhere`() {
        assertEquals("passwd", FileRules.safeName("../../etc/passwd"))
        assertEquals("a.txt", FileRules.safeName("C:\\x\\a.txt"))
        assertEquals("hidden", FileRules.safeName("...hidden"))
        assertEquals("a_b_c", FileRules.safeName("a\u0000b:c"))
        assertEquals("a_exe.jpg", FileRules.safeName("a\u202Eexe.jpg"))
        assertEquals("file", FileRules.safeName("///"))
        assertEquals("file", FileRules.safeName(" . "))
        val long = FileRules.safeName("x".repeat(500) + ".jpeg")
        assertTrue(long.length == 120 && long.endsWith(".jpeg"))
        assertEquals("عکس.jpg", FileRules.safeName("عکس.jpg"))
        assertEquals("application/octet-stream", FileRules.safeType("text/html; x=\n"))
    }

    // --- To the iPhone ---

    private fun pull(s: FakeSession, id: String, offset: Long = 0, length: Int = if (s.kind == TransportKind.GATT) 4_096 else 65_536): Envelope =
        ask(s) { filePull = FilePull.newBuilder().setTransferId(id).setOffset(offset).setLength(length).build() }

    @Test
    fun `offered only where files are known, pulled, and deleted when the iPhone has it`() {
        assertEquals(OutgoingFiles.Added.OK, outgoing.add(peer, "/x/Photo.jpg", "image/jpeg", content.inputStream()))
        assertTrue("it never asked", ip.sent.isEmpty())
        val list = ask(ip) { filesRequest = FilesRequest.getDefaultInstance() }.fileList
        with(list.offersList.single()) {
            assertEquals(listOf("out-1", "Photo.jpg", "image/jpeg", content.size.toLong()), listOf(transferId, name, contentType, size))
            assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(content), sha256.toByteArray())
        }
        outgoing.add(peer, "b", "", byteArrayOf(1).inputStream())
        assertEquals("out-2", ip.sent.last().fileOffer.transferId)
        var got = ByteString.EMPTY
        while (got.size() < content.size) {
            val chunk = pull(ip, "out-1", got.size().toLong()).fileChunk
            assertEquals(content.size.toLong(), chunk.total)
            got = got.concat(chunk.data)
        }
        assertArrayEquals(content, got.toByteArray())
        assertEquals(State.RUNNING, outgoing.list().first().state)
        ask(ip) { filesRequest = FilesRequest.newBuilder().setEnd(FileState.newBuilder().setTransferId("out-1").setState(State.DONE)).build() }
        assertEquals(State.DONE, outgoing.list().first().state)
        assertEquals(Code.NOT_FOUND, pull(ip, "out-1").error.code)
        assertFalse(File(dir, "out-1.send").exists())
        assertTrue(ask(ip) { filesRequest = FilesRequest.getDefaultInstance() }.fileList.offersList.single().transferId == "out-2")
    }

    @Test
    fun `nobody else can pull it`() {
        outgoing.add(peer, "a", "", content.inputStream())
        val other = FakeSession()
        assertEquals(Code.NOT_FOUND, pull(other, "out-1").error.code)
        assertTrue(ask(other) { filesRequest = FilesRequest.getDefaultInstance() }.fileList.offersList.isEmpty())
        desk.onRequest(other.request(9) { filesRequest = FilesRequest.newBuilder().setEnd(FileState.newBuilder().setTransferId("out-1").setState(State.CANCELLED)).build() })
        assertEquals(State.ASKING, outgoing.list().single().state)
    }

    @Test
    fun `pulls that break the rules`() {
        outgoing.add(peer, "a", "", content.inputStream())
        assertEquals(Code.INVALID_ARGUMENT, pull(ip, "out-1", length = 65_537).error.code)
        assertEquals(Code.INVALID_ARGUMENT, pull(ble, "out-1", length = 4_097).error.code)
        assertEquals(Code.INVALID_ARGUMENT, pull(ip, "out-1", length = 0).error.code)
        assertEquals(Code.INVALID_ARGUMENT, pull(ip, "out-1", offset = content.size.toLong()).error.code)
        assertEquals(Code.INVALID_ARGUMENT, pull(ip, "out-1", offset = -1).error.code)
        assertEquals(Code.INVALID_ARGUMENT, ask(ip) { filePull = FilePull.newBuilder().setLength(5).build() }.error.code)
        assertEquals(Code.INVALID_ARGUMENT, ask(ip) { filePull = FilePull.newBuilder().setTransferId("out-1").setMmsPartId(3).setLength(5).build() }.error.code)
        assertEquals(Code.INVALID_ARGUMENT, ask(ip) { filePull = FilePull.newBuilder().setTransferId("out-1").setThumbnail(true).build() }.error.code)
        assertEquals("no such source here", Code.NOT_FOUND, ask(ip) { filePull = FilePull.newBuilder().setMmsPartId(3).setLength(5).build() }.error.code)
        assertEquals(1, pull(ip, "out-1", offset = content.size - 1L).fileChunk.data.size())
    }

    @Test
    fun `too large for Bluetooth`() {
        outgoing.add(peer, "a", "", ByteArray(FileRules.MAX_GATT_FILE.toInt() + 1).inputStream())
        assertEquals(Code.BUSY, pull(ble, "out-1").error.code)
        assertNotNull(pull(ip, "out-1").fileChunk)
    }

    @Test
    fun `sources of others are pulled the same way`() {
        parts = object : PullSource {
            override val gattLimit = 300L * 1024
            override fun open(peer: String, pull: FilePull): Blob? = when {
                pull.mmsPartId != 7L -> null
                pull.thumbnail -> Blob(3) { byteArrayOf(1, 2, 3) }
                else -> Blob(400L * 1024) { ByteArray(pull.length) }
            }
        }
        start()
        active(ip)
        fun part(s: FakeSession, id: Long, thumbnail: Boolean = false, length: Int = 100) =
            ask(s) { filePull = FilePull.newBuilder().setMmsPartId(id).setLength(length).setThumbnail(thumbnail).build() }
        assertEquals(100, part(ip, 7).fileChunk.data.size())
        assertEquals(Code.BUSY, part(ble, 7).error.code)
        assertEquals("whole, over anything", 3, part(ble, 7, thumbnail = true, length = 0).fileChunk.data.size())
        assertEquals(Code.NOT_FOUND, part(ip, 8).error.code)
    }

    @Test
    fun `our copies end with a day, the pairing, our user and a new process`() {
        ask(ip) { filesRequest = FilesRequest.getDefaultInstance() }
        outgoing.add(peer, "a", "", content.inputStream())
        start()
        active(ip)
        assertEquals("the copy is still there", 1, outgoing.list().size)
        ask(ip) { filesRequest = FilesRequest.getDefaultInstance() }
        outgoing.cancel(peer, "out-1")
        assertEquals(State.CANCELLED, ip.told().last().state)
        assertFalse(File(dir, "out-1.send").exists())
        outgoing.add(peer, "b", "", content.inputStream())
        time.advance(FileRules.IDLE_MS)
        assertEquals(State.EXPIRED, ip.told().last().state)
        outgoing.add(peer, "c", "", content.inputStream())
        send()
        desk.onUnpaired(ip.peerStaticKey)
        assertTrue(outgoing.list().isEmpty() && incoming.list().isEmpty())
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".send") || it.name.endsWith(".part") })
        File(dir, "stray.send").writeBytes(byteArrayOf(1))
        File(dir, "stray.part").writeBytes(byteArrayOf(1))
        start()
        assertTrue(dir.listFiles()!!.none { it.name.startsWith("stray") })
    }

    @Test
    fun `what cannot be shared`() {
        assertEquals(OutgoingFiles.Added.UNREADABLE, outgoing.add(peer, "a", "", ByteArray(0).inputStream()))
        val broken = object : java.io.InputStream() {
            override fun read(): Int = throw IOException("gone")
        }
        assertEquals(OutgoingFiles.Added.UNREADABLE, outgoing.add(peer, "a", "", broken))
        repeat(FileRules.MAX_WAITING) { outgoing.add(peer, "a", "", byteArrayOf(1).inputStream()) }
        assertEquals(OutgoingFiles.Added.TOO_MANY, outgoing.add(peer, "a", "", byteArrayOf(1).inputStream()))
        assertEquals(FileRules.MAX_WAITING, dir.listFiles()!!.count { it.name.endsWith(".send") })
    }
}
