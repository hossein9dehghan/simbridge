import CryptoKit
import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// files.md, on the iPhone's side.
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct FilesTests {
    /// What the phone offers and what it was told.
    @MainActor
    private final class Phone {
        var offered: [SBFileOffer] = []
        var states: [SBFileState] = []
        var content: [String: Data] = [:]
        var ends: [SBFileState] = []
        var taken: [SBFileOffer] = []
        var pulls: [SBFilePull] = []
        var running = 0
        var most = 0
        /// Runs before a piece is answered.
        var beforePiece: @MainActor (SBFilePull) async throws -> Void = { _ in }
        var answerOffer: @MainActor (SBFileOffer) throws -> SBFileState.State = { _ in .asking }
        var isOld = false

        func offer(_ id: String, _ data: Data, name: String = "a.txt", sha: Data? = nil) {
            var offer = SBFileOffer()
            offer.transferID = id
            offer.name = name
            offer.size = UInt64(data.count)
            offer.sha256 = sha ?? Data(SHA256.hash(data: data))
            offered.append(offer)
            content[id] = data
        }

        func answer(_ envelope: SBEnvelope) async throws -> SBEnvelope {
            var reply = SBEnvelope()
            switch envelope.payload {
            case .filesRequest(let request):
                if isOld { throw LinkError.remote(.unsupported) }
                if request.hasEnd {
                    ends.append(request.end)
                    offered.removeAll { $0.transferID == request.end.transferID }
                }
                reply.fileList.offers = offered
                reply.fileList.states = states
            case .fileOffer(let offer):
                if isOld { throw LinkError.remote(.unsupported) }
                taken.append(offer)
                reply.fileState.transferID = offer.transferID
                reply.fileState.state = try answerOffer(offer)
            case .filePull(let pull):
                pulls.append(pull)
                running += 1
                most = max(most, running)
                defer { running -= 1 }
                try await beforePiece(pull)
                await Task.yield()
                guard let data = content[pull.transferID] else { throw LinkError.remote(.notFound) }
                let end = min(data.count, Int(pull.offset) + Int(pull.length))
                reply.fileChunk.offset = pull.offset
                reply.fileChunk.data = data.subdata(in: Int(pull.offset)..<end)
                reply.fileChunk.total = UInt64(data.count)
            default: return FakeLink.accept(envelope)
            }
            return reply
        }
    }

    private func world(_ phone: Phone, disk: FileDisk = .temporary, inbox: ShareInbox = ShareInbox(directory: nil)) -> World {
        let world = World(disk: disk, inbox: inbox)
        world.link.answer = { try await phone.answer($0) }
        world.controller.launch()
        return world
    }

    private func bytes(_ count: Int) -> Data { Data((0..<count).map { UInt8(truncatingIfNeeded: $0 &* 31 &+ $0 >> 8) }) }

    private func file(_ data: Data, _ name: String = "photo.jpg") throws -> URL {
        let url = URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        try data.write(to: url.appending(path: name))
        return url.appending(path: name)
    }

    private func pull(_ id: String, _ offset: Int, _ length: Int) -> (inout SBEnvelope) -> Void {
        {
            $0.filePull.transferID = id
            $0.filePull.offset = UInt64(offset)
            $0.filePull.length = UInt32(length)
        }
    }

    // MARK: Names

    @Test func names() {
        #expect(FileRules.safeName("../../etc/passwd") == "passwd")
        #expect(FileRules.safeName("C:\\x\\a:b?.txt") == "a_b_.txt")
        #expect(FileRules.safeName("...hidden") == "hidden")
        #expect(FileRules.safeName("/") == "file")
        #expect(FileRules.safeName("gpj.\u{202E}exe.txt") == "gpj.exe.txt", "marks that turn text around are gone")
        #expect(FileRules.safeName("می\u{200C}شود.jpg") == "می\u{200C}شود.jpg")
        let long = FileRules.safeName(String(repeating: "x", count: 300) + ".jpeg")
        #expect(long.count == FileRules.maximumName && long.hasSuffix(".jpeg"))
        #expect(FileRules.numbered("a.txt", 1) == "a.txt")
        #expect(FileRules.numbered("a.txt", 2) == "a 2.txt")
        #expect(FileRules.numbered("a", 3) == "a 3")
    }

    // MARK: To the phone

    @Test func aFileGoesToThePhone() async throws {
        let phone = Phone(), world = world(phone), data = bytes(100_000)
        world.connect()
        await eventually("asked") { world.link.requests.contains { if case .filesRequest = $0.payload { true } else { false } } }
        #expect(await world.controller.files.add(try file(data), name: "photo.jpg") == nil)
        await eventually("offered") { phone.taken.count == 1 }
        let offer = phone.taken[0]
        #expect(offer.size == 100_000 && offer.sha256 == Data(SHA256.hash(data: data)) && offer.name == "photo.jpg" && offer.contentType == "image/jpeg")
        await eventually("asking") { world.controller.files.transfers.first?.state == .asking }
        var got = Data()
        while got.count < data.count {
            guard case .reply(let reply) = await world.link.ask(pull(offer.transferID, got.count, 64 << 10)) else { return #expect(Bool(false)) }
            #expect(reply.fileChunk.offset == UInt64(got.count) && reply.fileChunk.total == 100_000)
            got += reply.fileChunk.data
        }
        #expect(got == data)
        #expect(world.controller.files.transfers.first?.state == .running)
        world.link.tell {
            $0.fileState.transferID = offer.transferID
            $0.fileState.state = .done
            $0.fileState.received = 100_000
        }
        await eventually("done") { world.controller.files.transfers.first?.state == .done }
        await eventually("our copy is gone") { await world.disk.read(offer.transferID, offset: 0, length: 1) == nil }
        #expect(await world.link.ask(pull(offer.transferID, 0, 10)) == .refused(.notFound), "over")
        // A final state never changes again.
        world.link.tell {
            $0.fileState.transferID = offer.transferID
            $0.fileState.state = .failed
        }
        await aMoment()
        #expect(world.controller.files.transfers.first?.state == .done)
    }

    @Test func offeredAgainOnEverySessionUntilItIsOver() async throws {
        let phone = Phone(), world = world(phone)
        #expect(await world.controller.files.add(try file(bytes(10)), name: "a.txt") == nil)
        #expect(world.controller.files.transfers.first?.state == .queued)
        for session in 1...2 {
            world.connect(session == 1 ? .bluetooth : .wifi)
            await eventually("session \(session)") { phone.taken.count == session }
        }
        #expect(phone.taken[0].transferID == phone.taken[1].transferID)
        phone.answerOffer = { _ in .refused }
        world.connect()
        await eventually("refused") { world.controller.files.transfers.first?.state == .refused }
        world.connect()
        await aMoment()
        #expect(phone.taken.count == 3)
    }

    @Test func limitsOfWhatThePhoneMayAskFor() async throws {
        let phone = Phone(), world = world(phone)
        world.connect()
        #expect(await world.controller.files.add(try file(bytes(200_000)), name: "a.bin") == nil)
        await eventually("offered") { phone.taken.count == 1 }
        let id = phone.taken[0].transferID
        #expect(await world.link.ask(pull("nobody", 0, 10)) == .refused(.notFound))
        #expect(await world.link.ask(pull(id, 0, (64 << 10) + 1)) == .refused(.invalidArgument))
        #expect(await world.link.ask(transport: .bluetooth, pull(id, 0, (4 << 10) + 1)) == .refused(.invalidArgument))
        #expect(await world.link.ask(pull(id, 0, 0)) == .refused(.invalidArgument))
        #expect(await world.link.ask(pull(id, 200_000, 1)) == .refused(.invalidArgument))
        #expect(await world.link.ask { $0.filePull.mmsPartID = 1; $0.filePull.length = 1 } == .refused(.invalidArgument))
        // While a call lives on the phone.
        world.link.tell {
            $0.callState.callID = "c"
            $0.callState.state = .active
            $0.callState.sequence = 1
        }
        await eventually("in call") { world.controller.gate.isInCall }
        #expect(await world.link.ask(transport: .bluetooth, pull(id, 0, 4096)) == .refused(.busy))
        guard case .reply(let reply) = await world.link.ask(pull(id, 0, 64 << 10)) else { return #expect(Bool(false)) }
        #expect(reply.fileChunk.data.count == 16 << 10)
        world.link.tell { $0.callState.callID = "c"; $0.callState.state = .ended; $0.callState.sequence = 2 }
        await eventually("over") { !world.controller.gate.isInCall }
        guard case .reply(let whole) = await world.link.ask(pull(id, 0, 64 << 10)) else { return #expect(Bool(false)) }
        #expect(whole.fileChunk.data.count == 64 << 10)
    }

    @Test func cancelledHereIsToldAlsoLater() async throws {
        let phone = Phone(), world = world(phone)
        world.connect()
        #expect(await world.controller.files.add(try file(bytes(10)), name: "a.txt") == nil)
        await eventually("asking") { world.controller.files.transfers.first?.state == .asking }
        world.link.set(.searching)
        await eventually("gone") { world.controller.gate.session == nil }
        let id = world.controller.files.transfers[0].id
        world.controller.files.cancel(id)
        await aMoment()
        #expect(phone.ends.isEmpty)
        world.connect()
        await eventually("told") { phone.ends.first?.transferID == id }
        #expect(phone.ends.count == 1 && phone.ends[0].state == .cancelled)
        await aMoment()
        #expect(phone.taken.count == 1, "not offered again")
    }

    @Test func whatCannotBeSent() async throws {
        let phone = Phone(), world = world(phone)
        world.connect()
        let files = world.controller.files
        #expect(await files.add(try file(Data()), name: "a") == .empty)
        #expect(await files.add(URL(filePath: "/nowhere/at/all"), name: "a") == .unreadable)
        for _ in 0..<FileRules.maximumWaiting { #expect(await files.add(try file(bytes(5)), name: "a") == nil) }
        #expect(await files.add(try file(bytes(5)), name: "a") == .tooMany)
        phone.isOld = true
        world.connect()
        await eventually("an old app") { files.needsUpdate }
    }

    // MARK: From the phone

    @Test func aFileArrives() async throws {
        let phone = Phone(), data = bytes(200_000)
        phone.offer("f1", data, name: "Report.pdf")
        phone.offer("f2", bytes(10), name: "Report.pdf")
        let world = world(phone), files = world.controller.files
        world.connect()
        await eventually("offered") { files.waiting.count == 2 }
        await eventually("announced") { world.notifier.posted.contains { $0.category == .file } }
        #expect(!world.notifier.posted.contains { $0.body.contains("Report") || $0.title.contains("Report") }, "nothing about the file")
        await aMoment()
        #expect(phone.pulls.isEmpty, "nothing is asked for before a yes")
        await files.accept("f1")
        await eventually("arrived") { files.transfers.first { $0.id == "f1" }?.state == .done }
        await eventually("told") { phone.ends.contains { $0.transferID == "f1" && $0.state == .done } }
        #expect(phone.most <= 2 && phone.pulls.allSatisfy { $0.length <= 64 << 10 })
        let saved = try #require(files.transfers.first { $0.id == "f1" }.flatMap(files.savedFile))
        #expect(saved.lastPathComponent == "Report.pdf")
        #expect(try Data(contentsOf: saved) == data)
        await files.accept("f2")
        await eventually("the second") { files.transfers.first { $0.id == "f2" }?.state == .done }
        #expect(files.transfers.first { $0.id == "f2" }.flatMap(files.savedFile)?.lastPathComponent == "Report 2.pdf")
        #expect(world.notifier.clearedIdentifiers.contains("file-f1"))
    }

    @Test func oneAtATimeOverBluetooth() async throws {
        let phone = Phone()
        phone.offer("f1", bytes(20_000))
        let world = world(phone), files = world.controller.files
        world.connect(.bluetooth)
        await eventually("offered") { files.waiting.count == 1 }
        await files.accept("f1")
        await eventually("arrived") { files.transfers.first?.state == .done }
        #expect(phone.most == 1 && phone.pulls.allSatisfy { $0.length <= 4096 })
    }

    @Test func damaged() async throws {
        let phone = Phone()
        phone.offer("f1", bytes(1000), sha: Data(repeating: 1, count: 32))
        let world = world(phone), files = world.controller.files
        world.connect()
        await eventually("offered") { files.waiting.count == 1 }
        await files.accept("f1")
        await eventually("told") { phone.ends.first?.state == .failed }
        #expect(phone.ends[0].failure == .damaged && files.transfers[0].failure == .damaged)
        #expect(await world.disk.received("f1") == 0)
        #expect((try? FileManager.default.contentsOfDirectory(atPath: world.disk.documents.path)) ?? [] == [])
    }

    @Test func aWrongAnswerEndsIt() async throws {
        let phone = Phone()
        phone.offer("f1", bytes(1000))
        phone.content["f1"] = bytes(1001)
        let world = world(phone), files = world.controller.files
        world.connect()
        await eventually("offered") { files.waiting.count == 1 }
        await files.accept("f1")
        await eventually("failed") { files.transfers.first?.state == .failed }
        #expect(phone.pulls.count == 1)
    }

    @Test func itGoesOnWhereItWas() async throws {
        let phone = Phone(), data = bytes(400_000)
        phone.offer("f1", data)
        let disk = FileDisk.temporary
        do {
            let world = world(phone, disk: disk), files = world.controller.files
            world.connect()
            await eventually("offered") { files.waiting.count == 1 }
            phone.beforePiece = { if $0.offset >= 128 << 10 { throw LinkError.connectionLost } }
            await files.accept("f1")
            await eventually("some is here") { await disk.received("f1") >= 128 << 10 }
            world.link.set(.searching)
            await aMoment()
        }
        // Another process.
        phone.beforePiece = { _ in }
        let before = phone.pulls.count
        let world = world(phone, disk: disk), files = world.controller.files
        world.connect()
        await eventually("arrived") { files.transfers.first?.state == .done }
        // Two pieces are asked for at a time, and the old process may ask once more.
        #expect(phone.pulls[before...].map(\.offset).min() == 128 << 10)
        #expect(try Data(contentsOf: files.savedFile(files.transfers[0])!) == data)
    }

    @Test func largeOnesWaitForWifi() async throws {
        let phone = Phone(), data = bytes((1 << 20) + 5)
        phone.offer("f1", data)
        let world = world(phone), files = world.controller.files
        world.connect(.bluetooth)
        await eventually("offered") { files.waiting.count == 1 }
        await files.accept("f1")
        await eventually("waits") { files.transfers.first?.state == .waitingForWifi }
        #expect(phone.pulls.isEmpty)
        world.connect(.wifi)
        await eventually("arrived") { files.transfers.first?.state == .done }
    }

    /// Ping.use: messages are on Bluetooth although Wi-Fi is open. Files stay on Wi-Fi, in large pieces, also what is larger than Bluetooth takes.
    @Test func filesStayOnWifiWhileMessagesAreOnBluetooth() async throws {
        let phone = Phone(), data = bytes((1 << 20) + 5)
        let world = world(phone), files = world.controller.files, link = world.link
        world.connect(.wifi)
        let wifi = try #require(link.status.activeSession)
        await eventually("asked there") { link.onSessions.contains { $0.session == wifi && $0.envelope.payload == .filesRequest(.init()) } }
        link.change { $0.wifiSession = wifi; $0.activeSession = 77; $0.phase = .connected(.bluetooth) }
        await eventually("what the phone says by itself may come there") { link.onSessions.contains { $0.session == 77 && $0.envelope.payload == .filesRequest(.init()) } }
        #expect(link.onSessions.count { $0.session == wifi && $0.envelope.payload == .filesRequest(.init()) } == 1, "nothing changed for files")
        phone.offer("f1", data)
        link.tell { $0.fileOffer = phone.offered[0] }
        await eventually("offered") { files.waiting.count == 1 }
        await files.accept("f1")
        await eventually("arrived") { files.transfers.first?.state == .done }
        let pulls = link.onSessions.filter { $0.envelope.filePull.transferID == "f1" }
        #expect(!pulls.isEmpty && pulls.allSatisfy { $0.session == wifi })
        #expect(phone.pulls.contains { $0.length == 64 << 10 } && phone.most == 2)
        // To the phone as well: it pulls where it was offered.
        #expect(await files.add(try file(bytes(5)), name: "a") == nil)
        await eventually("offered to the phone") { link.onSessions.last { $0.envelope.payload == .fileOffer($0.envelope.fileOffer) }?.session == wifi }
        // Wi-Fi goes, messages stay where they are: files follow.
        link.change { $0.wifiSession = nil }
        await eventually("offered again") { link.onSessions.contains { $0.session == 77 && !$0.envelope.fileOffer.transferID.isEmpty } }
        #expect(world.controller.gate.transport == .bluetooth && world.controller.gate.session == 77)
        // And back.
        link.change { $0.wifiSession = 78 }
        await eventually("again") { link.onSessions.contains { $0.session == 78 && !$0.envelope.fileOffer.transferID.isEmpty } }
        #expect(world.controller.gate.pieceLimit == 64 << 10)
    }

    @Test func notDuringACallOverBluetooth() async throws {
        let phone = Phone()
        phone.offer("f1", bytes(9000))
        let world = world(phone), files = world.controller.files
        world.connect(.bluetooth)
        await eventually("offered") { files.waiting.count == 1 }
        world.link.tell { $0.callState.callID = "c"; $0.callState.state = .ringing; $0.callState.incoming = true; $0.callState.sequence = 1 }
        await eventually("in call") { files.isBlockedByCall }
        await files.accept("f1")
        await aMoment()
        #expect(phone.pulls.isEmpty)
        world.link.tell { $0.callState.callID = "c"; $0.callState.state = .ended; $0.callState.sequence = 2 }
        await eventually("arrived") { files.transfers.first?.state == .done }
    }

    @Test func littleDuringACallOverWifi() async throws {
        let phone = Phone()
        phone.offer("f1", bytes(50_000))
        let world = world(phone), files = world.controller.files
        world.connect(.wifi)
        await eventually("offered") { files.waiting.count == 1 }
        world.link.tell { $0.callState.callID = "c"; $0.callState.state = .active; $0.callState.sequence = 1 }
        await eventually("in call") { world.controller.gate.isInCall }
        await files.accept("f1")
        await eventually("arrived") { files.transfers.first?.state == .done }
        #expect(phone.most == 1 && phone.pulls.allSatisfy { $0.length <= 16 << 10 })
    }

    @Test func busyIsTriedAgain() async throws {
        let phone = Phone()
        phone.offer("f1", bytes(1000))
        var refusals = 2
        phone.beforePiece = { _ in
            if refusals > 0 {
                refusals -= 1
                throw LinkError.remote(.busy)
            }
        }
        let world = world(phone), files = world.controller.files
        world.connect()
        await eventually("offered") { files.waiting.count == 1 }
        await files.accept("f1")
        await eventually("arrived") { files.transfers.first?.state == .done }
    }

    @Test func refusedTakenBackAndForgotten() async throws {
        let phone = Phone()
        for id in ["f1", "f2", "f3"] { phone.offer(id, bytes(10)) }
        let world = world(phone), files = world.controller.files
        world.connect()
        await eventually("offered") { files.waiting.count == 3 }
        await files.refuse("f1")
        await eventually("told") { phone.ends.first.map { $0.transferID == "f1" && $0.state == .refused } == true }
        world.link.tell { $0.fileState.transferID = "f2"; $0.fileState.state = .cancelled }
        await eventually("taken back") { files.transfers.first { $0.id == "f2" }?.state == .cancelled }
        #expect(!phone.ends.contains { $0.transferID == "f2" })
        // The phone forgot it.
        phone.offered = []
        world.connect()
        await eventually("no longer offered") { files.transfers.first { $0.id == "f3" }?.state == .expired }
    }

    @Test func brokenOffersAreRefused() async throws {
        let phone = Phone()
        phone.offer("no good!", bytes(10))
        phone.offer("f1", bytes(10), sha: Data([1]))
        phone.offer("f2", bytes(10))
        phone.offered[2].size = UInt64(FileRules.largest) + 1
        let world = world(phone), files = world.controller.files
        world.connect()
        await eventually("told") { phone.ends.count == 2 }
        #expect(files.waiting.isEmpty && files.transfers.count == 2)
        #expect(phone.ends.contains { $0.transferID == "f2" && $0.failure == .tooLarge })
    }

    // MARK: Share

    @Test func whatOtherAppsShare() async throws {
        let folder = URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory)
        let inbox = ShareInbox(directory: folder)
        #expect(!inbox.isPaired)
        let phone = Phone(), world = world(phone, inbox: inbox), files = world.controller.files
        world.now = .now
        world.connect()
        await eventually("paired") { inbox.isPaired }
        let place = try inbox.begin()
        try bytes(300).write(to: ShareInbox.content(of: place))
        #expect(inbox.items(now: world.now).isEmpty, "not before it is whole")
        try inbox.finish(place, name: "shared.png", type: "image/png", now: world.now)
        #expect(inbox.items(now: world.now).count == 1)
        await world.controller.setForeground(true)
        await eventually("offered") { phone.taken.first?.name == "shared.png" }
        #expect(inbox.items(now: world.now).isEmpty && files.transfers.count == 1)
        // The pairing ends: nothing of it stays.
        let left = try inbox.begin()
        try bytes(3).write(to: ShareInbox.content(of: left))
        try inbox.finish(left, name: "late.txt", type: "", now: world.now)
        world.link.set(.unpaired)
        await eventually("forgotten") { files.transfers.isEmpty && !inbox.isPaired && inbox.items(now: world.now).isEmpty }
        await eventually("copies too") { !FileManager.default.fileExists(atPath: world.disk.directory.path) }
    }

    @Test func notificationAnswers() {
        let thread = NotificationBuilder.filesThread
        #expect(NotificationResponse(action: NotificationAction.accept, thread: thread, identifier: "file-abc", text: nil) == .acceptFile("abc"))
        #expect(NotificationResponse(action: NotificationAction.decline, thread: thread, identifier: "file-abc", text: nil) == .declineFile("abc"))
    }
}
