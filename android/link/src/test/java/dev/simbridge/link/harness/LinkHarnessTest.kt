package dev.simbridge.link.harness

import dev.simbridge.link.AudioRemote
import dev.simbridge.link.Remote
import dev.simbridge.link.audio.AudioMessage
import dev.simbridge.link.eventually
import dev.simbridge.link.sendSms
import dev.simbridge.protocol.crypto.HandshakeMode
import dev.simbridge.protocol.crypto.SoftwareKeyAgreement
import dev.simbridge.protocol.link.MdnsTag
import dev.simbridge.protocol.link.PairUrl
import com.google.protobuf.ByteString
import dev.simbridge.protocol.v1.AnswerCall
import dev.simbridge.protocol.v1.BlockRequest
import dev.simbridge.protocol.v1.BlockRule
import dev.simbridge.protocol.v1.BlockState
import dev.simbridge.protocol.v1.CallLogEntry
import dev.simbridge.protocol.v1.CallLogSyncRequest
import dev.simbridge.protocol.v1.CallState
import dev.simbridge.protocol.v1.CheckupItem
import dev.simbridge.protocol.v1.CheckupRequest
import dev.simbridge.protocol.v1.ContactsSyncRequest
import dev.simbridge.protocol.v1.EndCall
import dev.simbridge.protocol.v1.Error
import dev.simbridge.protocol.v1.FileChunk
import dev.simbridge.protocol.v1.FileOffer
import dev.simbridge.protocol.v1.FilePull
import dev.simbridge.protocol.v1.FileState
import dev.simbridge.protocol.v1.FilesRequest
import dev.simbridge.protocol.v1.MirrorRequest
import dev.simbridge.protocol.v1.MirrorState
import dev.simbridge.protocol.v1.MmsSyncRequest
import dev.simbridge.protocol.v1.MoveCall
import dev.simbridge.protocol.v1.PhoneNumber
import dev.simbridge.protocol.v1.PlaceCall
import dev.simbridge.protocol.v1.RejectCall
import dev.simbridge.protocol.v1.RingDevice
import dev.simbridge.protocol.v1.RingState
import dev.simbridge.protocol.v1.SaveContact
import dev.simbridge.protocol.v1.ScheduleSms
import dev.simbridge.protocol.v1.ScheduledSms
import dev.simbridge.protocol.v1.SharingRequest
import dev.simbridge.protocol.v1.SharingState
import dev.simbridge.protocol.v1.SmsHistoryRequest
import dev.simbridge.protocol.v1.SmsStatus
import dev.simbridge.protocol.v1.UssdRequest
import dev.simbridge.protocol.v1.UssdState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList

/** The harness itself, with the Kotlin Initiator in the place of the Swift one. */
class LinkHarnessTest {
    private val lines = CopyOnWriteArrayList<String>()
    private val harness = LinkHarness(echo = true, autoPair = true) { lines += it }
    private val key = SoftwareKeyAgreement.generate()

    @After
    fun tearDown() = harness.close()

    private fun urls() = lines.filter { it.startsWith("PAIR_URL ") }.map { checkNotNull(PairUrl.parse(it.removePrefix("PAIR_URL "))) }

    private fun pair(): Remote {
        eventually { urls().isNotEmpty() }
        val url = urls().last()
        return Remote(harness.port, key, url.responderStatic).connect(HandshakeMode.PAIR, url.pairingSecret)
    }

    @Test
    fun `pairs from the printed URL and offers another one`() {
        pair().use { it.receiveUntil { e -> e.hasDeviceStatus() } }
        eventually { urls().size == 2 }
        val (a, b) = urls()
        assertTrue(a.responderStatic.contentEquals(b.responderStatic) && a.deviceId.contentEquals(b.deviceId))
        assertFalse(a.pairingSecret.contentEquals(b.pairingSecret))
        val txt = lines.first { it.startsWith("TXT ") }.removePrefix("TXT ").split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
        assertTrue(MdnsTag.matches(a.deviceId, txt))
        assertTrue("PORT ${harness.port}" in lines)
    }

    @Test
    fun `messages in both directions, also after a restart, and no text in the output`() {
        pair().use { r ->
            assertEquals(2, r.receiveUntil { it.hasSimList() }.simList.simsCount)
            harness.command("sms salam")
            val pushed = r.receiveUntil { it.hasSmsReceived() }
            assertEquals("salam", pushed.smsReceived.message.body)
            r.ack(pushed)
            assertTrue(r.reply(r.send { sendSms = sendSms(body = "hello there") }).hasAck())
            val states = List(3) { r.receiveUntil { it.hasSmsStatus() }.smsStatus.state }
            assertEquals(listOf(SmsStatus.State.QUEUED, SmsStatus.State.SENT, SmsStatus.State.DELIVERED), states)
            assertEquals("hello there", r.receiveUntil { it.hasSmsReceived() }.smsReceived.message.body)
            r.reply(r.send { sendSms = sendSms(id = "c-2", body = "x ${LinkHarness.FAIL}") })
            assertEquals(1, r.receiveUntil { it.hasSmsStatus() && it.smsStatus.state == SmsStatus.State.FAILED }.smsStatus.errorCode)
        }
        harness.command("restart")
        eventually { lines.count { it.startsWith("PORT ") } == 2 }
        Remote(harness.port, key, urls().first().responderStatic).connect().use { r ->
            assertEquals("not acknowledged before", "hello there", r.receiveUntil { it.hasSmsReceived() }.smsReceived.message.body)
            val page = r.reply(r.send { smsHistoryRequest = SmsHistoryRequest.newBuilder().setLimit(10).build() }).smsHistoryPage
            assertEquals(10, page.messagesCount)
            assertTrue(page.hasMore)
        }
        assertFalse(lines.any { "salam" in it || "hello there" in it || "+1555" in it })
    }

    @Test
    fun `call log and contacts are unsupported unless asked for`() {
        pair().use { r ->
            for (e in listOf(
                r.reply(r.send { callLogSyncRequest = CallLogSyncRequest.getDefaultInstance() }),
                r.reply(r.send { contactsSyncRequest = ContactsSyncRequest.getDefaultInstance() }),
                r.reply(r.send { saveContact = SaveContact.getDefaultInstance() }),
                r.reply(r.send { sharingRequest = SharingRequest.newBuilder().setAction(SharingRequest.Action.GET).build() }),
                r.reply(r.send { ringDevice = RingDevice.newBuilder().setAction(RingDevice.Action.START).build() }),
                r.reply(r.send { ussdRequest = UssdRequest.newBuilder().setAction(UssdRequest.Action.RUN).setClientId("u").setCode("*140#").build() }),
                r.reply(r.send { checkupRequest = CheckupRequest.getDefaultInstance() }),
                r.reply(r.send { mmsSyncRequest = MmsSyncRequest.getDefaultInstance() }),
                r.reply(r.send { filesRequest = FilesRequest.getDefaultInstance() }),
                r.reply(r.send { fileOffer = FileOffer.getDefaultInstance() }),
                r.reply(r.send { filePull = FilePull.getDefaultInstance() }),
                r.reply(r.send { scheduleSms = ScheduleSms.getDefaultInstance() }),
                r.reply(r.send { blockRequest = BlockRequest.getDefaultInstance() }),
                r.reply(r.send { mirrorRequest = MirrorRequest.getDefaultInstance() }),
            )) assertEquals(Error.Code.UNSUPPORTED, e.error.code)
        }
    }

    private fun syncing(test: (LinkHarness, PairUrl, CopyOnWriteArrayList<String>) -> Unit) {
        val lines = CopyOnWriteArrayList<String>()
        LinkHarness(sync = true, contactsPushMs = 300) { lines += it }.use { harness ->
            eventually { lines.any { it.startsWith("PAIR_URL ") } }
            test(harness, checkNotNull(PairUrl.parse(lines.first { it.startsWith("PAIR_URL ") }.removePrefix("PAIR_URL "))), lines)
        }
        assertFalse(lines.any { "Saved" in it || "+1777" in it || "harness-pass" in it || "Harness hotspot" in it })
    }

    @Test
    fun `picture messages, their thumbnails and originals`() = syncing { harness, url, lines ->
        Remote(harness.port, key, url.responderStatic).connect(HandshakeMode.PAIR, url.pairingSecret).use { r ->
            assertEquals(0, r.reply(r.send { mmsSyncRequest = MmsSyncRequest.getDefaultInstance() }).mmsPage.messagesCount)
            harness.command("mms 2")
            val pushed = r.receiveUntil { it.hasMmsPage() && it.inReplyTo == 0L }
            r.ack(pushed)
            val part = pushed.mmsPage.messagesList.single().partsList.also { assertEquals(2, it.size) }.first()
            fun pull(offset: Long, thumbnail: Boolean = false) =
                r.reply(r.send { filePull = FilePull.newBuilder().setMmsPartId(part.id).setOffset(offset).setLength(65_536).setThumbnail(thumbnail).build() }).fileChunk
            assertEquals(2_000, pull(0, thumbnail = true).data.size())
            assertEquals(part.size, pull(0).data.size().toLong() + pull(65_536).data.size())
            harness.command("mms group")
            assertTrue(r.receiveUntil { it.hasMmsPage() && it.inReplyTo == 0L }.mmsPage.messagesList.single().group)
            harness.command("mms denied")
            eventually { "MMS rows=denied" in lines }
            assertEquals(Error.Code.PERMISSION_DENIED, r.reply(r.send { mmsSyncRequest = MmsSyncRequest.getDefaultInstance() }).error.code)
        }
    }

    @Test
    fun `files in both directions, over a lost connection`() = syncing { harness, url, lines ->
        val bytes = ByteArray(700_000) { (it * 13 + it / 250).toByte() }
        val offer = FileOffer.newBuilder().setTransferId("f-1").setName("Saved photo.jpg").setSize(bytes.size.toLong())
            .setSha256(ByteString.copyFrom(MessageDigest.getInstance("SHA-256").digest(bytes))).build()
        fun serve(r: Remote, most: Int) {
            repeat(most) {
                val e = r.receiveUntil { it.hasFilePull() || (it.hasFileState() && it.fileState.state == FileState.State.DONE) }
                if (!e.hasFilePull()) return
                val p = e.filePull
                val data = ByteString.copyFrom(bytes, p.offset.toInt(), minOf(p.length, bytes.size - p.offset.toInt()))
                r.send { inReplyTo = e.requestId; fileChunk = FileChunk.newBuilder().setOffset(p.offset).setTotal(bytes.size.toLong()).setData(data).build() }
            }
        }
        Remote(harness.port, key, url.responderStatic).connect(HandshakeMode.PAIR, url.pairingSecret).use { r ->
            assertEquals(FileState.State.ASKING, r.reply(r.send { fileOffer = offer }).fileState.state)
            harness.command("file accept")
            serve(r, 4)
            r.receiveUntil { it.hasFilePull() }
        }
        Remote(harness.port, key, url.responderStatic).connect().use { r ->
            assertTrue(r.reply(r.send { fileOffer = offer }).fileState.received > 0)
            serve(r, 100)
            eventually { "FILE stored bytes=700000" in lines }
            // And back.
            r.reply(r.send { filesRequest = FilesRequest.getDefaultInstance() })
            harness.command("file send 300000 Saved.bin")
            val back = r.receiveUntil { it.hasFileOffer() }.fileOffer
            var got = ByteString.EMPTY
            while (got.size() < back.size) {
                got = got.concat(r.reply(r.send { filePull = FilePull.newBuilder().setTransferId(back.transferId).setOffset(got.size().toLong()).setLength(65_536).build() }).fileChunk.data)
            }
            assertTrue(MessageDigest.getInstance("SHA-256").digest(got.toByteArray()).contentEquals(back.sha256.toByteArray()))
            val end = FileState.newBuilder().setTransferId(back.transferId).setState(FileState.State.DONE)
            assertTrue(r.reply(r.send { filesRequest = FilesRequest.newBuilder().setEnd(end).build() }).fileList.offersList.isEmpty())
        }
    }

    @Test
    fun `scheduled, rejected with a text, blocked, mirrored`() = syncing { harness, url, lines ->
        Remote(harness.port, key, url.responderStatic).connect(HandshakeMode.PAIR, url.pairingSecret).use { r ->
            val wish = ScheduleSms.newBuilder().setSms(sendSms(id = "later", body = "Saved text")).setSendAtMs(System.currentTimeMillis() + 3_600_000).build()
            assertEquals(ScheduledSms.State.WAITING, r.reply(r.send { scheduleSms = wish }).scheduledList.messagesList.single().state)
            harness.command("scheduled skip 3600")
            assertEquals(ScheduledSms.State.HANDED_OVER, r.receiveUntil { it.hasScheduledList() }.scheduledList.messagesList.single().state)

            harness.command("ring 2 +15550100555")
            val call = r.receiveUntil { it.hasCallState() }.callState
            assertTrue(r.reply(r.send { rejectCall = RejectCall.newBuilder().setCallId(call.callId).setMessage("Saved no").setClientMessageId("no-1").build() }).hasAck())
            assertEquals(SmsStatus.State.QUEUED, r.receiveUntil { it.hasSmsStatus() && it.smsStatus.clientMessageId == "no-1" }.smsStatus.state)
            eventually { lines.any { it.startsWith("SEND subscription=2") } }
            r.receiveUntil { it.hasCallState() && it.callState.state == CallState.State.ENDED }

            val rule = BlockRule.newBuilder().setKind(BlockRule.Kind.NUMBER).setValue("+15550100777").setCalls(true)
            assertEquals(1L, r.reply(r.send { blockRequest = BlockRequest.newBuilder().setAction(BlockRequest.Action.SET).addRules(rule).build() }).blockState.revision)
            harness.command("block active")
            assertEquals(BlockState.Screening.ACTIVE, r.receiveUntil { it.hasBlockState() }.blockState.screening)
            harness.command("ring 1 +15550100777")
            harness.command("hangup")
            eventually { lines.count { it.startsWith("LOGGED") } >= 2 }
            harness.command("ring 1 +15550100778")
            assertEquals("the other one was never told", "+15550100778", r.receiveUntil { it.hasCallState() }.callState.address)

            assertEquals(MirrorState.State.OFF, r.reply(r.send { mirrorRequest = MirrorRequest.getDefaultInstance() }).mirrorState.state)
            listOf("mirror on", "mirror allowed", "mirror app chat").forEach(harness::command)
            harness.command("mirror post chat Saved hello")
            val posted = r.receiveUntil { it.hasMirrorChange() && it.mirrorChange.postedCount > 0 }.mirrorChange.postedList.single()
            assertEquals("Saved hello", posted.text)
            assertEquals(4, r.reply(r.send { filePull = FilePull.newBuilder().setAppId(posted.appId).build() }).fileChunk.data.size())
            harness.command("mirror code chat")
            assertTrue(r.receiveUntil { it.hasMirrorChange() && it.mirrorChange.postedCount > 0 }.mirrorChange.postedList.single().hidden)
        }
        assertFalse(lines.any { it.startsWith("ERROR") })
    }

    private fun Remote.saved(id: String) = reply(
        send {
            saveContact = SaveContact.newBuilder().setClientId(id).setDisplayName("Saved Name").addNumbers(PhoneNumber.newBuilder().setNumber("+17770001")).build()
        },
    )

    @Test
    fun `a contact is saved once, also when its answer was lost`() = syncing { harness, url, lines ->
        Remote(harness.port, key, url.responderStatic).connect(HandshakeMode.PAIR, url.pairingSecret).use { r ->
            harness.command("contact save denied")
            assertEquals(Error.Code.PERMISSION_DENIED, r.saved("w-1").error.code)
            r.reply(r.send { contactsSyncRequest = ContactsSyncRequest.getDefaultInstance() })
            harness.command("contact save lost")
            eventually { lines.count { it.startsWith("CONTACTS ") } == 2 }
            r.send { saveContact = SaveContact.newBuilder().setClientId("w-2").setDisplayName("Saved Name").addNumbers(PhoneNumber.newBuilder().setNumber("+17770001")).build() }
            while (r.receiveRaw() != null) Unit
        }
        Remote(harness.port, key, url.responderStatic).connect().use { r ->
            assertEquals("key-6", r.saved("w-2").contactSaved.lookupKey)
            assertEquals("key-6", r.saved("w-2").contactSaved.lookupKey)
            harness.command("contact")
            eventually { lines.any { it.startsWith("CONTACTS count=6 ") } }
            assertEquals("key-7", r.saved("w-3").contactSaved.lookupKey)
            // And they arrive like any other change.
            val keys = HashSet<String>()
            while (!keys.containsAll(listOf("key-6", "key-7"))) keys += r.receiveUntil { it.hasContactsPage() && it.inReplyTo == 0L }.contactsPage.contactsList.map { it.lookupKey }
        }
    }

    @Test
    fun `internet sharing on, off, failed, and told without being asked`() = syncing { harness, url, _ ->
        Remote(harness.port, key, url.responderStatic).connect(HandshakeMode.PAIR, url.pairingSecret).use { r ->
            fun ask(action: SharingRequest.Action) = r.reply(r.send { sharingRequest = SharingRequest.newBuilder().setAction(action).build() }).sharingState
            fun told(state: SharingState.State) = r.receiveUntil { it.hasSharingState() && it.inReplyTo == 0L && it.sharingState.state == state }.sharingState
            assertEquals(SharingState.State.OFF, ask(SharingRequest.Action.GET).state)
            assertEquals(SharingState.State.STARTING, ask(SharingRequest.Action.ON).state)
            assertEquals("harness-pass", told(SharingState.State.ON).passphrase)
            harness.command("sharing clients 2")
            assertEquals(2, told(SharingState.State.ON).clients)
            assertEquals(SharingState.State.STOPPING, ask(SharingRequest.Action.OFF).state)
            told(SharingState.State.OFF)
            harness.command("sharing next carrier")
            ask(SharingRequest.Action.ON)
            assertEquals(SharingState.Failure.CARRIER, told(SharingState.State.FAILED).failure)
            harness.command("sharing server off")
            told(SharingState.State.NEEDS_SERVER)
            assertEquals(SharingState.State.NEEDS_SERVER, ask(SharingRequest.Action.ON).state)
        }
    }

    @Test
    fun `ringing the phone, a service code, the check-up, and a call that goes on on the phone`() = syncing { harness, url, lines ->
        Remote(harness.port, key, url.responderStatic).connect(HandshakeMode.PAIR, url.pairingSecret).use { r ->
            fun ring(action: RingDevice.Action) = r.reply(r.send { ringDevice = RingDevice.newBuilder().setAction(action).build() }).ringState
            fun ussd(id: String, code: String, changes: Boolean = false) =
                r.reply(r.send { ussdRequest = UssdRequest.newBuilder().setAction(UssdRequest.Action.RUN).setClientId(id).setCode(code).setChangesService(changes).build() })
            fun answered(id: String) = r.receiveUntil { it.hasUssdState() && it.inReplyTo == 0L && it.ussdState.clientId == id }.ussdState

            assertTrue(ring(RingDevice.Action.START).ringing)
            harness.command("find key")
            assertEquals(RingState.Ended.ON_PHONE, r.receiveUntil { it.hasRingState() && it.inReplyTo == 0L }.ringState.ended)
            harness.command("find fails on")
            assertEquals(RingState.Ended.FAILED, ring(RingDevice.Action.START).ended)

            assertEquals(UssdState.State.RUNNING, ussd("u-1", "*140#").ussdState.state)
            assertEquals("Harness balance: 12 345", answered("u-1").text)
            assertEquals(UssdState.Failure.CHANGES_SERVICE, ussd("u-2", "##002#").ussdState.failure)
            harness.command("ussd next refused")
            ussd("u-2", "##002#", changes = true)
            assertEquals(UssdState.Failure.REFUSED, answered("u-2").failure)
            assertEquals(Error.Code.INVALID_ARGUMENT, ussd("u-3", "*112#", changes = true).error.code)

            val report = r.reply(r.send { checkupRequest = CheckupRequest.getDefaultInstance() }).checkupReport
            assertTrue(report.itemsList.all { it.severity == CheckupItem.Severity.OK })
            harness.command("checkup battery warning may_sleep")
            assertEquals(
                CheckupItem.Reason.MAY_SLEEP,
                r.receiveUntil { it.hasCheckupReport() && it.inReplyTo == 0L }.checkupReport.itemsList.single { it.check == CheckupItem.Check.BATTERY }.reason,
            )

            harness.command("ring")
            val call = r.receiveUntil { it.hasCallState() }.callState
            r.reply(r.send { answerCall = AnswerCall.newBuilder().setCallId(call.callId).build() })
            r.receiveUntil { it.hasCallState() && it.callState.state == CallState.State.ACTIVE }
            assertTrue(r.reply(r.send { moveCall = MoveCall.newBuilder().setCallId(call.callId).setTarget(MoveCall.Target.PHONE).build() }).hasAck())
            harness.command("end")
            assertFalse(r.receiveUntil { it.hasCallState() && it.callState.state == CallState.State.ENDED }.callState.incoming.not())
        }
        assertFalse(lines.any { "*140" in it || "balance" in it || "##002" in it })
    }

    @Test
    fun `call log and contacts, pulled and pushed, and no name or number in the output`() {
        val lines = CopyOnWriteArrayList<String>()
        LinkHarness(sync = true, contactsPushMs = 300) { lines += it }.use { harness ->
            eventually { lines.any { it.startsWith("PAIR_URL ") } }
            val url = checkNotNull(PairUrl.parse(lines.first { it.startsWith("PAIR_URL ") }.removePrefix("PAIR_URL ")))
            fun Remote.pulled(token: String = "") = reply(send { contactsSyncRequest = ContactsSyncRequest.newBuilder().setSinceToken(token).build() }).contactsPage
            fun Remote.pushed() = receiveUntil { it.hasContactsPage() && it.inReplyTo == 0L }
            fun Remote.logged() = receiveUntil { it.hasCallLogPage() && it.inReplyTo == 0L }.also { ack(it) }.callLogPage.entriesList.single()
            Remote(harness.port, key, url.responderStatic).connect(HandshakeMode.PAIR, url.pairingSecret).use { r ->
                val log = r.reply(r.send { callLogSyncRequest = CallLogSyncRequest.newBuilder().setLimit(5).build() }).callLogPage
                assertEquals(5, log.entriesCount)
                assertTrue(log.hasMore)
                val first = r.pulled()
                assertEquals(5, first.contactsCount)
                assertFalse(first.hasMore)

                harness.command("contact add +15550177 نام تازه")
                val added = r.pushed()
                assertEquals("نام تازه", added.contactsPage.contactsList.single().displayName)
                r.ack(added)
                harness.command("contact merge 1 6")
                val merged = r.pushed()
                assertEquals(listOf(true, true, false), merged.contactsPage.contactsList.map { it.deleted })
                harness.command("contact remove 2")
                assertEquals("key-2", r.pushed().contactsPage.contactsList.single().also { assertTrue(it.deleted) }.lookupKey)
                assertEquals(0, r.pulled(merged.contactsPage.nextToken).contactsList.count { !it.deleted })

                harness.command("log missed 2 withheld")
                assertEquals(Triple(CallLogEntry.Type.MISSED, "", 2), r.logged().let { Triple(it.type, it.address, it.subscriptionId) })
                harness.command("ring 2 +15550188") // the calls of the harness are logged too
                r.receiveUntil { it.hasCallState() }
                harness.command("hangup")
                assertEquals(Triple(CallLogEntry.Type.MISSED, "+15550188", 2), r.logged().let { Triple(it.type, it.address, it.subscriptionId) })

                harness.command("log denied")
                harness.command("contact denied")
                eventually { lines.any { it.startsWith("CONTACTS") && it.endsWith("denied") } }
                for (e in listOf(
                    r.reply(r.send { callLogSyncRequest = CallLogSyncRequest.getDefaultInstance() }),
                    r.reply(r.send { contactsSyncRequest = ContactsSyncRequest.getDefaultInstance() }),
                )) assertEquals(Error.Code.PERMISSION_DENIED, e.error.code)
                harness.command("log allowed")
                harness.command("contact allowed")
                harness.command("contact many 100")
                eventually { lines.any { "count=104" in it } }
                assertEquals(60, r.receiveUntil { it.hasContactsPage() && it.inReplyTo == 0L }.contactsPage.contactsCount)
            }
            assertFalse(lines.any { it.startsWith("ERROR") })
            for (word in listOf("1555", "1666", "نام", "Harness One", "Zoë")) assertFalse(word, lines.any { word in it })
        }
    }

    @Test
    fun `commands change the state, drop and unpair`() {
        pair().use { r ->
            r.receiveUntil { it.hasDeviceStatus() }
            harness.command("audio on")
            assertTrue(r.receiveUntil { it.hasDeviceStatus() }.deviceStatus.callAudioReady)
            harness.command("battery 7")
            assertEquals(7, r.receiveUntil { it.hasDeviceStatus() }.deviceStatus.batteryPercent)
            harness.command("drop")
            while (r.receiveRaw() != null) Unit
        }
        Remote(harness.port, key, urls().first().responderStatic).connect().use { r ->
            r.receiveUntil { it.hasDeviceStatus() }
            harness.command("unpair")
            while (r.receiveRaw() != null) Unit
        }
        harness.command("status")
        eventually { "STATUS sessions=0 paired=0" in lines }
        assertFalse(lines.any { it.startsWith("ERROR") })
        assertFalse(harness.command("quit"))
    }

    private fun Remote.call() = receiveUntil { it.hasCallState() }.callState

    @Test
    fun `calls in both directions, a second call and a hangup far away`() {
        pair().use { r ->
            val first = r.receive()
            assertTrue(first.hasCallSnapshot() && first.callSnapshot.callsCount == 0)

            harness.command("ring 2 +15550177")
            val ringing = r.call()
            assertEquals(CallState.State.RINGING, ringing.state)
            assertEquals("+15550177" to 2, ringing.address to ringing.subscriptionId)
            assertTrue(r.reply(r.send { answerCall = AnswerCall.newBuilder().setCallId(ringing.callId).build() }).hasAck())
            // The claim (several.md, sequence 2) came before the Ack; then Android's answer.
            assertEquals(Triple(CallState.State.ACTIVE, 3L, CallState.Owner.OWNER_YOU), r.call().let { Triple(it.state, it.sequence, it.owner) })

            harness.command("ring 2 withheld")
            val second = r.call()
            assertEquals("", second.address)
            val busy = r.reply(r.send { answerCall = AnswerCall.newBuilder().setCallId(second.callId).build() })
            assertEquals(Error.Code.BUSY, busy.error.code)
            assertTrue(r.reply(r.send { rejectCall = RejectCall.newBuilder().setCallId(second.callId).build() }).hasAck())
            assertEquals(second.callId to CallState.EndReason.REJECTED, r.call().let { it.callId to it.endReason })
            harness.command("hangup")
            assertEquals(ringing.callId to CallState.EndReason.REMOTE, r.call().let { it.callId to it.endReason })

            val place = PlaceCall.newBuilder().setAddress("+15550188").setSubscriptionId(2).setClientCallId("uuid").build()
            assertTrue(r.reply(r.send { placeCall = place }).hasAck())
            val placed = List(2) { r.call() }
            assertEquals(listOf(CallState.State.DIALING, CallState.State.ACTIVE), placed.map { it.state })
            assertTrue(placed.all { it.clientCallId == "uuid" && !it.incoming })
            assertTrue(r.reply(r.send { endCall = EndCall.newBuilder().setCallId(placed[0].callId).build() }).hasAck())
            assertEquals(CallState.EndReason.LOCAL, r.call().endReason)

            assertEquals(Error.Code.INVALID_ARGUMENT, r.reply(r.send { placeCall = place.toBuilder().setAddress("112").setClientCallId("b").build() }).error.code)
            harness.command("calls denied")
            assertEquals(Error.Code.PERMISSION_DENIED, r.reply(r.send { placeCall = place.toBuilder().setClientCallId("c").build() }).error.code)
        }
        assertFalse(lines.any { "+1555" in it || "1555" in it })
        assertFalse(lines.any { it.startsWith("ERROR") })
    }

    @Test
    fun `a call that goes on while nobody is connected is in the next snapshot`() {
        pair().use { r ->
            r.receiveUntil { it.hasDeviceStatus() }
            harness.command("calls public")
            harness.command("ring")
            r.call()
            harness.command("drop")
            while (r.receiveRaw() != null) Unit
        }
        harness.command("answer")
        Remote(harness.port, key, urls().first().responderStatic).connect().use { r ->
            val call = r.receive().callSnapshot.callsList.single()
            assertEquals(CallState.State.ACTIVE to 2L, call.state to call.sequence)
            harness.command("end")
            assertEquals(call.callId to 3L, r.call().let { it.callId to it.sequence })
        }
    }

    private fun sound(): Map<String, Int> {
        val before = lines.count { it.startsWith("SOUND ") }
        harness.command("sound")
        eventually { lines.count { it.startsWith("SOUND ") } > before }
        return lines.last { it.startsWith("SOUND ") }.removePrefix("SOUND ").split(' ').associate { it.substringBefore('=') to it.substringAfter('=').toInt() }
    }

    @Test
    fun `call audio both ways, with the call's end as its end`() {
        pair().use { r ->
            r.receiveUntil { it.hasDeviceStatus() }
            harness.command("audio on")
            harness.command("sound pieces 3")
            harness.command("ring")
            val call = r.call()
            r.reply(r.send { answerCall = AnswerCall.newBuilder().setCallId(call.callId).build() })
            AudioRemote(harness.port, key, urls().first().responderStatic).use { a ->
                a.send(AudioMessage.start(0, call.callId)) // possibly before ACTIVE
                assertTrue(a.receive()!!.contentEquals(AudioMessage.start(0, call.callId)))
                val speaker = Thread {
                    val began = System.nanoTime()
                    for (i in 0L until 150) {
                        a.send(AudioMessage.media(i, FakeSound.tone(i)))
                        Thread.sleep(maxOf(0L, (i + 1) * 20 - (System.nanoTime() - began) / 1_000_000))
                    }
                }.apply { start() }
                val media = List(120) { AudioMessage.parse(a.receive()!!) as AudioMessage.Media }
                assertTrue(media.zipWithNext().all { (x, y) -> y.index > x.index })
                assertTrue(media.all { it.frame.size == 640 })
                assertTrue("the tone comes back", media.count { m -> m.frame.any { it != 0.toByte() } } > 80)
                val s = sound()
                assertTrue("$s", s.getValue("level") in -25..-11 && s.getValue("played") > 80)
                speaker.join()
                harness.command("sound fail") // the server behind it dies and comes back
                harness.command("sound tone")
                var after = 0
                while (after < 50) if (((AudioMessage.parse(a.receive()!!) as AudioMessage.Media).frame[3] != 0.toByte())) after++
                harness.command("hangup")
                var last: ByteArray? = null
                while (true) last = a.receive() ?: break
                assertTrue(last!!.contentEquals(AudioMessage.stop()))
            }
        }
        assertTrue("EVENT audio STARTED" in lines && "EVENT audio STOPPED" in lines)
        assertFalse(lines.any { it.startsWith("ERROR") })
    }

    @Test
    fun `audio is refused when it is not ready or the call is over, and plain frames come back`() {
        pair().use { r ->
            r.receiveUntil { it.hasDeviceStatus() }
            fun audio() = AudioRemote(harness.port, key, urls().first().responderStatic)
            audio().use { a ->
                a.send(byteArrayOf(0, 1, 2))
                assertTrue(a.receive()!!.contentEquals(byteArrayOf(0, 1, 2)))
            }
            harness.command("ring")
            val call = r.call()
            harness.command("answer")
            r.call()
            audio().use { it.send(AudioMessage.start(0, call.callId)); assertEquals(null, it.receive()) }
            harness.command("audio on")
            r.receiveUntil { it.hasDeviceStatus() }
            audio().use { it.send(AudioMessage.start(0, "other")); assertEquals(null, it.receive()) }
            audio().use { it.send(AudioMessage.start(1, call.callId)); assertEquals(null, it.receive()) }
            harness.command("end")
            r.call()
            audio().use { it.send(AudioMessage.start(0, call.callId)); assertEquals(null, it.receive()) }
        }
    }

    /** An iPhone that stops reading: old audio is dropped, not collected, and then it goes on with new audio. */
    @Test
    fun `a stuck network does not become delay`() {
        pair().use { r ->
            r.receiveUntil { it.hasDeviceStatus() }
            harness.command("audio on")
            harness.command("sound tone")
            harness.command("ring")
            val call = r.call()
            harness.command("answer")
            harness.command("sound fast")
            AudioRemote(harness.port, key, urls().first().responderStatic).use { a ->
                a.send(AudioMessage.start(0, call.callId))
                a.receive()
                Thread.sleep(3_000) // 30 s of audio
                val began = System.nanoTime()
                var last = -1L
                var biggest = 0L
                while (System.nanoTime() - began < 1_000_000_000) {
                    val m = AudioMessage.parse(a.receive()!!) as AudioMessage.Media
                    if (last >= 0) biggest = maxOf(biggest, m.index - last)
                    last = m.index
                }
                val sent = sound().getValue("out")
                assertTrue("gap $biggest of $sent", biggest > 50)
                assertTrue("behind: $last of $sent", sent - last < 60)
            }
        }
    }
}
