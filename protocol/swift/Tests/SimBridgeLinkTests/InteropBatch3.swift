import CryptoKit
import Foundation
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// Files, MMS, scheduled texts, rejecting with a text, blocking and mirrored notifications, against the Kotlin desks (`--sync`).
@Suite("Interop batch 3", .serialized, .enabled(if: KotlinPhone.isEnabled), .timeLimit(.minutes(3)))
struct InteropBatch3Tests {
    private func start(_ options: [String] = []) async throws -> (KotlinPhone, App) {
        let phone = try await KotlinPhone(options: ["--sync"] + options)
        return (phone, try await App.paired(with: phone))
    }

    private func code(_ app: App, _ make: (inout SBEnvelope) -> Void) async -> SBError.Code? {
        do {
            _ = try await ask(app, make)
            return nil
        } catch LinkError.remote(let code) {
            return code
        } catch {
            return .UNRECOGNIZED(-1)
        }
    }

    private func ask(_ app: App, _ make: (inout SBEnvelope) -> Void) async throws -> SBEnvelope {
        var envelope = SBEnvelope()
        make(&envelope)
        return try await app.client.request(envelope)
    }

    // MARK: Files

    private func list(_ app: App) async throws -> SBFileList { try await ask(app) { $0.filesRequest = SBFilesRequest() }.fileList }

    private func offer(_ id: String, _ data: Data, sha: Data? = nil) -> (inout SBEnvelope) -> Void {
        {
            $0.fileOffer.transferID = id
            $0.fileOffer.name = "photo.jpg"
            $0.fileOffer.contentType = "image/jpeg"
            $0.fileOffer.size = UInt64(data.count)
            $0.fileOffer.sha256 = sha ?? Data(SHA256.hash(data: data))
        }
    }

    private func bytes(_ count: Int) -> Data { Data((0..<count).map { UInt8(truncatingIfNeeded: $0 &* 31 &+ $0 >> 8) }) }

    /// Answers every piece that the phone asks for, until cancelled.
    private func serve(_ app: App, _ data: Data) -> Task<Void, Never> {
        Task {
            var next = 0
            while !Task.isCancelled {
                let all = app.incoming
                while next < all.count {
                    if case .filePull(let pull) = all[next].envelope.payload {
                        var reply = SBEnvelope()
                        reply.fileChunk.offset = pull.offset
                        reply.fileChunk.data = data.subdata(in: Int(pull.offset)..<min(data.count, Int(pull.offset) + Int(pull.length)))
                        reply.fileChunk.total = UInt64(data.count)
                        await all[next].reply(reply)
                    }
                    next += 1
                }
                try? await Task.sleep(for: .milliseconds(2))
            }
        }
    }

    @Test func aFileToThePhone() async throws {
        let (phone, app) = try await start(), data = bytes(300_000)
        let serving = serve(app, data)
        defer { serving.cancel() }
        #expect(try await list(app).offers.isEmpty)
        #expect(try await ask(app, offer("one", data)).fileState.state == .asking)
        #expect(!app.envelopes.contains { if case .filePull = $0.payload { true } else { false } }, "nothing before a yes")
        phone.command("file accept")
        await soon("done") { app.fileStates.last { $0.transferID == "one" }?.state == .done }
        #expect(try await ask(app, offer("one", data)).fileState.state == .done, "known")
        // Refused there.
        #expect(try await ask(app, offer("two", data)).fileState.state == .asking)
        phone.command("file refuse")
        await soon("refused") { app.fileStates.last { $0.transferID == "two" }?.state == .refused }
        // Another hash than the bytes have.
        phone.command("file auto on")
        _ = await phone.status()
        _ = try await ask(app, offer("three", data, sha: Data(repeating: 7, count: 32)))
        await soon("damaged") { app.fileStates.last { $0.transferID == "three" }.map { $0.state == .failed && $0.failure == .damaged } == true }
        // Taken back here.
        phone.command("file auto off")
        _ = await phone.status()
        _ = try await ask(app, offer("four", data))
        let after = try await ask(app) {
            $0.filesRequest.end.transferID = "four"
            $0.filesRequest.end.state = .cancelled
        }.fileList
        #expect(after.states.first { $0.transferID == "four" }?.state == .cancelled)
        #expect(await code(app, offer("not good!", data)) == .invalidArgument)
    }

    @Test func aFileWeDoNotHave() async throws {
        let (phone, app) = try await start()
        phone.command("file auto on")
        _ = await phone.status()
        let refusing = Task {
            while !Task.isCancelled {
                for message in app.incoming where message.needsReply { await message.refuse(.notFound) }
                try? await Task.sleep(for: .milliseconds(20))
            }
        }
        defer { refusing.cancel() }
        _ = try await ask(app, offer("gone", bytes(100)))
        await soon("gone") { app.fileStates.last { $0.transferID == "gone" }.map { $0.state == .failed && $0.failure == .sourceGone } == true }
        #expect(await phone.status() == "STATUS sessions=1 paired=1")
    }

    @Test func aFileFromThePhone() async throws {
        let (phone, app) = try await start()
        _ = try await list(app)
        phone.command("file send 200000 Report.pdf")
        await soon("offered") { !app.fileOffers.isEmpty }
        let offer = app.fileOffers[0]
        #expect(offer.name == "Report.pdf" && offer.size == 200_000 && offer.sha256.count == 32)
        var data = Data()
        while data.count < 200_000 {
            let offset = data.count
            let chunk = try await ask(app) {
                $0.filePull.transferID = offer.transferID
                $0.filePull.offset = UInt64(offset)
                $0.filePull.length = 64 << 10
            }.fileChunk
            #expect(chunk.total == 200_000 && !chunk.data.isEmpty && chunk.offset == UInt64(offset))
            if chunk.data.isEmpty { break }
            data += chunk.data
        }
        #expect(Data(SHA256.hash(data: data)) == offer.sha256)
        let left = try await ask(app) {
            $0.filesRequest.end.transferID = offer.transferID
            $0.filesRequest.end.state = .done
        }.fileList
        #expect(left.offers.isEmpty && left.states.first { $0.transferID == offer.transferID }?.state == .done)
        #expect(await code(app) { $0.filePull.transferID = offer.transferID; $0.filePull.length = 10 } == .notFound)
        #expect(await code(app) { $0.filePull.transferID = offer.transferID; $0.filePull.length = 64 << 10 + 1 } == .invalidArgument)
        // Taken back there.
        phone.command("file send 1000")
        await soon("another") { app.fileOffers.count == 2 }
        phone.command("file cancel")
        await soon("taken back") { app.fileStates.last?.state == .cancelled }
    }

    @Test func requestsOnOneSessionOnly() async throws {
        let (phone, app) = try await start()
        let session = try #require(await app.client.state.activeSession)
        var envelope = SBEnvelope()
        envelope.filesRequest = SBFilesRequest()
        _ = try await app.client.request(envelope, on: session)
        await #expect(throws: LinkError.connectionLost) { _ = try await app.client.request(envelope, on: session + 1) }
        #expect(await phone.status() == "STATUS sessions=1 paired=1")
        let bytes = LinkBytes.shared.now
        #expect(bytes.network.sent > 0 && bytes.network.received > 0)
    }

    /// Ping.use: messages on Bluetooth, Wi-Fi open. Files stay on Wi-Fi in both directions; what the phone says about them comes on Bluetooth.
    @Test func filesStayOnWifi() async throws {
        let phone = try await KotlinPhone(options: ["--sync"])
        let app = App(radio: BridgeCentral(phone))
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.ble))
        app.browser.show([phone.service(port: phone.port)])
        await app.reaches(.connected(.tcp))
        let wifi = try #require(await app.client.state.wifiSession)
        #expect(await app.client.state.activeSession == wifi)
        func on(_ session: UInt64, _ make: (inout SBEnvelope) -> Void) async throws -> SBEnvelope {
            var envelope = SBEnvelope()
            make(&envelope)
            return try await app.client.request(envelope, onOpen: session)
        }
        _ = try await on(wifi) { $0.filesRequest = SBFilesRequest() }
        await app.client.prefer(.ble)
        await app.reaches(.connected(.ble))
        let bluetooth = try #require(await app.client.state.activeSession)
        #expect(await app.client.state.wifiSession == wifi && bluetooth != wifi)
        _ = try await on(bluetooth) { $0.filesRequest = SBFilesRequest() }
        try await Task.sleep(for: .milliseconds(300))
        // From the phone: offered on Bluetooth, 64 KiB at a time over Wi-Fi, although larger than Bluetooth takes.
        let size = 1_500_000
        phone.command("file send \(size) Film.mp4")
        await soon("offered") { !app.fileOffers.isEmpty }
        let offer = app.fileOffers[0]
        #expect(app.incoming.last { $0.envelope.payload == .fileOffer(offer) }?.session == bluetooth)
        var data = Data()
        while data.count < size {
            let offset = data.count
            let chunk = try await on(wifi) {
                $0.filePull.transferID = offer.transferID
                $0.filePull.offset = UInt64(offset)
                $0.filePull.length = 64 << 10
            }.fileChunk
            #expect(chunk.data.count == min(64 << 10, size - offset))
            if chunk.data.isEmpty { break }
            data += chunk.data
        }
        #expect(Data(SHA256.hash(data: data)) == offer.sha256)
        _ = try await on(wifi) { $0.filesRequest.end.transferID = offer.transferID; $0.filesRequest.end.state = .done }
        // Bluetooth would not have taken it.
        await #expect(throws: LinkError.remote(.invalidArgument)) {
            _ = try await on(bluetooth) { $0.filePull.transferID = offer.transferID; $0.filePull.length = 64 << 10 }
        }
        // To the phone: it pulls on the session where the file was offered.
        let mine = bytes(1_200_000), serving = serve(app, mine)
        defer { serving.cancel() }
        phone.command("file auto on")
        _ = await phone.status()
        _ = try await on(wifi, self.offer("film", mine))
        await soon("arrived") { app.fileStates.contains { $0.transferID == "film" && $0.state == .done } }
        let pulls = app.incoming.filter { if case .filePull = $0.envelope.payload { true } else { false } }
        #expect(!pulls.isEmpty && pulls.allSatisfy { $0.session == wifi && $0.transport == .tcp })
        #expect(await app.client.state.activeSession == bluetooth, "messages stayed")
        // Wi-Fi goes: nothing may be asked for on it any more.
        phone.command("cut wifi")
        await soon("gone") { await app.client.state.wifiSession == nil }
        await #expect(throws: LinkError.connectionLost) { _ = try await on(wifi) { $0.filesRequest = SBFilesRequest() } }
        _ = try await on(bluetooth) { $0.filesRequest = SBFilesRequest() }
    }

    // MARK: MMS

    private func mms(_ app: App, since: UInt64 = 0, before: UInt64 = 0, limit: UInt32 = 0) async throws -> SBMmsPage {
        try await ask(app) {
            $0.mmsSyncRequest.sinceDateMs = since
            $0.mmsSyncRequest.beforeDateMs = before
            $0.mmsSyncRequest.limit = limit
        }.mmsPage
    }

    @Test func pictureMessages() async throws {
        let (phone, app) = try await start()
        phone.command("mms many 60")
        _ = await phone.status()
        var all: [SBMmsMessage] = [], before: UInt64 = 0
        while true {
            let page = try await mms(app, before: before, limit: 20)
            all += page.messages
            guard page.hasMore_p, let oldest = page.messages.last?.dateMs, all.count < 200 else { break }
            before = oldest
        }
        #expect(Set(all.map(\.id)).count == 60 && all.count == 60)
        let isOrdered = zip(all, all.dropFirst()).allSatisfy { $0.dateMs >= $1.dateMs }
        #expect(isOrdered)
        // Pushed from now on, and again on the next session while it is not acknowledged.
        phone.command("mms 2")
        await soon("pushed") { app.pictures.contains { $0.id == 61 } }
        let new = try #require(app.pictures.first { $0.id == 61 })
        #expect(new.parts.filter { $0.contentType == "image/jpeg" && $0.thumbnail }.count == 2 && !new.group && new.from == "+15550177")
        #expect(app.incoming.contains { if case .mmsPage = $0.envelope.payload { $0.needsAcknowledgement } else { false } })
        let part = try #require(new.parts.first { $0.contentType == "image/jpeg" })
        let small = try await ask(app) { $0.filePull.mmsPartID = part.id; $0.filePull.thumbnail = true }.fileChunk
        #expect(!small.data.isEmpty && small.data.count <= 12 << 10)
        var whole = Data()
        while whole.count < 90_000 {
            let offset = whole.count
            let chunk = try await ask(app) {
                $0.filePull.mmsPartID = part.id
                $0.filePull.offset = UInt64(offset)
                $0.filePull.length = 64 << 10
            }.fileChunk
            #expect(chunk.total == 90_000)
            if chunk.data.isEmpty { break }
            whole += chunk.data
        }
        #expect(whole == Data((0..<90_000).map { UInt8(truncatingIfNeeded: $0 * 7) }))
        #expect(await code(app) { $0.filePull.mmsPartID = 999_999; $0.filePull.length = 10 } == .notFound)
        phone.command("mms group")
        await soon("group") { app.pictures.contains { $0.group && $0.to.count == 2 } }
        phone.command("mms denied")
        _ = await phone.status()
        #expect(await code(app) { $0.mmsSyncRequest = SBMmsSyncRequest() } == .permissionDenied)
    }

    @Test func aNoticeComesInPullsOnly() async throws {
        let (phone, app) = try await start()
        _ = try await mms(app)
        phone.command("mms pending")
        phone.command("mms text Later")
        await soon("the other one") { app.pictures.contains { $0.text == "Later" } }
        let isPushed = app.pictures.contains(where: \.notDownloaded)
        #expect(!isPushed)
        let pulled = try await mms(app).messages
        let isPulled = pulled.contains(where: \.notDownloaded)
        #expect(isPulled)
    }

    // MARK: Scheduled texts

    private func schedule(_ id: String, _ text: String = "Later", in seconds: Double) -> (inout SBEnvelope) -> Void {
        {
            $0.scheduleSms.sms.address = "+15550100"
            $0.scheduleSms.sms.body = text
            $0.scheduleSms.sms.subscriptionID = 1
            $0.scheduleSms.sms.clientMessageID = id
            $0.scheduleSms.sendAtMs = UInt64((Date.now.timeIntervalSince1970 + seconds) * 1000)
        }
    }

    private func scheduled(_ app: App, cancel id: String? = nil) async throws -> SBScheduledList {
        try await ask(app) {
            $0.scheduledRequest.action = id == nil ? .get : .cancel
            $0.scheduledRequest.clientMessageID = id ?? ""
        }.scheduledList
    }

    @Test func scheduledTexts() async throws {
        let (phone, app) = try await start()
        #expect(try await scheduled(app).messages.isEmpty)
        let first = try await ask(app, schedule("one", in: 600)).scheduledList
        #expect(first.messages.count == 1 && first.messages[0].state == .waiting && first.messages[0].body == "Later")
        _ = try await ask(app, schedule("two", in: 1200))
        // A repeat changes nothing.
        #expect(try await ask(app, schedule("one", "Other", in: 60)).scheduledList.messages.first?.body == "Later")
        #expect(try await scheduled(app).messages.count == 2)
        let after = try await scheduled(app, cancel: "two").messages
        #expect(after.first { $0.clientMessageID == "two" }?.state == .cancelled, "\(after.map { "\($0.clientMessageID) \($0.state)" })")
        #expect(await code(app) { $0.scheduledRequest.action = .cancel; $0.scheduledRequest.clientMessageID = "nobody" } == .notFound)
        #expect(await code(app, schedule("past", in: -600)) == .invalidArgument)
        #expect(await code(app, schedule("far", in: 400 * 24 * 3600)) == .invalidArgument)
        phone.command("scheduled skip 700")
        await soon("sent") { app.states(of: "one").contains(.sent) }
        #expect(app.lists.contains { $0.messages.contains { $0.clientMessageID == "one" && $0.state == .handedOver } })
        // Once only.
        _ = try await app.client.request(app.sms("one", "Later"))
        #expect(phone.lines("SEND").count == 1)
        phone.command("scheduled exact off")
        _ = await phone.status()
        #expect(try await scheduled(app).inexact)
    }

    // MARK: Rejecting with a text

    @Test func rejectingWithAText() async throws {
        let (phone, app) = try await start()
        phone.command("ring 1 +15550142")
        await soon("rings") { app.calls.contains(.ringing) }
        let call = try #require(app.callIDs.last)
        #expect(await code(app) { $0.rejectCall.callID = call; $0.rejectCall.message = "x" } == .invalidArgument, "a text without an id")
        #expect(await code(app) {
            $0.rejectCall.callID = call
            $0.rejectCall.message = "Later"
            $0.rejectCall.clientMessageID = "reject1"
        } == nil)
        await soon("sent") { app.states(of: "reject1").contains(.sent) }
        _ = try await app.client.request(app.sms("reject1", "Later", to: "+15550142"))
        _ = await phone.status()
        #expect(app.states(of: "reject1").filter { $0 == .sent }.count == 1, "once")
        phone.command("ring 1 withheld")
        await soon("rings again") { app.callIDs.last != call }
        let withheld = try #require(app.callIDs.last)
        #expect(await code(app) {
            $0.rejectCall.callID = withheld
            $0.rejectCall.message = "Later"
            $0.rejectCall.clientMessageID = "reject2"
        } == nil)
        await soon("not sent") { app.states(of: "reject2").contains(.failed) }
    }

    // MARK: Blocking

    private func set(_ revision: UInt64, _ values: [String]) -> (inout SBEnvelope) -> Void {
        {
            $0.blockRequest.action = .set
            $0.blockRequest.revision = revision
            $0.blockRequest.rules = values.map { value in
                var rule = SBBlockRule()
                rule.kind = value.isEmpty ? .withheld : .number
                rule.value = value
                rule.calls = true
                rule.messages = !value.isEmpty
                return rule
            }
        }
    }

    @Test func blocking() async throws {
        let (phone, app) = try await start()
        let none = try await ask(app) { $0.blockRequest.action = .get }.blockState
        #expect(none.revision == 0 && none.rules.isEmpty)
        let one = try await ask(app, set(0, ["+15550142"])).blockState
        #expect(one.revision == 1 && one.rules.map(\.value) == ["+15550142"])
        // Another revision: its state, unchanged.
        let other = try await ask(app, set(0, ["+15550143"])).blockState
        #expect(other.revision == 1 && other.rules.map(\.value) == ["+15550142"])
        #expect(await code(app, set(1, ["112"])) == .invalidArgument)
        phone.command("ring 1 +15550142")
        phone.command("ring 1 +15550144")
        await soon("the other one rings") { app.callIDs.count == 1 }
        #expect(app.addresses == ["+15550144"], "the blocked one is not told")
        phone.command("block active")
        await soon("screening") { app.blocks.last?.screening == .active }
        phone.command("block emergency")
        await soon("paused") { (app.blocks.last?.pausedUntilMs ?? 0) > 0 }
    }

    // MARK: Mirrored notifications

    @Test func mirroredNotifications() async throws {
        let (phone, app) = try await start()
        func ask() async throws -> SBMirrorState { try await self.ask(app) { $0.mirrorRequest = SBMirrorRequest() }.mirrorState }
        #expect(try await ask().state == .off)
        phone.command("mirror on")
        _ = await phone.status()
        #expect(try await ask().state == .notAllowed)
        phone.command("mirror allowed")
        phone.command("mirror app chat on")
        await soon("on") { app.mirrorStates.contains { $0.state == .on && $0.apps == 1 } }
        phone.command("mirror post chat Hello there")
        await soon("posted") { app.posted.contains { $0.text == "Hello there" } }
        let new = try #require(app.posted.last)
        #expect(!new.key.isEmpty && !new.appID.isEmpty && new.appName == "Harness chat" && !new.hidden)
        phone.command("mirror post bank Not chosen")
        phone.command("mirror code chat")
        await soon("a code") { app.posted.last?.hidden == true }
        #expect(app.posted.last?.text.isEmpty == true && app.posted.last?.title.isEmpty == true)
        let isOther = app.posted.contains { $0.text == "Not chosen" }
        #expect(!isOther)
        let icon = try await self.ask(app) { $0.filePull.appID = new.appID }.fileChunk
        #expect(!icon.data.isEmpty)
        phone.command("mirror remove")
        await soon("removed") { !app.removed.isEmpty }
        let now = try await ask()
        #expect(now.notifications.count == 1)
        _ = try await self.ask(app) { $0.mirrorRequest.stop = true }
        let count = app.posted.count
        phone.command("mirror post chat After")
        _ = await phone.status()
        try await Task.sleep(for: .milliseconds(1500))
        #expect(app.posted.count == count, "nothing after stop")
    }
}

extension App {
    var lists: [SBScheduledList] { envelopes.compactMap { if case .scheduledList(let list) = $0.payload { list } else { nil } } }
    var blocks: [SBBlockState] { envelopes.compactMap { if case .blockState(let state) = $0.payload { state } else { nil } } }
    var mirror: [SBMirrorChange] { envelopes.compactMap { if case .mirrorChange(let change) = $0.payload { change } else { nil } } }
    var mirrorStates: [SBMirrorState] { mirror.filter(\.hasState).map(\.state) }
    var posted: [SBMirroredNotification] { mirror.flatMap(\.posted) }
    var removed: [String] { mirror.flatMap(\.removed) }
    private var callStates: [SBCallState] { envelopes.compactMap { if case .callState(let state) = $0.payload { state } else { nil } } }
    /// In the order in which they came.
    var callIDs: [String] { callStates.reduce(into: []) { if !$0.contains($1.callID) { $0.append($1.callID) } } }
    var addresses: [String] { callStates.reduce(into: []) { if !$0.contains($1.address) { $0.append($1.address) } } }
    var pictures: [SBMmsMessage] { envelopes.compactMap { if case .mmsPage(let page) = $0.payload { page.messages } else { nil } }.flatMap { $0 } }
    var fileStates: [SBFileState] { envelopes.compactMap { if case .fileState(let state) = $0.payload { state } else { nil } } }
    var fileOffers: [SBFileOffer] { envelopes.compactMap { if case .fileOffer(let offer) = $0.payload { offer } else { nil } } }
}
