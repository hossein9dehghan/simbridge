import Foundation
import SimBridgeProtocol
import SwiftUI
import Testing
@testable import SimBridge

@MainActor
private final class FakeActivityHost: ActivityHost {
    var isShown = false
    var isAllowed = true
    var onDismissed: () -> Void = {}
    private(set) var states: [CallState] = []
    private(set) var staleDates: [Date] = []
    private(set) var starts = 0
    private(set) var ends = 0

    func start(_ state: CallState, staleDate: Date) -> Bool {
        guard isAllowed else { return false }
        starts += 1
        isShown = true
        update(state, staleDate: staleDate)
        return true
    }
    func update(_ state: CallState, staleDate: Date) {
        states.append(state)
        staleDates.append(staleDate)
    }
    func end() {
        isShown = false
        ends += 1
    }
    func endNow() { if isShown { end() } }
    func swipeAway() {
        isShown = false
        onDismissed()
    }
}

private typealias CallState = CallActivityAttributes.ContentState

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct CallActivityTests {
    private let host = FakeActivityHost()
    private let phoneCall = CallState(place: .androidPhone, callID: "a", name: "Maya", phase: .connected)

    private func state(active: ActiveCall? = nil, phone: [ActiveCall] = [], showsNames: Bool = true, previous: CallState? = nil) -> CallState? {
        CallActivityCenter.state(active: active, phoneCalls: phone, phoneID: { _ in "a" }, route: .bluetooth, showsNames: showsNames, previous: previous)
    }

    @Test func aCallOfThisIPhoneSaysOnlyWhatCallKitDoesNot() throws {
        var call = ActiveCall(number: "+15550100", sim: .two, phase: .connected, connectedAt: .now, audio: .active(isHeard: true), soundRoute: .wifi)
        let shown = try #require(state(active: call, phone: [ActiveCall(number: "+15550111")]))
        #expect(shown.place == .thisPhone && shown.name.isEmpty && shown.connectedAt == nil)
        #expect(shown.sim == 2 && shown.route == .wifi && shown.sound == .here && shown.line == .carried)
        #expect(!shown.isEndable(isStale: false) && shown.timer(isStale: false) == nil)
        call.isLinkLost = true
        #expect(state(active: call)?.line == .broken)
        call = ActiveCall(number: "+15550100", phase: .connected, audio: .unavailable(.bluetooth))
        #expect(state(active: call)?.sound == .onAndroidPhone && state(active: call)?.needsAttention == true)
    }

    @Test func aCallPlacedHereThatThePhoneHasNotConfirmedIsNotShown() {
        let active = ActiveCall(number: "+15550100")
        #expect(CallActivityCenter.state(active: active, phoneCalls: [], phoneID: { _ in nil }, route: nil, showsNames: true, previous: nil) == nil)
    }

    @Test func aCallOfTheAndroidPhoneHasItsCallerTimerAndEnd() throws {
        let since = Date.now.addingTimeInterval(-60)
        let call = ActiveCall(number: "+15550100", sim: .one, phase: .connected, connectedAt: since)
        let shown = try #require(state(phone: [call]))
        #expect(shown.name == "+15550100" && shown.isNumber && shown.sim == 1)
        #expect(shown.timer(isStale: false) == since && shown.isEndable(isStale: false))
        // Not believed any more: neither a running clock nor a button.
        #expect(shown.timer(isStale: true) == nil && !shown.isEndable(isStale: true) && shown.line(isStale: true) == .searching)
        let hidden = try #require(state(phone: [call], showsNames: false))
        #expect(hidden.name.isEmpty && !hidden.isNumber)
    }

    @Test func hangingUpHereIsNotACallOfTheAndroidPhone() {
        let ending = ActiveCall(number: "+15550100", phase: .ending)
        #expect(state(phone: [ending]) == nil)
        #expect(state(phone: [ending], previous: phoneCall)?.phase == .ending)
        var failed = ending
        failed.endFailed = true
        #expect(state(phone: [failed])?.endFailed == true)
    }

    @Test func itStartsUpdatesAndEndsWithTheCall() {
        let center = CallActivityCenter(host: host)
        center.show(phoneCall, isWakeable: true)
        center.show(phoneCall, isWakeable: true)
        #expect(host.starts == 1 && host.states.count == 1)
        var held = phoneCall
        held.phase = .held
        center.show(held, isWakeable: true)
        #expect(host.states == [phoneCall, held])
        center.show(nil, isWakeable: true)
        #expect(!host.isShown && host.ends == 1 && center.shown == nil)
    }

    @Test func whatTheSystemRefusesInTheBackgroundStartsWhenTheAppIsOpen() {
        let center = CallActivityCenter(host: host)
        host.isAllowed = false
        center.show(phoneCall, isWakeable: true)
        #expect(center.shown == nil)
        host.isAllowed = true
        center.show(phoneCall, isWakeable: true)
        #expect(host.starts == 1 && center.shown == phoneCall)
    }

    @Test func swipedAwayItStaysAwayForThatCall() {
        let center = CallActivityCenter(host: host)
        center.show(phoneCall, isWakeable: true)
        host.swipeAway()
        var held = phoneCall
        held.phase = .held
        center.show(held, isWakeable: true)
        #expect(host.starts == 1)
        center.show(nil, isWakeable: true)
        center.show(phoneCall, isWakeable: true)
        #expect(host.starts == 2)
    }

    @Test func itIsTrustedForAShortTimeWhenNothingCanWakeTheApp() {
        let now = Date(timeIntervalSince1970: 1000)
        let center = CallActivityCenter(host: host, now: { now })
        center.show(phoneCall, isWakeable: true)
        center.show(phoneCall, isWakeable: false)
        #expect(host.staleDates == [now.addingTimeInterval(1800), now.addingTimeInterval(60)])
    }

    @Test func whatAnEarlierProcessLeftEndsUnlessTheCallLives() async {
        host.isShown = true
        let center = CallActivityCenter(host: host, timing: .init(adoption: .milliseconds(50)))
        center.show(nil, isWakeable: true)
        #expect(host.isShown)
        await eventually("ended") { !host.isShown }

        let other = FakeActivityHost()
        other.isShown = true
        let second = CallActivityCenter(host: other, timing: .init(adoption: .milliseconds(50)))
        second.show(phoneCall, isWakeable: true)
        try? await Task.sleep(for: .milliseconds(150))
        #expect(other.isShown && other.starts == 0 && other.states == [phoneCall])
    }

    @Test func noneIsLeftWhenTheAppIsEnded() {
        let center = CallActivityCenter(host: host)
        center.show(phoneCall, isWakeable: true)
        center.terminate()
        #expect(!host.isShown && center.shown == nil)
    }

    @Test func aCallAnsweredOnTheAndroidPhoneReachesTheActivityAndItsEndButtonReachesThePhone() async {
        let world = World()
        let model = world.model()
        let file = GlanceFile(directory: nil)
        let center = CallActivityCenter(host: host)
        let glances = Glances(model: model, feed: WidgetFeed(file: file, reload: {}), activities: center, showsPreviews: { true }, suggestionsChanged: {})
        world.controller.launch()
        glances.start()
        // Another test may start its own meanwhile.
        let end = PhoneCallControl.end
        world.connect()
        world.link.call(1, .ringing)
        await eventually("ringing") { !world.system.shown.isEmpty }
        await aMoment()
        #expect(host.starts == 0)
        world.link.call(2, .active)
        await eventually("shown") { host.states.last?.phase == .connected }
        #expect(host.states.last?.place == .androidPhone && host.states.last?.callID == "c")
        await end("c")
        await eventually("asked") { world.link.callRequests.contains("end c") }
        world.link.call(3, .ended)
        await eventually("ended") { !host.isShown }
    }
}

@MainActor
@Suite(.timeLimit(.minutes(2)))
final class WidgetFeedTests {
    private let directory = URL.temporaryDirectory.appending(path: UUID().uuidString)
    private var now = Date(timeIntervalSince1970: 1_800_000_000)
    private var reloads = 0
    private var file: GlanceFile { GlanceFile(directory: directory) }

    deinit { try? FileManager.default.removeItem(at: directory) }

    private func feed() -> WidgetFeed {
        WidgetFeed(
            file: file, timing: .init(change: .milliseconds(20), loss: .milliseconds(150), refresh: 1800), now: { [unowned self] in now },
            reload: { [unowned self] in reloads += 1 }
        )
    }

    private func input(_ isConnected: Bool = true, unread: Int = 1, isPaired: Bool? = true, text: String = "Hello") -> WidgetFeed.Input {
        let item = GlanceData.Item(
            id: UUID(uuidString: "00000000-0000-0000-0000-000000000001")!, name: "Maya", isNumber: false, text: text,
            date: Date(timeIntervalSince1970: 1_799_999_000), isOutgoing: false, isUnread: true
        )
        return .init(isPaired: isPaired, isConnected: isConnected, messages: .init(unread: unread, latest: item.date, items: [item], hidesContent: false))
    }

    @Test func theFileIsProtectedNotInBackupsAndErased() throws {
        let data = GlanceData(isConnected: true, since: now, checkedAt: now, unread: 0, items: [])
        #expect(file.write(data) && file.read() == data)
        let url = directory.appending(path: "glance.json")
        #expect(try directory.resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
        // The simulator does not report protection.
        if let protection = try FileManager.default.attributesOfItem(atPath: url.path)[.protectionKey] as? FileProtectionType {
            #expect(protection == .completeUntilFirstUserAuthentication)
        }
        #expect(file.erase() && file.read() == nil && !file.erase())
        #expect(!FileManager.default.fileExists(atPath: directory.path))
    }

    @Test func withoutTheContainerNothingHappens() async {
        let none = GlanceFile(directory: nil)
        #expect(!none.write(GlanceData(isConnected: true, since: now, checkedAt: now, unread: 0, items: [])) && none.read() == nil && !none.erase())
        let feed = WidgetFeed(file: none, timing: .init(change: .milliseconds(1)), reload: { [unowned self] in reloads += 1 })
        feed.update(input())
        await aMoment()
        feed.update(input(isPaired: false))
        feed.terminate()
        #expect(reloads == 0)
    }

    @Test func writesWhatChangedAndOnlyThat() async {
        let feed = feed()
        feed.update(input())
        await eventually("written") { self.file.read()?.unread == 1 }
        feed.update(input())
        await aMoment()
        #expect(reloads == 1)
        feed.update(input(unread: 2))
        feed.update(input(unread: 3))
        await eventually("changed") { self.file.read()?.unread == 3 }
        #expect(reloads == 2)
        // Another process reads the same file and has nothing to say.
        let next = self.feed()
        next.update(input(unread: 3))
        await aMoment()
        #expect(reloads == 2)
        now.addTimeInterval(1801)
        next.update(input(unread: 3))
        await eventually("refreshed") { self.file.read()?.checkedAt == self.now }
    }

    @Test func aShortLossIsNoNews() async {
        let feed = feed()
        feed.update(input())
        await eventually("written") { self.file.read()?.isConnected == true }
        feed.update(input(false))
        feed.update(input(true))
        try? await Task.sleep(for: .milliseconds(300))
        #expect(reloads == 1)
        now.addTimeInterval(60)
        feed.update(input(false))
        await eventually("lost") { self.file.read()?.isConnected == false }
        #expect(file.read()?.since == now)
    }

    @Test func unpairingErasesAtOnceAlsoWhatWaits() async {
        let feed = feed()
        feed.update(input())
        await eventually("written") { self.file.read() != nil }
        feed.update(input(unread: 9))
        feed.update(input(isPaired: false))
        #expect(file.read() == nil && reloads == 2)
        await aMoment()
        #expect(file.read() == nil)
    }

    @Test func beforeTheFirstUnlockNothingIsWrittenOrErased() async {
        let feed = feed()
        feed.update(input())
        await eventually("written") { self.file.read() != nil }
        feed.update(input(false, unread: 0, isPaired: nil))
        await aMoment()
        #expect(file.read()?.unread == 1 && reloads == 1)
    }

    @Test func whatTheListHasNotReadYetStaysAsItWas() async {
        let feed = feed()
        feed.update(input())
        await eventually("written") { self.file.read() != nil }
        feed.update(.init(isPaired: true, isConnected: false, messages: nil))
        await eventually("lost") { self.file.read()?.isConnected == false }
        #expect(file.read()?.items.first?.name == "Maya")
    }

    @Test func anEndedAppDoesNotClaimToBeConnected() async {
        let feed = feed()
        feed.update(input())
        await eventually("written") { self.file.read() != nil }
        feed.terminate()
        #expect(file.read()?.isConnected == false)
    }

    @Test func anOldClaimIsNotBelieved() {
        let data = GlanceData(isConnected: true, since: now, checkedAt: now, unread: 0, items: [])
        #expect(data.line(at: now.addingTimeInterval(60)) == .carried)
        #expect(data.line(at: now.addingTimeInterval(GlanceData.trust + 1)) == .searching)
    }

    @Test func withoutPreviewsNeitherNamesNorTextsLeaveTheApp() {
        func thread(_ name: String, _ minutes: Double, pinned: Bool = false) -> MessageThread {
            MessageThread(
                contact: nil, address: name, lastMessage: Message(text: "line one\nline two", date: now.addingTimeInterval(-minutes * 60), direction: .incoming),
                unreadCount: 1, isPinned: pinned
            )
        }
        let threads = [thread("Old", 60, pinned: true), thread("+15550100", 1), thread("b", 2), thread("c", 3)]
        let shown = WidgetFeed.Input.Messages(threads, unread: 4, showsPreviews: true)
        #expect(shown.items.map(\.name) == ["+15550100", "b", "c"])
        #expect(shown.items.first?.text == "line one line two" && shown.items.first?.isNumber == true)
        let hidden = WidgetFeed.Input.Messages(threads, unread: 4, showsPreviews: false)
        #expect(hidden.items.isEmpty && hidden.unread == 4 && hidden.hidesContent)
    }

    @Test func theModelReachesTheFileAndUnpairingErasesIt() async {
        let world = World()
        let model = world.model()
        let glances = Glances(
            model: model, feed: feed(), activities: CallActivityCenter(host: FakeActivityHost()), showsPreviews: { true }, suggestionsChanged: {}
        )
        world.controller.launch()
        glances.start()
        world.connect()
        world.link.deliverSMS(1, id: 1, from: "+15550100", "Hello")
        await eventually("written") { self.file.read()?.items.first?.text == "Hello" }
        #expect(file.read()?.isConnected == true && file.read()?.unread == 1)
        #expect(await model.unpair())
        await eventually("erased") { self.file.read() == nil }
    }

    @Test func linksLeadOnlyWhereTheyShould() {
        let id = UUID()
        for link in [GlanceLink.messages, .calls, .thread(id)] { #expect(GlanceLink(link.url) == link) }
        for text in ["https://messages", "dev-simbridge-glance://thread/x", "dev-simbridge-glance://other", "simbridge://messages"] {
            #expect(GlanceLink(URL(string: text)!) == nil)
        }
    }
}

/// Every state, language and appearance is drawn once, so that a crash or an empty picture shows. With `SB_GLANCE_PICTURES` (a folder)
/// in the environment the pictures are kept, to look at them.
@MainActor
struct GlancePictureTests {
    private static let now = Date(timeIntervalSince1970: 1_800_000_000)

    private func data(_ isPersian: Bool, connected: Bool = true, hidden: Bool = false) -> GlanceData {
        let names = isPersian ? ["مریم احمدی", "+98 912 555 0132", "بانک"] : ["Maya Chen", "+44 7700 900123", "Harbor Bank"]
        let texts = isPersian ? ["ساعت هفت جلوی در می‌بینمت، دیر نکن.", "ممنون", "واریز به حساب شما انجام شد."] : ["See you at seven in front of the door, don’t be late.", "Thanks", "A payment has arrived."]
        let items = zip(names, texts).enumerated().map { index, pair in
            GlanceData.Item(
                id: UUID(), name: pair.0, isNumber: index == 1, text: pair.1, date: Self.now.addingTimeInterval(Double(-index) * 40_000),
                isOutgoing: index == 1, isUnread: index == 0
            )
        }
        return GlanceData(isConnected: connected, since: Self.now, checkedAt: Self.now, unread: 2, latest: Self.now, items: hidden ? [] : items, hidesContent: hidden)
    }

    private func draw(_ name: String, _ view: some View, width: CGFloat, height: CGFloat?) throws {
        for (language, locale) in [("en", "en_US"), ("fa", "fa_IR")] {
            for scheme in [ColorScheme.light, .dark] {
                for size in [DynamicTypeSize.large, .accessibility2] {
                    let framed = view
                        .frame(width: width, height: height)
                        .background(Palette.background)
                        .environment(\.locale, Locale(identifier: locale))
                        .environment(\.layoutDirection, language == "fa" ? .rightToLeft : .leftToRight)
                        .environment(\.colorScheme, scheme)
                        .environment(\.dynamicTypeSize, size)
                    let renderer = ImageRenderer(content: framed)
                    renderer.scale = 2
                    let image = try #require(renderer.uiImage)
                    #expect(image.size.width == width && image.size.height > 20)
                    guard let folder = ProcessInfo.processInfo.environment["SB_GLANCE_PICTURES"] else { continue }
                    try? FileManager.default.createDirectory(atPath: folder, withIntermediateDirectories: true)
                    let file = "\(folder)/\(name)-\(language)-\(scheme == .dark ? "dark" : "light")-\(size == .large ? "l" : "xl").png"
                    try image.pngData()?.write(to: URL(filePath: file))
                }
            }
        }
    }

    @Test(arguments: [false, true]) func widgets(isPersian: Bool) throws {
        let tag = isPersian ? "faText" : "enText"
        for (state, data, now) in [
            ("connected", data(isPersian), Self.now), ("lost", data(isPersian, connected: false), Self.now),
            ("old", data(isPersian), Self.now.addingTimeInterval(4 * 3600)), ("hidden", data(isPersian, hidden: true), Self.now),
        ] {
            try draw("small-\(state)-\(tag)", SmallGlance(data: data, now: now).padding(16), width: 158, height: 158)
            try draw("medium-\(state)-\(tag)", MediumGlance(data: data, now: now).padding(16), width: 338, height: 158)
            try draw("rect-\(state)-\(tag)", RectangularGlance(data: data, now: now), width: 160, height: 72)
            try draw("circle-\(state)-\(tag)", CircularGlance(data: data, now: now), width: 72, height: 72)
        }
        try draw("empty", EmptyGlance().padding(16), width: 158, height: 158)
    }

    @Test func calls() throws {
        let since = Date.now.addingTimeInterval(-83)
        let states: [(String, CallState, Bool)] = [
            ("phone", CallState(place: .androidPhone, callID: "a", name: "Maya Chen", sim: 1, phase: .connected, connectedAt: since), false),
            ("phoneNumber", CallState(place: .androidPhone, callID: "a", name: "+44 7700 900123", isNumber: true, sim: 2, phase: .ringing), false),
            ("phoneLost", CallState(place: .androidPhone, callID: "a", name: "مریم", sim: 1, phase: .connected, connectedAt: since, isLinkLost: true), false),
            ("phoneStale", CallState(place: .androidPhone, callID: "a", name: "Maya", sim: 1, phase: .connected, connectedAt: since), true),
            ("here", CallState(place: .thisPhone, callID: "a", sim: 1, phase: .connected, sound: .here, route: .bluetooth), false),
            ("hereLost", CallState(place: .thisPhone, callID: "a", sim: 2, phase: .connected, isLinkLost: true, sound: .here), false),
            ("hereNoSound", CallState(place: .thisPhone, callID: "a", sim: 2, phase: .connected, sound: .onAndroidPhone), false),
        ]
        for (name, state, isStale) in states {
            try draw("lock-\(name)", LockScreenCall(state: state, isStale: isStale), width: 360, height: nil)
            let island = HStack(spacing: 24) {
                IslandMark(state: state, isStale: isStale, height: 12)
                IslandCompactTrailing(state: state, isStale: isStale)
                IslandMinimal(state: state, isStale: isStale)
                IslandBottom(state: state, isStale: isStale)
            }
            try draw("island-\(name)", island.padding(10).background(.black), width: 420, height: nil)
        }
    }
}
