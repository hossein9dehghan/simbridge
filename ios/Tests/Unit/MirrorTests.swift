import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
import UIKit
@testable import SimBridge

/// notifications.md, on the iPhone's side, and the counters of the privacy screen.
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct MirrorTests {
    @MainActor
    private final class Phone {
        var state = SBMirrorState()
        var asked: [SBMirrorRequest] = []
        var problem: (any Error)?
        var icon = Data()
        var pulls = 0

        func answer(_ envelope: SBEnvelope) throws -> SBEnvelope {
            var reply = SBEnvelope()
            switch envelope.payload {
            case .mirrorRequest(let request):
                asked.append(request)
                if let problem { throw problem }
                reply.mirrorState = state
            case .filePull(let pull) where !pull.appID.isEmpty:
                pulls += 1
                reply.fileChunk.data = icon
                reply.fileChunk.total = UInt64(icon.count)
            default: return FakeLink.accept(envelope)
            }
            return reply
        }
    }

    private func notification(_ key: String, _ text: String = "Hello", app: String = "Chat", title: String = "Sara", at seconds: Double = 0, hidden: Bool = false) -> SBMirroredNotification {
        var notification = SBMirroredNotification()
        notification.key = key
        notification.appID = "id-\(app)"
        notification.appName = app
        notification.title = title
        notification.text = text
        notification.postedMs = UInt64(1_800_000_000_000 + seconds * 1000)
        notification.hidden = hidden
        return notification
    }

    private func world(_ phone: Phone, enabled: Bool = true) async -> World {
        let world = World()
        world.link.answer = { try phone.answer($0) }
        world.controller.launch()
        world.connect()
        await eventually("connected") { world.controller.gate.session != nil }
        if enabled {
            world.controller.mirror.setEnabled(true)
            await eventually("asked") { !phone.asked.isEmpty }
            await aMoment()
        }
        return world
    }

    private func on(_ list: [SBMirroredNotification] = []) -> Phone {
        let phone = Phone()
        phone.state.state = .on
        phone.state.apps = 2
        phone.state.notifications = list
        return phone
    }

    @Test func offUntilTheUserWantsIt() async {
        let phone = on([notification("a")]), world = await world(phone, enabled: false), mirror = world.controller.mirror!
        await aMoment()
        #expect(phone.asked.isEmpty && !mirror.isEnabled && mirror.items.isEmpty)
        world.link.tell { $0.mirrorChange.posted = [notification("x")] }
        await aMoment()
        #expect(mirror.items.isEmpty, "also when the phone sends")
        mirror.setEnabled(true)
        await eventually("there") { mirror.items.count == 1 && mirror.phoneState == .on && mirror.apps == 2 }
        mirror.setEnabled(false)
        await eventually("stopped") { phone.asked.last?.stop == true }
        #expect(mirror.items.isEmpty)
        world.connect()
        await aMoment()
        #expect(phone.asked.count == 2, "not asked again")
    }

    @Test func askedOnEverySession() async {
        let phone = on([notification("a")]), world = await world(phone), mirror = world.controller.mirror!
        phone.state.notifications = [notification("b", at: 5), notification("c", at: 9)]
        world.connect()
        await eventually("whole") { mirror.items.map(\.id) == ["c", "b"] }
        #expect(world.notifier.posted.isEmpty, "what was there is no news")
    }

    @Test func changes() async {
        let phone = on([notification("a")]), world = await world(phone), mirror = world.controller.mirror!
        world.link.tell { $0.mirrorChange.posted = [notification("b", at: 5), notification("a", "Changed", at: 6)] }
        await eventually("both") { mirror.items.map(\.id) == ["a", "b"] && mirror.items[0].text == "Changed" }
        await eventually("told quietly") { world.notifier.posted.count == 2 }
        #expect(world.notifier.posted.allSatisfy { $0.isSilent && $0.isPassive && $0.category == .mirrored && $0.title.contains("Chat") })
        // The same again is no news.
        world.link.tell { $0.mirrorChange.posted = [notification("b", at: 5)] }
        await aMoment()
        #expect(world.notifier.posted.count == 2)
        world.link.tell { $0.mirrorChange.removed = ["b"] }
        await eventually("gone") { mirror.items.map(\.id) == ["a"] && world.notifier.clearedIdentifiers.contains("mirror-b") }
        // Switched off there.
        world.link.tell { $0.mirrorChange.state.state = .off }
        await eventually("off") { mirror.phoneState == .off && mirror.items.isEmpty && world.notifier.clearedIdentifiers.contains("mirror-a") }
    }

    @Test func hiddenOnesSayNothing() async {
        let phone = on([]), world = await world(phone), mirror = world.controller.mirror!
        world.link.tell { $0.mirrorChange.posted = [notification("a", "482913", title: "Code", hidden: true)] }
        await eventually("there") { mirror.items.first?.isHidden == true && world.notifier.posted.count == 1 }
        #expect(mirror.items[0].text.isEmpty && mirror.items[0].title.isEmpty && !world.notifier.posted[0].body.contains("482913"))
        world.settings.showsPreviews = false
        world.link.tell { $0.mirrorChange.posted = [notification("b", "Secret text")] }
        await eventually("second") { world.notifier.posted.count == 2 }
        #expect(!world.notifier.posted[1].title.contains("Chat") && !world.notifier.posted[1].body.contains("Secret"))
    }

    @Test func notWhileTheAppIsOpen() async {
        let phone = on([]), world = await world(phone), mirror = world.controller.mirror!
        await world.controller.setForeground(true)
        world.link.tell { $0.mirrorChange.posted = [notification("a")] }
        await eventually("in the list") { mirror.items.count == 1 }
        await aMoment()
        #expect(world.notifier.posted.isEmpty)
    }

    @Test func choicesForAnApp() async {
        let phone = on([notification("a"), notification("b", app: "Bank")]), world = await world(phone), mirror = world.controller.mirror!
        mirror.set(.listOnly, for: "Chat")
        mirror.set(.off, for: "Bank")
        #expect(mirror.items.map(\.id) == ["a"] && mirror.knownApps == ["Bank", "Chat"])
        world.link.tell { $0.mirrorChange.posted = [notification("c"), notification("d", app: "Bank"), notification("e", app: "Planner")] }
        await eventually("told") { world.notifier.posted.count == 1 }
        await aMoment()
        #expect(world.notifier.posted.map(\.identifier) == ["mirror-e"] && Set(mirror.items.map(\.id)) == ["a", "c", "e"])
        await eventually("kept") { (try? await world.store().value("mirrorApps")).flatMap { $0 } != nil }
        world.link.set(.unpaired)
        await eventually("gone with the pairing") { mirror.items.isEmpty && mirror.choices.isEmpty && !mirror.isEnabled }
    }

    @Test func olderPhones() async {
        let phone = Phone()
        phone.problem = LinkError.remote(.unsupported)
        let world = await world(phone)
        await eventually("old") { world.controller.mirror.needsUpdate }
    }

    @Test func icons() async {
        let phone = on([]), world = await world(phone), mirror = world.controller.mirror!
        phone.icon = UIGraphicsImageRenderer(size: CGSize(width: 16, height: 16)).pngData { UIColor.black.setFill(); $0.fill(CGRect(x: 0, y: 0, width: 16, height: 16)) }
        await mirror.loadIcon("id-Chat")
        await mirror.loadIcon("id-Chat")
        #expect(mirror.icons["id-Chat"] != nil && phone.pulls == 1)
        world.connect()
        await eventually("only for a session") { mirror.icons.isEmpty }
    }

    @Test func theNotificationOpensTheList() {
        #expect(NotificationResponse(action: "com.apple.UNNotificationDefaultActionIdentifier", thread: "mirror-x", identifier: "mirror-k", text: nil) == .openMirror)
    }

    @Test func counters() {
        let defaults = UserDefaults(suiteName: UUID().uuidString)!
        final class Box { var counts = LinkBytes.Counts() }
        let box = Box()
        let start = Date(timeIntervalSince1970: 1_800_000_000)
        box.counts.bluetooth = .init(sent: 10, received: 20)
        let log = TrafficLog(defaults: defaults, date: start, now: { box.counts })
        log.update()
        box.counts.bluetooth.sent = 15
        box.counts.network.received = 7
        log.update()
        log.update()
        #expect(log.total == .init(bluetooth: .init(sent: 15, received: 20), network: .init(sent: 0, received: 7)) && log.since == start)
        // Another process counts from zero again.
        box.counts = .init(bluetooth: .init(sent: 1, received: 0))
        let next = TrafficLog(defaults: defaults, date: start + 99, now: { box.counts })
        next.update()
        #expect(next.total.bluetooth == .init(sent: 16, received: 20) && next.since == start)
        next.reset(date: start + 100)
        next.update()
        #expect(next.total == .init() && next.since == start + 100)
    }
}
