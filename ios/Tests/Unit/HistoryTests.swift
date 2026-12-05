import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct HistoryTests {
    private func file() -> URL { URL.temporaryDirectory.appending(path: UUID().uuidString).appending(path: "connection.json") }

    @Test func keptOnDiskAndBounded() async throws {
        let file = file()
        let history = ConnectionHistory(file: file)
        for n in 0..<350 { await history.add(.woken(n)) }
        let all = await history.all()
        #expect(all.count == 300 && all.first?.kind == .woken(50) && all.last?.kind == .woken(349))
        // The next launch.
        let next = ConnectionHistory(file: file)
        await next.add(.restored)
        #expect(await next.all().map(\.kind).suffix(2) == [.woken(349), .restored])
        #expect(await next.all().count == 300)
        let values = try FileManager.default.attributesOfItem(atPath: file.path)
        // The simulator does not report protection; a device does.
        if let protection = values[.protectionKey] as? FileProtectionType { #expect(protection == .completeUntilFirstUserAuthentication) }
        #expect(try file.deletingLastPathComponent().resourceValues(forKeys: [.isExcludedFromBackupKey]).isExcludedFromBackup == true)
        #expect(try file.resourceValues(forKeys: [.fileSizeKey]).fileSize ?? 0 < 60_000)
        await next.clear()
        #expect(await ConnectionHistory(file: file).all().isEmpty)
    }

    @Test func aBrokenFileIsNoProblem() async throws {
        let file = file()
        try FileManager.default.createDirectory(at: file.deletingLastPathComponent(), withIntermediateDirectories: true)
        try Data("no json".utf8).write(to: file)
        let history = ConnectionHistory(file: file)
        await history.add(.bluetoothOn)
        #expect(await history.all().map(\.kind) == [.bluetoothOn])
        #expect(await ConnectionHistory(file: file).all().count == 1)
    }

    @Test func everyEventOfTheLinkIsWritten() async {
        let world = World()
        world.controller.launch()
        let events: [LinkHistoryEvent] = [
            .bluetoothOn, .connected, .sessionOpened(.ble), .soundOpened(.ble), .soundClosed(.ble), .soundMoved(.tcp, .otherWeak), .messagesMoved(.ble), .checked(.ble, answered: false),
            .sessionClosed(.ble, .unresponsive), .disconnected(.timeout), .restored, .woken(after: .seconds(5340)), .sessionOpened(.tcp),
            .sessionClosed(.tcp, .idleTimeout), .bluetoothOff,
        ]
        for event in events { world.link.happened.yield(event) }
        await eventually("written") { await world.controller.history.all().count == events.count }
        #expect(await world.controller.history.all().map(\.kind.code) == [
            "bluetooth on", "bluetooth connected", "session open, bluetooth", "sound open, bluetooth", "sound closed, bluetooth",
            "sound moved to wifi, otherWeak", "messages moved to bluetooth",
            "checked bluetooth, no answer", "session closed, bluetooth, unresponsive", "bluetooth disconnected, timeout", "restored by iOS",
            "woken after 5340 s", "session open, wifi", "session closed, wifi, idleTimeout", "bluetooth off",
        ])
    }

    /// A whole life of the app: nothing of the calls, texts and people is in it.
    @Test func nothingPrivate() async throws {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.connect(.bluetooth)
        world.link.deliverSMS(1, id: 1, from: "+15550100", "secret text")
        await eventually("stored") { world.link.acknowledged == [1] }
        world.link.call(1, .ringing)
        await eventually("rings") { world.system.ids.count == 1 }
        model.setConnectionMode(.bluetoothOnly)
        await world.controller.setForeground(true)
        await world.controller.setForeground(true)
        await world.controller.setForeground(false)
        await eventually("mode") { await world.controller.history.all().count >= 3 }
        let text = await world.controller.history.text(app: "0.1.0", system: "26.0")
        #expect(text.hasPrefix("Connection history, app 0.1.0, iOS 26.0\n") && text.contains("app foreground") && text.contains("mode bluetoothOnly"))
        #expect(text.components(separatedBy: "app foreground").count == 2)
        for secret in ["5550100", "secret", "text\n", "c "] where secret != "c " { #expect(!text.contains(secret)) }
        // Unpairing forgets it.
        #expect(await model.unpair())
        #expect(await world.controller.history.all().isEmpty)
    }

    @Test func everyWakeAsksThePhone() async {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.connect(.bluetooth)
        await eventually("connected") { model.connection == .connected }
        world.link.deliverSMS(1, id: 1, from: "+15550100", "x")
        await eventually("stored") { world.link.acknowledged == [1] }
        let thread = try? await world.store().onlyThread()?.id
        await model.handle(.markRead(thread ?? UUID()))
        await eventually("notification action") { world.link.verifications == 1 }
        await model.handle(.reply(thread ?? UUID(), "y"))
        await eventually("reply") { world.link.verifications == 2 }
        model.placeCallFromRecents(nil)
        await eventually("call intent") { world.link.verifications == 3 }
    }

    @Test func licenceTextsAreInTheApp() throws {
        #expect(try #require(LicencesView.text(LicencesView.components[0])).contains("Redistribution and use in source and binary forms"))
        #expect(try #require(LicencesView.text(LicencesView.components[1])).contains("Runtime Library Exception"))
        #expect(LicencesView.components.count == 2)
    }

    @Test(arguments: [true, false]) func theRefreshTask(isConnected: Bool) async {
        let world = World()
        world.controller.launch()
        world.link.refreshes = {
            if isConnected { world.connect(.bluetooth) }
            return isConnected
        }
        await world.controller.backgroundRefresh()
        #expect(await world.controller.history.all().last?.kind == .refresh(connected: isConnected))
        if isConnected { await eventually("catches up") { !world.link.historyRequests.isEmpty } }
    }
}
