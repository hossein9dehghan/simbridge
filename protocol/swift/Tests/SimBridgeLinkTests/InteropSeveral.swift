import Foundation
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// An iPhone and an iPad paired with the same Android phone (transport.md, "Session rules": everything is kept per `S_I`).
@Suite("Interop, two devices", .serialized, .enabled(if: KotlinPhone.isEnabled), .timeLimit(.minutes(2)))
struct SeveralDevicesInteropTests {
    /// The apps of the test before: left running, they would knock on whatever listens on their phone's port now.
    nonisolated(unsafe) private static var running: [App] = []

    private func both(options: [String] = []) async throws -> (KotlinPhone, App, App) {
        for app in Self.running { await app.client.stop() }
        Self.running = []
        let phone = try await KotlinPhone(options: options)
        let iPhone = try await App.paired(with: phone)
        let iPad = App()
        iPad.browser.show([phone.service()])
        try await iPad.client.start()
        // A code of its own: the first one is used up.
        try await iPad.client.pair(with: phone.newURL())
        await iPad.reaches(.connected(.tcp))
        Self.running = [iPhone, iPad]
        return (phone, iPhone, iPad)
    }

    private func ask(_ app: App, _ fill: (inout SBEnvelope) -> Void) async throws {
        var envelope = SBEnvelope()
        fill(&envelope)
        _ = try await app.client.request(envelope)
    }

    /// The second pairing takes nothing from the first.
    @Test func pairingTheSecond() async throws {
        let (phone, iPhone, iPad) = try await both()
        #expect(phone.lines("EVENT paired").count == 2)
        #expect(await phone.status() == "STATUS sessions=2 paired=2")
        #expect(await iPhone.client.state.phase == .connected(.tcp))
        await soon { iPad.sims.count == 1 && iPad.deviceStatuses.count == 1 }
        // Both hear of the phone's changes.
        phone.command("battery 7")
        await soon { iPhone.deviceStatuses.last?.batteryPercent == 7 && iPad.deviceStatuses.last?.batteryPercent == 7 }
        _ = try await iPhone.history()
        _ = try await iPad.history()
    }

    /// Each gets every text, also one that came while it was away, and is told about its own only.
    @Test func texts() async throws {
        let (phone, iPhone, iPad) = try await both()
        phone.command("sms For both")
        await soon { iPhone.received.map(\.body) == ["For both"] && iPad.received.map(\.body) == ["For both"] }

        let iPadLater = await iPad.relaunched()
        Self.running.append(iPadLater)
        await soon("one away") { await phone.status() == "STATUS sessions=1 paired=2" }
        phone.command("sms While away")
        await soon { iPhone.received.map(\.body) == ["For both", "While away"] }
        iPadLater.browser.show([phone.service()])
        try await iPadLater.client.start()
        await iPadLater.reaches(.connected(.tcp))
        // "For both" may come again: its Ack may have been under way when the app ended (transport.md allows a repeat).
        await soon { iPadLater.received.map(\.body).filter { $0 != "For both" } == ["While away"] }

        _ = try await iPadLater.client.request(iPadLater.sms("from-ipad", "Hello"))
        await soon("sent") { iPadLater.states(of: "from-ipad").contains(.sent) }
        #expect(iPhone.statuses.isEmpty, "what one device sends is not the other's")
        #expect(await phone.status() == "STATUS sessions=2 paired=2")
    }

    /// Both ring; one answers; both see the same call, and either can end it.
    @Test func calls() async throws {
        let (phone, iPhone, iPad) = try await both()
        phone.command("ring 1")
        await soon { iPhone.calls == [.ringing] && iPad.calls == [.ringing] }
        let id = try #require(iPad.envelopes.compactMap { if case .callState(let call) = $0.payload { call.callID } else { nil } }.last)
        try await ask(iPad) { $0.answerCall.callID = id }
        await soon { iPhone.calls.last == .active && iPad.calls.last == .active }
        try await ask(iPhone) { $0.endCall.callID = id }
        await soon { iPhone.calls.last == .ended && iPad.calls.last == .ended }
        #expect(iPhone.calls == iPad.calls)

        // Placed on one, seen on the other.
        try await ask(iPhone) {
            $0.placeCall.address = "+15550123"
            $0.placeCall.clientCallID = "placed-on-iphone"
            $0.placeCall.subscriptionID = 1
        }
        await soon { iPad.calls.count > 3 }
        #expect(iPad.calls[3...].allSatisfy { $0 != .ringing }, "no second device rings for it")
    }

    /// Unpairing one leaves the other as it was, whoever does it.
    @Test func unpairingOne() async throws {
        let (phone, iPhone, iPad) = try await both()
        try await iPad.client.unpair()
        await soon("one left") { await phone.status() == "STATUS sessions=1 paired=1" }
        #expect(await iPad.client.state.phase == .unpaired)
        phone.command("sms Still here")
        await soon { iPhone.received.map(\.body) == ["Still here"] }
        #expect(iPad.received.isEmpty)
        // And again, with a new code.
        try await iPad.client.pair(with: phone.newURL())
        await iPad.reaches(.connected(.tcp))
        #expect(await phone.status() == "STATUS sessions=2 paired=2")
    }

    // MARK: - several.md

    private func code(_ app: App, _ fill: (inout SBEnvelope) -> Void) async -> SBError.Code? {
        var envelope = SBEnvelope()
        fill(&envelope)
        do {
            _ = try await app.client.request(envelope)
            return nil
        } catch LinkError.remote(let code) {
            return code
        } catch {
            return .internal
        }
    }

    private func last(_ app: App) -> SBCallState? {
        app.envelopes.compactMap { if case .callState(let call) = $0.payload { call } else { nil } }.last
    }

    /// Both answer at once: the first has the call, and the other is told so before its own answer.
    @Test func bothAnswerAtOnce() async throws {
        let (phone, iPhone, iPad) = try await both()
        phone.command("ring 1")
        await soon { iPhone.calls == [.ringing] && iPad.calls == [.ringing] }
        let id = try #require(last(iPad)?.callID)
        #expect(last(iPad)?.owner == SBCallState.Owner.none && last(iPhone)?.owner == SBCallState.Owner.none)
        async let first = code(iPhone) { $0.answerCall.callID = id }
        async let second = code(iPad) { $0.answerCall.callID = id }
        let answers = await [first, second]
        #expect(answers.filter { $0 == nil }.count == 1 && answers.contains(.busy))
        let (winner, loser) = answers[0] == nil ? (iPhone, iPad) : (iPad, iPhone)
        await soon { winner.calls.last == .active && loser.calls.last == .active }
        #expect(last(winner)?.owner == .you && last(loser)?.owner == .other)
        #expect(phone.lines("PHONE answer").count == 1)
        // Only the one that has it changes it; either hangs up.
        #expect(await code(loser) { $0.setMuted.callID = id; $0.setMuted.muted = true } == .busy)
        #expect(await code(loser) { $0.moveCall.callID = id; $0.moveCall.target = .phone } == .busy)
        #expect(await code(winner) { $0.setMuted.callID = id; $0.setMuted.muted = true } == nil)
        #expect(await code(loser) { $0.endCall.callID = id } == nil)
        await soon { winner.calls.last == .ended && loser.calls.last == .ended }
    }

    /// Continue Here on the other device: the first is told that it lost the call, which goes on.
    @Test func continueHereOnTheOther() async throws {
        let (phone, iPhone, iPad) = try await both()
        phone.command("ring 1")
        await soon { iPhone.calls == [.ringing] && iPad.calls == [.ringing] }
        let id = try #require(last(iPad)?.callID)
        #expect(await code(iPad) { $0.answerCall.callID = id } == nil)
        await soon { last(iPad)?.state == .active && last(iPad)?.owner == .you }
        #expect(await code(iPhone) { $0.moveCall.callID = id; $0.moveCall.target = .remote } == nil)
        await soon { last(iPad)?.owner == .other && last(iPhone)?.owner == .you }
        #expect(last(iPad)?.state == .active && !(last(iPad)?.onPhone ?? true))
        #expect(phone.lines("PHONE end").isEmpty, "the call was never touched")
        #expect(await code(iPhone) { $0.endCall.callID = id } == nil)
        await soon { iPad.calls.last == .ended }
    }

    /// A text sent from one device appears on the other at once; a conversation read on one is read on the other.
    @Test func sentAndReadElsewhere() async throws {
        let (phone, iPhone, iPad) = try await both(options: ["--sync"])
        for app in [iPhone, iPad] { #expect(await code(app) { $0.elsewhereRequest = SBElsewhereRequest() } == nil) }
        _ = try await iPad.client.request(iPad.sms("from-ipad", "Seen everywhere"))
        await soon("sent") { iPad.states(of: "from-ipad").contains(.sent) }
        let news = { (app: App) in app.envelopes.compactMap { if case .elsewhere(let news) = $0.payload { news } else { nil } } }
        await soon("on the iPhone") { news(iPhone).contains { $0.hasSent && $0.sent.body == "Seen everywhere" && $0.sent.box == .sent } }
        #expect(news(iPad).isEmpty, "not to the one that sent it")

        phone.command("sms For both")
        await soon { iPhone.received.map(\.body) == ["For both"] && iPad.received.map(\.body) == ["For both"] }
        let sms = try #require(iPhone.received.first)
        _ = await code(iPhone) {
            $0.markThreadRead.threadID = sms.threadID
            $0.markThreadRead.sms.id = sms.id
            $0.markThreadRead.sms.dateMs = sms.dateMs
        }
        await soon("read on the iPad") { news(iPad).contains { $0.hasRead && $0.read.threadID == sms.threadID && $0.read.sms.id == sms.id } }
    }

    /// A shared switch: the latest wins, and every device is told.
    @Test func sharedSwitches() async throws {
        let (phone, iPhone, iPad) = try await both(options: ["--sync"])
        /// A session may be replaced in the first moments after pairing: then this asks again on the next one.
        func steady(_ app: App, _ fill: (inout SBEnvelope) -> Void) async -> SBError.Code? {
            var envelope = SBEnvelope()
            fill(&envelope)
            for _ in 0..<5 {
                await app.reaches(.connected(.tcp))
                do {
                    _ = try await app.client.request(envelope)
                    return nil
                } catch LinkError.remote(let code) {
                    return code
                } catch {}
            }
            return .internal
        }
        for app in [iPhone, iPad] { #expect(await steady(app) { $0.controlRequest.action = .get } == nil) }
        #expect(await steady(iPhone) { $0.controlRequest.action = .set; $0.controlRequest.control = .soundMode; $0.controlRequest.value = 1 } == nil)
        let told = { (app: App) in app.envelopes.compactMap { if case .controlState(let state) = $0.payload, $0.inReplyTo == 0 { state } else { nil } } }
        await soon("the iPad hears of it") { told(iPad).last?.items.first { $0.control == .soundMode }.map { $0.working || $0.value == 1 } == true }
        try await Task.sleep(for: .milliseconds(1_200))
        #expect(await steady(iPad) { $0.controlRequest.action = .set; $0.controlRequest.control = .soundMode; $0.controlRequest.value = 2 } == nil)
        await soon("the latest, everywhere") {
            [iPhone, iPad].allSatisfy { told($0).last?.items.first { $0.control == .soundMode }?.value == 2 }
        }
        // Its process ends with the last reference to it.
        withExtendedLifetime(phone) {}
    }
}
