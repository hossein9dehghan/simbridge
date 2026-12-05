package dev.simbridge.remote.sync

import com.google.protobuf.ByteString
import dev.simbridge.protocol.link.TransportKind
import dev.simbridge.protocol.v1.BluetoothSharing
import dev.simbridge.protocol.v1.ControlItem
import dev.simbridge.protocol.v1.ControlState
import dev.simbridge.protocol.v1.Envelope
import dev.simbridge.protocol.v1.Error as ProtoError
import dev.simbridge.protocol.v1.FileChunk
import dev.simbridge.protocol.v1.FileList
import dev.simbridge.protocol.v1.FileOffer
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.protocol.v1.FileState
import dev.simbridge.protocol.v1.MirrorChange
import dev.simbridge.protocol.v1.MirrorState
import dev.simbridge.protocol.v1.MirroredNotification
import dev.simbridge.protocol.v1.RingState
import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.UssdState
import dev.simbridge.remote.PhoneLink
import dev.simbridge.remote.link.Incoming
import dev.simbridge.remote.link.LinkFailure
import dev.simbridge.remote.link.RemoteState
import dev.simbridge.remote.memoryDb
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

/** Controls, sharing, ringing, codes, mirrored notifications and files against a phone that answers what a test says, in virtual time. */
@OptIn(ExperimentalCoroutinesApi::class)
class FeaturesTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class FakeLink : PhoneLink {
        override val state = MutableStateFlow(RemoteState(RemoteState.Phase.CONNECTED, "p", activeSession = 1, activeKind = TransportKind.GATT))
        val asked = ArrayList<Envelope>()
        val sessions = ArrayList<Long?>()

        /** Null: UNSUPPORTED. May throw a [LinkFailure]. */
        var answer: suspend (Envelope) -> Envelope.Builder? = { null }

        override suspend fun request(envelope: Envelope.Builder, timeoutMs: Long): Envelope {
            val e = envelope.build()
            asked += e
            sessions += null
            return (answer(e) ?: throw LinkFailure(LinkFailure.Kind.REMOTE, ProtoError.Code.UNSUPPORTED)).build()
        }

        override suspend fun requestOn(session: Long, envelope: Envelope.Builder, timeoutMs: Long): Envelope {
            val e = envelope.build()
            asked += e
            sessions += session
            return (answer(e) ?: throw LinkFailure(LinkFailure.Kind.REMOTE, ProtoError.Code.UNSUPPORTED)).build()
        }

        fun count(kind: Envelope.PayloadCase) = asked.count { it.payloadCase == kind }
    }

    private class World(val test: TestScope) {
        val link = FakeLink()
        val scope = CoroutineScope(StandardTestDispatcher(test.testScheduler) + SupervisorJob())

        fun go(body: suspend () -> Unit) {
            scope.async { body() }
            test.runCurrent()
        }
    }

    private fun world(body: suspend TestScope.(World) -> Unit) = runTest {
        val w = World(this)
        try {
            body(w)
        } finally {
            w.scope.cancel()
        }
    }

    // ------------------------------------------------------------ controls

    private fun item(control: ControlItem.Control, value: Int, working: Boolean = false, undo: Int = 0, failed: ControlItem.Reason = ControlItem.Reason.REASON_UNSPECIFIED) =
        ControlItem.newBuilder().setControl(control).setKnown(true).setValue(value).setWorking(working).setUndoInS(undo).setFailed(failed).build()

    private fun controls(vararg items: ControlItem, allowed: Boolean = true, refused: ControlItem.Reason = ControlItem.Reason.REASON_UNSPECIFIED) =
        Envelope.newBuilder().setControlState(ControlState.newBuilder().setAllowed(allowed).addAllItems(items.toList()).setRefused(refused))

    @Test
    fun aControlShowsTheWishUntilThePhoneSaysWhatBecameOfIt() = world { w ->
        val c = PhoneControls(w.scope, w.link)
        var airplane = 0
        var working = false
        w.link.answer = { e ->
            if (e.controlRequest.action == dev.simbridge.protocol.v1.ControlRequest.Action.SET) working = true
            controls(item(ControlItem.Control.AIRPLANE_MODE, airplane, working))
        }
        c.connected()
        runCurrent()
        assertEquals(PhoneControls.Access.ALLOWED, c.state.value.access)
        assertFalse(c.state.value.isOn(PhoneControls.Control.AIRPLANE_MODE))
        w.go { c.set(PhoneControls.Control.AIRPLANE_MODE, 1) }
        // Begun: what was asked for is shown, although the phone still reads 0.
        assertTrue(c.state.value.isOn(PhoneControls.Control.AIRPLANE_MODE))
        assertTrue(c.state.value.isBusy(PhoneControls.Control.AIRPLANE_MODE))
        airplane = 1
        working = false
        c.receive(controls(item(ControlItem.Control.AIRPLANE_MODE, 1, undo = 60)).build().controlState, 1)
        assertFalse(c.state.value.isBusy(PhoneControls.Control.AIRPLANE_MODE))
        assertTrue(c.state.value.isOn(PhoneControls.Control.AIRPLANE_MODE))
        assertEquals(60, c.state.value.undoInS)
        assertNull(c.state.value.problems[PhoneControls.Control.AIRPLANE_MODE])
    }

    @Test
    fun theProofIsAQuestionEverySixSecondsWhileThePhoneWouldTakeItBack() = world { w ->
        val c = PhoneControls(w.scope, w.link)
        var undo = 60
        w.link.answer = { controls(item(ControlItem.Control.AIRPLANE_MODE, 1, undo = undo)) }
        c.connected()
        runCurrent()
        assertEquals(1, w.link.count(Envelope.PayloadCase.CONTROL_REQUEST))
        advanceTimeBy(6_001)
        assertEquals(2, w.link.count(Envelope.PayloadCase.CONTROL_REQUEST))
        undo = 0
        advanceTimeBy(6_001)
        assertEquals(3, w.link.count(Envelope.PayloadCase.CONTROL_REQUEST))
        advanceTimeBy(60_000)
        // Proven: nothing more to ask.
        assertEquals(3, w.link.count(Envelope.PayloadCase.CONTROL_REQUEST))
        assertTrue(w.link.asked.all { it.controlRequest.action == dev.simbridge.protocol.v1.ControlRequest.Action.GET })
    }

    @Test
    fun aRefusedWishSaysWhyAndAnUndoneOneToo() = world { w ->
        val c = PhoneControls(w.scope, w.link)
        w.link.answer = { controls(item(ControlItem.Control.WIFI, 1), refused = ControlItem.Reason.NEEDS_BLUETOOTH) }
        w.go { c.set(PhoneControls.Control.WIFI, 0) }
        assertEquals(PhoneControls.Reason.NEEDS_BLUETOOTH, c.state.value.problems[PhoneControls.Control.WIFI]?.reason)
        assertTrue(c.state.value.isOn(PhoneControls.Control.WIFI))
        c.receive(controls(item(ControlItem.Control.AIRPLANE_MODE, 0, failed = ControlItem.Reason.UNDONE)).build().controlState, 1)
        assertEquals(PhoneControls.Reason.UNDONE, c.state.value.problems[PhoneControls.Control.AIRPLANE_MODE]?.reason)
        // Not allowed there: no items, and no error.
        w.link.answer = { controls(allowed = false) }
        w.go { c.ask() }
        assertEquals(PhoneControls.Access.SWITCHED_OFF, c.state.value.access)
        assertFalse(c.state.value.has(PhoneControls.Control.WIFI))
    }

    @Test
    fun noWordForFortySecondsShowsWhatWasReadAgain() = world { w ->
        val c = PhoneControls(w.scope, w.link)
        w.link.answer = { controls(item(ControlItem.Control.MOBILE_DATA, 0, working = true)) }
        w.go { c.set(PhoneControls.Control.MOBILE_DATA, 1) }
        assertTrue(c.state.value.isOn(PhoneControls.Control.MOBILE_DATA))
        advanceTimeBy(40_001)
        assertFalse(c.state.value.isOn(PhoneControls.Control.MOBILE_DATA))
        assertEquals(RequestProblem.NO_ANSWER, c.state.value.problems[PhoneControls.Control.MOBILE_DATA]?.request)
    }

    @Test
    fun anOldPhoneHidesTheControls() = world { w ->
        val c = PhoneControls(w.scope, w.link)
        w.go { c.ask() }
        assertTrue(c.state.value.needsUpdate)
    }

    // ------------------------------------------------------------ ringing and codes

    @Test
    fun theRingerSaysHowItEnded() = world { w ->
        val r = PhoneRinger(w.scope, w.link) { 1_000_000 }
        w.link.answer = { Envelope.newBuilder().setRingState(RingState.newBuilder().setRinging(true).setEndsInS(60)) }
        w.go { r.start() }
        assertTrue(r.state.value.ringing)
        assertEquals(1_060_000L, r.state.value.endsAtMs)
        r.receive(RingState.newBuilder().setEnded(RingState.Ended.ON_PHONE).build(), 1)
        assertFalse(r.state.value.ringing)
        assertEquals(PhoneRinger.Ended.ON_PHONE, r.state.value.ended)
        w.link.answer = { throw LinkFailure(LinkFailure.Kind.REMOTE, ProtoError.Code.BUSY) }
        w.go { r.start() }
        assertEquals(RequestProblem.BUSY, r.state.value.problem)
        assertFalse(r.state.value.asking)
    }

    @Test
    fun serviceCodesAreJudgedAsOnTheIphone() {
        assertEquals(ServiceCode.Kind.Ask, ServiceCode.kind("*140#"))
        assertEquals(ServiceCode.Kind.Ask, ServiceCode.kind("*#21#"))
        assertEquals(ServiceCode.Kind.Ask, ServiceCode.kind("*140*1#"))
        assertEquals(ServiceCode.Kind.Ask, ServiceCode.kind("*۱۴۰#"))
        assertEquals(ServiceCode.Kind.Changes(ServiceCode.Change.FORWARDING), ServiceCode.kind("**21*0912#"))
        assertEquals(ServiceCode.Kind.Changes(ServiceCode.Change.BARRING), ServiceCode.kind("*33*0000#"))
        assertEquals(ServiceCode.Kind.Changes(ServiceCode.Change.WAITING), ServiceCode.kind("*43#"))
        assertEquals(ServiceCode.Kind.Changes(ServiceCode.Change.CALLER_ID), ServiceCode.kind("#31#"))
        for (refused in listOf("*#06#", "**04*1234*5678*5678#", "**042*1*2*2#", "*2767*3855#", "*112#", "#911#")) assertEquals(refused, ServiceCode.Kind.Refused, ServiceCode.kind(refused))
        for (none in listOf("140", "*14#0#", "#", "*1#2#", "*" + "1".repeat(100) + "#")) assertNull(none, ServiceCode.kind(none))
    }

    @Test
    fun aCodeRunsOnceAndALostAnswerIsAskedAbout() = world { w ->
        val runner = ServiceCodeRunner(w.scope, w.link)
        w.link.answer = { e -> Envelope.newBuilder().setUssdState(UssdState.newBuilder().setClientId(e.ussdRequest.clientId).setState(UssdState.State.RUNNING)) }
        w.go { runner.start("*140#", 3, false) }
        val run = runner.run.value!!
        assertEquals(ServiceCodeRunner.Phase.Running, run.phase)
        assertEquals("*140#", w.link.asked.single().ussdRequest.code)
        assertEquals(3, w.link.asked.single().ussdRequest.subscriptionId)
        // A second start while it runs does nothing.
        w.go { runner.start("*141#", 3, false) }
        assertEquals(1, w.link.count(Envelope.PayloadCase.USSD_REQUEST))
        runner.connected()
        runCurrent()
        assertEquals(dev.simbridge.protocol.v1.UssdRequest.Action.GET, w.link.asked.last().ussdRequest.action)
        assertEquals(run.id, w.link.asked.last().ussdRequest.clientId)
        runner.receive(UssdState.newBuilder().setClientId(run.id).setState(UssdState.State.ANSWERED).setText("Balance").build())
        assertEquals(ServiceCodeRunner.Phase.Answered("Balance"), runner.run.value!!.phase)
        // Not again from a later state of the same id.
        runner.receive(UssdState.newBuilder().setClientId(run.id).setState(UssdState.State.FAILED).build())
        assertEquals(ServiceCodeRunner.Phase.Answered("Balance"), runner.run.value!!.phase)
        runner.dismiss()
        assertNull(runner.run.value)
    }

    @Test
    fun aCodeWithoutAnyWordEndsUnknown() = world { w ->
        val runner = ServiceCodeRunner(w.scope, w.link)
        w.link.answer = { e ->
            if (e.ussdRequest.action == dev.simbridge.protocol.v1.UssdRequest.Action.RUN) throw LinkFailure(LinkFailure.Kind.TIMED_OUT)
            throw LinkFailure(LinkFailure.Kind.REMOTE, ProtoError.Code.NOT_FOUND)
        }
        w.go { runner.start("*140#", 0, false) }
        assertEquals(ServiceCodeRunner.Phase.Sending, runner.run.value!!.phase)
        advanceTimeBy(75_001)
        assertEquals(ServiceCodeRunner.Phase.Unknown, runner.run.value!!.phase)
        assertEquals(1, w.link.asked.count { it.ussdRequest.action == dev.simbridge.protocol.v1.UssdRequest.Action.RUN })
    }

    // ------------------------------------------------------------ sharing

    private fun sharing(state: SharingState.State, bluetooth: BluetoothSharing? = null) =
        Envelope.newBuilder().setSharingState(SharingState.newBuilder().setState(state).setSsid("Net").setPassphrase("secret").also { if (bluetooth != null) it.bluetooth = bluetooth })

    @Test
    fun aHotspotThatDoesNotGoOffSaysSo() = world { w ->
        val s = InternetSharing(w.scope, w.link)
        w.link.answer = { sharing(SharingState.State.ON) }
        w.go { s.set(false) }
        assertEquals(InternetSharing.Phase.ON, s.state.value.hotspot?.phase)
        assertEquals("secret", s.state.value.hotspot?.password)
        advanceTimeBy(15_001)
        assertEquals(InternetSharing.Problem.STILL_ON, s.state.value.problem)
        s.receive(sharing(SharingState.State.OFF).build().sharingState, 1)
        assertNull(s.state.value.problem)
    }

    @Test
    fun startingIsAskedAboutAfterThirtyFiveSeconds() = world { w ->
        val s = InternetSharing(w.scope, w.link)
        w.link.answer = { sharing(SharingState.State.STARTING) }
        w.go { s.set(true) }
        assertEquals(1, w.link.count(Envelope.PayloadCase.SHARING_REQUEST))
        advanceTimeBy(35_001)
        assertEquals(2, w.link.count(Envelope.PayloadCase.SHARING_REQUEST))
        assertEquals(dev.simbridge.protocol.v1.SharingRequest.Action.GET, w.link.asked.last().sharingRequest.action)
        w.link.answer = { throw LinkFailure(LinkFailure.Kind.REMOTE, ProtoError.Code.BUSY) }
        w.go { s.set(true) }
        assertEquals(InternetSharing.Problem.TOO_OFTEN, s.state.value.problem)
    }

    @Test
    fun bluetoothSharingIsProvenFromHere() = world { w ->
        val s = InternetSharing(w.scope, w.link)
        var undo = 60
        w.link.answer = { sharing(SharingState.State.OFF, BluetoothSharing.newBuilder().setState(SharingState.State.ON).setUndoInS(undo).setName("Pixel").build()) }
        s.opened()
        runCurrent()
        assertEquals("Pixel", s.state.value.hotspot?.bluetooth?.name)
        w.go { s.setBluetooth(true) }
        val before = w.link.count(Envelope.PayloadCase.SHARING_REQUEST)
        undo = 0
        advanceTimeBy(6_001)
        assertEquals(before + 1, w.link.count(Envelope.PayloadCase.SHARING_REQUEST))
        advanceTimeBy(30_000)
        assertEquals(before + 1, w.link.count(Envelope.PayloadCase.SHARING_REQUEST))
        assertEquals("WIFI:T:WPA;S:a\\;b;P:p\\:w;;", WifiCode.text("a;b", "p:w", open = false))
        assertEquals("http://192.168.43.1:8080/proxy.pac", InternetSharing.Vpn.address("http://192.168.43.1:8080/proxy.pac"))
        assertNull(InternetSharing.Vpn.address("http://evil.example/proxy.pac"))
    }

    // ------------------------------------------------------------ mirrored notifications

    private fun note(key: String, app: String = "Bank", text: String = "Paid", hidden: Boolean = false, at: Long = 1) =
        MirroredNotification.newBuilder().setKey(key).setAppId("a-$app").setAppName(app).setTitle("T").setText(text).setHidden(hidden).setPostedMs(at).build()

    @Test
    fun mirroredNotificationsAreOffUntilSwitchedOnHere() = world { w ->
        val db = memoryDb()
        val m = MirroredNotifications(w.scope, w.link, db)
        val posted = ArrayList<String>()
        val removed = ArrayList<String>()
        m.onPosted = { posted += it.key }
        m.onRemoved = { removed += it }
        m.connected()
        runCurrent()
        assertEquals(0, w.link.count(Envelope.PayloadCase.MIRROR_REQUEST))
        m.receive(MirrorChange.newBuilder().addPosted(note("k1")).build(), 1)
        assertTrue(m.state.value.all.isEmpty())
        w.link.answer = { Envelope.newBuilder().setMirrorState(MirrorState.newBuilder().setState(MirrorState.State.ON).setApps(2).addNotifications(note("k0", at = 0))) }
        m.setEnabled(true)
        runCurrent()
        assertEquals(MirroredNotifications.PhoneState.ON, m.state.value.phone)
        assertEquals(listOf("k0"), m.state.value.items.map { it.key })
        m.receive(MirrorChange.newBuilder().addPosted(note("k1", at = 5)).addPosted(note("k2", "Chat", hidden = true, at = 6)).build(), 1)
        assertEquals(listOf("k2", "k1", "k0"), m.state.value.items.map { it.key })
        assertEquals("", m.state.value.items.first().text)
        assertEquals(listOf("k1", "k2"), posted)
        // The same text again is no news.
        m.receive(MirrorChange.newBuilder().addPosted(note("k1", at = 5)).build(), 1)
        assertEquals(2, posted.size)
        m.setChoice("Chat", MirroredNotifications.AppChoice.OFF)
        runCurrent()
        assertEquals(listOf("k1", "k0"), m.state.value.items.map { it.key })
        assertTrue("k2" in removed)
        // Kept, with the pairing.
        assertTrue(MirroredNotifications(w.scope, w.link, db).state.value.let { it.enabled && it.choice("Chat") == MirroredNotifications.AppChoice.OFF })
        m.setEnabled(false)
        runCurrent()
        assertTrue(w.link.asked.last().mirrorRequest.stop)
        assertTrue(m.state.value.all.isEmpty())
    }

    // ------------------------------------------------------------ files

    private fun sha(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data)

    private fun offer(id: String, data: ByteArray, name: String = "photo.jpg") =
        FileOffer.newBuilder().setTransferId(id).setName(name).setContentType("image/jpeg").setSize(data.size.toLong()).setSha256(ByteString.copyFrom(sha(data))).build()

    private class Shelf(val folder: File) : FileShelf {
        val stored = ArrayList<String>()
        override fun store(file: File, name: String, type: String): String {
            file.copyTo(File(folder, name), overwrite = true)
            stored += name
            return name
        }
    }

    private fun TestScope.files(w: World, shelf: FileShelf? = null): FileTransfers =
        FileTransfers(w.scope, w.link, memoryDb(), FileDisk(folder.newFolder()), now = { currentTime }, io = StandardTestDispatcher(testScheduler)).also { t -> shelf?.let { t.shelf = it } }

    @Test
    fun aFileFromTheSimPhoneIsAskedForInPiecesCheckedAndStored() = world { w ->
        val data = ByteArray(10_000) { (it * 7).toByte() }
        val shelf = Shelf(folder.newFolder())
        val t = files(w, shelf)
        val offered = ArrayList<String>()
        t.onOffered = { offered += it.id }
        w.link.answer = { e ->
            when {
                e.hasFilesRequest() && !e.filesRequest.hasEnd() -> Envelope.newBuilder().setFileList(FileList.newBuilder().addOffers(offer("f1", data)))
                e.hasFilePull() -> {
                    val p = e.filePull
                    val end = minOf(data.size, (p.offset + p.length).toInt())
                    Envelope.newBuilder().setFileChunk(FileChunk.newBuilder().setOffset(p.offset).setData(ByteString.copyFrom(data, p.offset.toInt(), end - p.offset.toInt())).setTotal(data.size.toLong()))
                }
                else -> Envelope.newBuilder().setFileList(FileList.getDefaultInstance())
            }
        }
        t.connected(1)
        runCurrent()
        assertEquals(listOf("f1"), offered)
        assertEquals(FileTransfer.State.ASKING, t.state.value.transfers.single().state)
        w.go { t.accept("f1") }
        runCurrent()
        val pulls = w.link.asked.filter { it.hasFilePull() }
        // Over Bluetooth: 4 KiB at a time.
        assertEquals(3, pulls.size)
        assertTrue(pulls.all { it.filePull.length <= 4096 })
        val done = t.state.value.transfers.single()
        assertEquals(FileTransfer.State.DONE, done.state)
        assertEquals("photo.jpg", done.savedName)
        assertTrue(data.contentEquals(File(shelf.folder, "photo.jpg").readBytes()))
        val end = w.link.asked.last { it.hasFilesRequest() && it.filesRequest.hasEnd() }.filesRequest.end
        assertEquals(FileState.State.DONE, end.state)
        assertFalse(t.state.value.transfers.single().needsTelling)
    }

    @Test
    fun aDamagedFileIsDeletedAndTold() = world { w ->
        val data = ByteArray(3_000) { it.toByte() }
        val t = files(w, Shelf(folder.newFolder()))
        w.link.answer = { e ->
            when {
                e.hasFilePull() -> Envelope.newBuilder().setFileChunk(FileChunk.newBuilder().setOffset(0).setData(ByteString.copyFrom(ByteArray(3_000))).setTotal(3_000))
                else -> Envelope.newBuilder().setFileList(FileList.getDefaultInstance())
            }
        }
        t.receive(offer("f2", data))
        w.go { t.accept("f2") }
        runCurrent()
        val f = t.state.value.transfers.single()
        assertEquals(FileTransfer.State.FAILED, f.state)
        assertEquals(FileTransfer.Failure.DAMAGED, f.failure)
        assertEquals(FileState.Failure.DAMAGED, w.link.asked.last().filesRequest.end.failure)
    }

    @Test
    fun aLargeFileWaitsForWifiAndGoesOnThere() = world { w ->
        val data = ByteArray((1 shl 20) + 1)
        val t = files(w, Shelf(folder.newFolder()))
        w.link.answer = { e ->
            when {
                e.hasFilePull() -> {
                    val p = e.filePull
                    val end = minOf(data.size, (p.offset + p.length).toInt())
                    Envelope.newBuilder().setFileChunk(FileChunk.newBuilder().setOffset(p.offset).setData(ByteString.copyFrom(data, p.offset.toInt(), end - p.offset.toInt())).setTotal(data.size.toLong()))
                }
                else -> Envelope.newBuilder().setFileList(FileList.newBuilder().addOffers(offer("big", data, "film.mp4")))
            }
        }
        t.receive(offer("big", data, "film.mp4"))
        w.go { t.accept("big") }
        assertEquals(FileTransfer.State.WAITING_FOR_WIFI, t.state.value.transfers.single().state)
        assertEquals(0, w.link.count(Envelope.PayloadCase.FILE_PULL))
        w.link.state.value = w.link.state.value.copy(wifiSession = 2)
        t.connected(1)
        runCurrent()
        assertEquals(FileTransfer.State.DONE, t.state.value.transfers.single().state)
        assertTrue(w.link.asked.filter { it.hasFilePull() }.all { it.filePull.length <= 65536 })
        assertEquals(2L, w.link.sessions[w.link.asked.indexOfFirst { it.hasFilePull() }])
    }

    @Test
    fun aFileFromHereIsOfferedAndAnsweredPieceByPiece() = world { w ->
        val data = ByteArray(5_000) { (it % 251).toByte() }
        val t = files(w)
        w.link.answer = { e -> if (e.hasFileOffer()) Envelope.newBuilder().setFileState(FileState.newBuilder().setTransferId(e.fileOffer.transferId).setState(FileState.State.ASKING)) else null }
        w.go { assertNull(t.add({ data.inputStream() }, "../x/My: photo.png", "image/png")) }
        runCurrent()
        val offer = w.link.asked.single { it.hasFileOffer() }.fileOffer
        assertEquals("My_ photo.png", offer.name)
        assertEquals(5_000L, offer.size)
        assertTrue(sha(data).contentEquals(offer.sha256.toByteArray()))
        assertEquals(FileTransfer.State.ASKING, t.state.value.transfers.single().state)
        val replies = ArrayList<Envelope>()
        val refused = ArrayList<ProtoError.Code>()
        fun pull(offset: Long, length: Int, kind: TransportKind = TransportKind.GATT) {
            val e = Envelope.newBuilder().setFilePull(FilePull.newBuilder().setTransferId(offer.transferId).setOffset(offset).setLength(length)).build()
            w.go { t.answer(e.filePull, Incoming(e, 1, kind, "p", null, { refused += it }, { replies += it.build() })) }
        }
        pull(0, 4096)
        pull(4096, 4096)
        assertEquals(2, replies.size)
        assertEquals(904, replies[1].fileChunk.data.size())
        assertTrue(data.contentEquals(replies[0].fileChunk.data.toByteArray() + replies[1].fileChunk.data.toByteArray()))
        assertEquals(FileTransfer.State.RUNNING, t.state.value.transfers.single().state)
        // Too much for Bluetooth, or after the end.
        pull(0, 8192)
        pull(5_000, 10)
        assertEquals(listOf(ProtoError.Code.INVALID_ARGUMENT, ProtoError.Code.INVALID_ARGUMENT), refused)
        t.receive(FileState.newBuilder().setTransferId(offer.transferId).setState(FileState.State.DONE).build())
        assertEquals(FileTransfer.State.DONE, t.state.value.transfers.single().state)
        pull(0, 10)
        assertEquals(ProtoError.Code.NOT_FOUND, refused.last())
    }

    @Test
    fun overBluetoothInACallNothingMoves() = world { w ->
        val data = ByteArray(100)
        val t = files(w)
        var call = true
        t.inCall = { call }
        w.link.answer = { e -> if (e.hasFileOffer()) Envelope.newBuilder().setFileState(FileState.newBuilder().setTransferId(e.fileOffer.transferId).setState(FileState.State.RUNNING)) else null }
        w.go { t.add({ data.inputStream() }, "a.txt", "") }
        runCurrent()
        val id = t.state.value.transfers.single().id
        val refused = ArrayList<ProtoError.Code>()
        val e = Envelope.newBuilder().setFilePull(FilePull.newBuilder().setTransferId(id).setLength(50)).build()
        w.go { t.answer(e.filePull, Incoming(e, 1, TransportKind.GATT, "p", null, { refused += it }, {})) }
        assertEquals(listOf(ProtoError.Code.BUSY), refused)
        call = false
        w.go { t.answer(e.filePull, Incoming(e, 1, TransportKind.GATT, "p", null, { refused += it }, {})) }
        assertEquals(1, refused.size)
    }

    @Test
    fun namesOfFilesAreMadeHarmless() {
        assertEquals("b.txt", FileRules.safeName("a/b.txt"))
        assertEquals("c.txt", FileRules.safeName("a\\c.txt"))
        assertEquals("hidden", FileRules.safeName("...hidden"))
        assertEquals("file", FileRules.safeName("   "))
        assertEquals("a_b_c.pdf", FileRules.safeName("a:b|c.pdf"))
        // A turn of direction is taken out, the half space of Persian stays.
        assertEquals("abcfdp.exe", FileRules.safeName("abc‮fdp.exe"))
        assertEquals("می‌خواهم.txt", FileRules.safeName("می‌خواهم.txt"))
        val long = FileRules.safeName("x".repeat(200) + ".jpeg")
        assertEquals(120, long.length)
        assertTrue(long.endsWith(".jpeg"))
        assertTrue(FileRules.isValid("abc-_1"))
        assertFalse(FileRules.isValid("a b"))
    }
}
