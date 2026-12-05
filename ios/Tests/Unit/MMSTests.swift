import Foundation
import SimBridgeLink
import SimBridgeProtocol
import SwiftData
import Testing
import UIKit
@testable import SimBridge

/// mms.md, on the iPhone's side.
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct MMSTests {
    private static let start = 1_800_000_000_000

    private func mms(_ id: Int, at: Int = MMSTests.start, from: String = "+15550100", to: [String] = [], group: Bool = false, _ text: String = "", thread: Int = 7,
                     box: SBSmsMessage.Box = .inbox, pending: Bool = false, parts: [(Int, String)] = []) -> SBMmsMessage {
        var mms = SBMmsMessage()
        mms.id = Int64(id)
        mms.threadID = Int64(thread)
        mms.dateMs = UInt64(at)
        mms.box = box
        mms.subscriptionID = 1
        mms.from = from
        mms.to = to
        mms.group = group
        mms.text = text
        mms.notDownloaded = pending
        mms.parts = parts.map { id, type in
            var part = SBMmsPart()
            part.id = Int64(id)
            part.contentType = type
            part.size = 1000
            part.thumbnail = type.hasPrefix("image/")
            return part
        }
        return mms
    }

    @MainActor
    private final class Phone {
        var all: [SBMmsMessage] = []
        var page = 50
        var asked: [SBMmsSyncRequest] = []
        var pulls: [SBFilePull] = []
        var parts: [Int64: Data] = [:]
        var problem: (any Error)?

        func answer(_ envelope: SBEnvelope) throws -> SBEnvelope {
            var reply = SBEnvelope()
            switch envelope.payload {
            case .mmsSyncRequest(let request):
                asked.append(request)
                if let problem { throw problem }
                let rows = all.filter { $0.dateMs >= request.sinceDateMs && (request.beforeDateMs == 0 || $0.dateMs < request.beforeDateMs) }.sorted { $0.dateMs > $1.dateMs }
                reply.mmsPage.messages = Array(rows.prefix(page))
                reply.mmsPage.hasMore_p = rows.count > page
            case .filePull(let pull):
                pulls.append(pull)
                guard let data = parts[pull.mmsPartID] else { throw LinkError.remote(.notFound) }
                let end = pull.thumbnail ? data.count : min(data.count, Int(pull.offset) + Int(pull.length))
                reply.fileChunk.offset = pull.offset
                reply.fileChunk.data = data.subdata(in: Int(pull.offset)..<end)
                reply.fileChunk.total = UInt64(data.count)
            default: return FakeLink.accept(envelope)
            }
            return reply
        }
    }

    private func world(_ phone: Phone) -> World {
        let world = World()
        world.link.answer = { try phone.answer($0) }
        world.controller.launch()
        return world
    }

    private func push(_ world: World, _ request: UInt64, _ list: [SBMmsMessage]) { world.link.deliver(request) { $0.mmsPage.messages = list } }
    private func threads(_ world: World) async throws -> [ThreadSnapshot] { try await world.store().threads(limit: 50) }
    private func count(_ world: World) async -> Int {
        guard let thread = try? await threads(world).first else { return 0 }
        return (try? await world.store().all(thread.id).count) ?? 0
    }
    private func jpeg(_ side: CGFloat = 40) -> Data {
        UIGraphicsImageRenderer(size: CGSize(width: side, height: side)).jpegData(withCompressionQuality: 0.8) { UIColor.gray.setFill(); $0.fill(CGRect(x: 0, y: 0, width: side, height: side)) }
    }

    // MARK: Pull

    @Test func pulledOnesAreHistory() async throws {
        let phone = Phone()
        phone.all = (1...7).map { mms($0, at: Self.start + $0 * 1000, "Text \($0)") }
        phone.page = 3
        let world = world(phone)
        world.connect(.bluetooth)
        await eventually("all") { await count(world) == 7 }
        #expect(phone.asked.map(\.beforeDateMs) == [0, UInt64(Self.start + 5000), UInt64(Self.start + 2000)])
        #expect(phone.asked[0].sinceDateMs == 0 && phone.asked[0].limit == 100)
        #expect(try await world.store().unreadCount() == 0 && world.notifier.posted.isEmpty)
        // Later: from a little before the newest.
        await eventually("remembered") { (try? await world.store().value("mmsSyncedThrough")).flatMap { $0 } != nil }
        phone.asked = []
        world.connect(.wifi)
        await eventually("again") { !phone.asked.isEmpty }
        #expect(phone.asked[0].sinceDateMs == UInt64(Self.start + 7000 - MMSSync.overlapMs))
        await aMoment()
        #expect(try await world.store().all(try await threads(world)[0].id).count == 7, "nothing twice")
    }

    @Test func refusedOrUnknown() async throws {
        let phone = Phone()
        phone.problem = LinkError.remote(.permissionDenied)
        let world = world(phone)
        world.connect()
        await eventually("noted") { world.controller.mms.isUnavailable }
        phone.problem = nil
        world.connect()
        await eventually("works again") { !world.controller.mms.isUnavailable }
    }

    // MARK: Push

    @Test func aPushedOneIsNewsAndAcknowledged() async throws {
        let phone = Phone(), world = world(phone)
        world.connect()
        push(world, 41, [mms(3, "Look", parts: [(31, "image/jpeg"), (32, "image/jpeg")])])
        await eventually("acknowledged") { world.link.acknowledged.contains(41) }
        #expect(world.notifier.posted.count == 1 && world.notifier.posted[0].body == "Look" && world.notifier.posted[0].category == .message)
        #expect(try await world.store().unreadCount() == 1)
        // Again, and again as history: one bubble, one notification.
        push(world, 42, [mms(3, "Look", parts: [(31, "image/jpeg")])])
        await eventually("acknowledged") { world.link.acknowledged.contains(42) }
        #expect(world.notifier.posted.count == 1)
        let thread = try #require(try await threads(world).first)
        let message = try #require(try await world.store().all(thread.id).first)
        #expect(try await world.store().all(thread.id).count == 1 && message.mms?.attachments.count == 2)
        // Without text: what it has.
        push(world, 43, [mms(4, at: Self.start + 5000, parts: [(41, "image/jpeg")])])
        await eventually("second") { world.notifier.posted.count == 2 }
        #expect(world.notifier.posted[1].body == String(localized: "Photo"))
        #expect(try await threads(world).first?.lastKind == .pictures(1))
    }

    @Test func pulledFirstAndPushedLaterIsStillNews() async throws {
        let phone = Phone()
        phone.all = [mms(3, "Look")]
        let world = world(phone)
        world.connect()
        await eventually("pulled") { (try? await threads(world).count) == 1 }
        #expect(try await world.store().unreadCount() == 0)
        push(world, 41, [mms(3, "Look")])
        await eventually("announced") { world.notifier.posted.count == 1 }
        #expect(try await world.store().unreadCount() == 1)
    }

    @Test func theSameNumberOnAnotherDayIsAnother() async throws {
        let world = world(Phone())
        world.connect()
        push(world, 1, [mms(3, "One"), mms(3, at: Self.start + 60_000, "Two")])
        await eventually("stored") { world.link.acknowledged.contains(1) }
        #expect(try await world.store().texts(try await threads(world)[0].id) == ["One", "Two"])
    }

    @Test func smsAndMMSShareAConversation() async throws {
        let world = world(Phone())
        world.connect()
        world.link.deliverSMS(1, id: 3, from: "+1 (555) 0100", "As SMS", dateMs: UInt64(Self.start))
        push(world, 2, [mms(3, at: Self.start + 1000, from: "+15550100", "As MMS"), mms(4, at: Self.start + 2000, from: "", to: ["+15550100"], "From there", box: .sent)])
        await eventually("stored") { world.link.acknowledged.contains(2) }
        let list = try await threads(world)
        #expect(list.count == 1)
        #expect(try await world.store().texts(list[0].id) == ["As SMS", "As MMS", "From there"])
        // Its date is no place in the history of SMS.
        #expect(try await world.store().historyPosition(list[0].id)?.beforeMs == Self.start)
    }

    @Test func theContentTakesThePlaceOfItsNotice() async throws {
        let phone = Phone()
        phone.all = [mms(5, at: Self.start, pending: true)]
        let world = world(phone)
        world.connect()
        await eventually("notice") { (try? await threads(world).first?.lastKind) == .notDownloaded }
        push(world, 1, [mms(6, at: Self.start + 60_000, "Here it is", parts: [(61, "image/png")])])
        await eventually("stored") { world.link.acknowledged.contains(1) }
        let thread = try await threads(world)[0]
        #expect(try await world.store().texts(thread.id) == ["Here it is"])
    }

    @Test func aNoticeLongBeforeIsAnotherMessage() async throws {
        let phone = Phone()
        phone.all = [mms(5, pending: true)]
        let world = world(phone)
        world.connect()
        await eventually("notice") { await count(world) == 1 }
        push(world, 1, [mms(6, at: Self.start + 11 * 60_000, "Other")])
        await eventually("stored") { world.link.acknowledged.contains(1) }
        #expect(await count(world) == 2)
    }

    // MARK: Groups

    @Test func groups() async throws {
        let world = world(Phone())
        let model = world.model()
        world.connect()
        push(world, 1, [mms(1, from: "+15550100", to: ["+15550101", "+15550102"], group: true, "Hello all", thread: 30)])
        push(world, 2, [mms(2, at: Self.start + 1000, from: "+15550101", to: ["+1 555 0100", "+15550102", "+15550103"], group: true, "Hi", thread: 30)])
        push(world, 3, [mms(3, at: Self.start + 2000, from: "+15550100", "Just us", thread: 31)])
        await eventually("stored") { world.link.acknowledged.contains(3) }
        let list = try await threads(world)
        #expect(list.count == 2)
        let group = try #require(list.first { !$0.members.isEmpty })
        #expect(group.members == ["+15550100", "+15550101", "+15550102", "+15550103"])
        #expect(try await world.store().texts(group.id) == ["Hello all", "Hi"])
        let shown = model.makeThread(group)
        #expect(shown.isGroup && !shown.canReply && shown.avatarKind == .group)
        let messages = try await world.store().all(group.id).map { model.makeMessage($0, isInGroup: true) }
        #expect(messages.map(\.sender) == [BidiText.isolatedLTR("+15550100"), BidiText.isolatedLTR("+15550101")])
        // It cannot be answered: not from the notification, not from the store.
        #expect(world.notifier.posted.prefix(2).allSatisfy { $0.category == .announcement } && world.notifier.posted[2].category == .message)
        #expect(await world.controller.send("x", in: group.id, subscriptionID: 1) == .notSent)
        #expect(world.link.sent.isEmpty)
        // A number of the group is not the group.
        #expect(try await world.store().openThread("+15550101") != group.id)
    }

    @Test func aFailedOneOfThePhoneIsNotSentAgainAsText() async throws {
        let world = world(Phone())
        world.connect()
        push(world, 1, [mms(1, from: "", to: ["+15550100"], "With a picture", box: .failed, parts: [(1, "image/jpeg")])])
        await eventually("stored") { world.link.acknowledged.contains(1) }
        let message = try await world.store().all(try await threads(world)[0].id)[0]
        #expect(message.status == .failed)
        await world.controller.retry(message.id)
        #expect(world.link.sent.isEmpty)
    }

    @Test func deletedHereStaysDeleted() async throws {
        let phone = Phone()
        phone.all = [mms(1, "Old", parts: [(11, "image/jpeg")])]
        phone.parts[11] = jpeg()
        let world = world(phone)
        world.connect()
        await eventually("there") { (try? await threads(world).count) == 1 }
        let thread = try await threads(world)[0], content = try #require(try await world.store().all(thread.id)[0].mms)
        _ = await world.controller.media.thumbnail(content.parts[0], content.key(content.parts[0]))
        await world.controller.deleteThread(thread.id)
        #expect(try await threads(world).isEmpty)
        await eventually("pictures too") { await world.controller.media.pictures.thumbnail(content.key(content.parts[0])) == nil }
        world.connect()
        await aMoment()
        #expect(try await threads(world).isEmpty)
        // A new one brings the conversation back, without the old.
        push(world, 2, [mms(2, at: Self.start + 1000, "New")])
        await eventually("back") { (try? await threads(world).count) == 1 }
        #expect(try await world.store().texts(thread.id) == ["New"])
    }

    // MARK: Pictures

    @Test func thumbnailsAndOriginals() async throws {
        let phone = Phone(), world = world(phone), media = world.controller.media
        phone.parts[11] = jpeg()
        phone.parts[12] = Data((0..<150_000).map { UInt8(truncatingIfNeeded: $0) })
        world.connect(.wifi)
        await eventually("session") { world.controller.gate.session != nil }
        var picture = MMSPart(id: 11, type: "image/jpeg", size: 0, name: "../a:b.exe", hasThumbnail: true)
        #expect(await media.thumbnail(picture, "k1") != nil)
        #expect(await media.thumbnail(picture, "k1") != nil)
        #expect(phone.pulls.count == 1 && phone.pulls[0].thumbnail, "kept here")
        let url = try #require(await media.original(picture, "k1"))
        #expect(url.lastPathComponent == "a_b.jpeg", "the type says what it is")
        #expect(try Data(contentsOf: url) == phone.parts[11])
        let before = phone.pulls.count
        #expect(await media.original(picture, "k1") == url && phone.pulls.count == before)
        let file = MMSPart(id: 12, type: "application/pdf", size: 150_000, name: "", hasThumbnail: false)
        let whole = try #require(await media.original(file, "k2"))
        #expect(whole.lastPathComponent == "File.pdf")
        #expect(try Data(contentsOf: whole) == phone.parts[12])
        // Gone there.
        picture.id = 99
        #expect(await media.original(picture, "k3") == nil && media.fetches["k3"] == .gone)
    }

    @Test func largeOnesNeedWifi() async throws {
        let phone = Phone(), world = world(phone), media = world.controller.media
        phone.parts[11] = jpeg()
        world.connect(.bluetooth)
        await eventually("session") { world.controller.gate.session != nil }
        let picture = MMSPart(id: 11, type: "image/jpeg", size: 400 << 10, name: "", hasThumbnail: true)
        #expect(await media.original(picture, "k") == nil && media.fetches["k"] == .needsWifi && phone.pulls.isEmpty)
        #expect(await media.thumbnail(picture, "k") != nil, "thumbnails come over everything")
        let huge = MMSPart(id: 11, type: "image/jpeg", size: 11 << 20, name: "", hasThumbnail: true)
        #expect(await media.original(huge, "h") == nil && media.fetches["h"] == .tooLarge)
        world.connect(.wifi)
        await eventually("wifi") { world.controller.gate.transport == .wifi }
        #expect(await media.original(picture, "k") != nil)
    }

    @Test func aWholeText() async throws {
        let phone = Phone(), world = world(phone)
        phone.parts[10] = Data("The whole long text".utf8)
        var cut = mms(1, "The whole", parts: [(10, "text/plain")])
        cut.textCut = true
        world.connect()
        push(world, 1, [cut])
        await eventually("stored") { world.link.acknowledged.contains(1) }
        let thread = try await threads(world)[0], message = try await world.store().all(thread.id)[0]
        let content = try #require(message.mms)
        #expect(content.isTextCut && content.attachments.isEmpty)
        await world.controller.loadWholeText(message.id, content)
        let after = try await world.store().all(thread.id)[0]
        #expect(after.text == "The whole long text" && after.mms?.isTextCut == false)
    }

    @Test func unpairingErasesPictures() async throws {
        let phone = Phone(), world = world(phone)
        phone.parts[11] = jpeg()
        world.connect()
        push(world, 1, [mms(1, "x", parts: [(11, "image/jpeg")])])
        await eventually("stored") { world.link.acknowledged.contains(1) }
        _ = await world.controller.media.thumbnail(MMSPart(id: 11, type: "image/jpeg", size: 0, name: "", hasThumbnail: true), "k")
        try await world.controller.unpair()
        await eventually("gone") { await world.controller.media.pictures.thumbnail("k") == nil }
        #expect(try await world.store().threads(limit: 5).isEmpty)
    }
}
