import Foundation
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// Call control against the real Kotlin side with invented calls, over TCP (calls.md).
@Suite("Interop calls", .serialized, .enabled(if: KotlinPhone.isEnabled), .timeLimit(.minutes(2)))
struct CallInteropTests {
    /// What the app knows of the calls: the newest state of each, and the order of everything that counted.
    private struct View {
        var log: [SBCallState] = []
        var ended: [String] = []
        var snapshots = 0
        var firstIsSnapshot: Set<UInt64> = []
        var started: Set<UInt64> = []
    }

    private func view(_ app: App) -> View {
        var tracker = CallTracker(), view = View()
        for message in app.incoming {
            switch message.envelope.payload {
            case .callState(let state):
                view.started.insert(message.session)
                if tracker.apply(state, on: message.session) { view.log.append(state) }
            case .callSnapshot(let snapshot):
                if view.started.insert(message.session).inserted { view.firstIsSnapshot.insert(message.session) }
                view.snapshots += 1
                let result = tracker.apply(snapshot, on: message.session)
                view.ended += result.ended
                view.log += result.updated
            default: break
            }
        }
        return view
    }

    private func states(_ app: App, _ id: String) -> [SBCallState.State] { view(app).log.filter { $0.callID == id }.map(\.state) }

    private func ask(_ app: App, _ fill: (inout SBEnvelope) -> Void) async -> SBError.Code? {
        var envelope = SBEnvelope()
        fill(&envelope)
        do {
            let reply = try await app.client.request(envelope)
            if case .ack = reply.payload { return nil }
            return .UNRECOGNIZED(-1)
        } catch LinkError.remote(let code) {
            return code
        } catch {
            return .UNRECOGNIZED(-2)
        }
    }

    private func place(_ app: App, _ number: String, _ id: String) async -> SBError.Code? {
        await ask(app) {
            $0.placeCall.address = number
            $0.placeCall.clientCallID = id
            $0.placeCall.subscriptionID = 1
        }
    }

    private func start() async throws -> (KotlinPhone, App) {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        await soon("snapshot") { self.view(app).snapshots == 1 }
        return (phone, app)
    }

    private func ring(_ phone: KotlinPhone, _ app: App, _ arguments: String = "1") async -> String {
        let before = view(app).log.count
        phone.command("ring \(arguments)")
        await soon("ring") { self.view(app).log.count > before }
        return view(app).log.last!.callID
    }

    @Test func incomingAnswerAndRemoteHangUp() async throws {
        let (phone, app) = try await start()
        let id = await ring(phone, app)
        #expect(view(app).log.last?.address == "+15550100" && view(app).log.last?.incoming == true)
        #expect(await ask(app) { $0.answerCall.callID = id } == nil)
        await soon { self.states(app, id).last == .active }
        // Safe to repeat or refused, never harmful.
        _ = await ask(app) { $0.answerCall.callID = id }
        phone.command("hold")
        await soon { self.states(app, id).last == .holding }
        phone.command("unhold")
        await soon { self.states(app, id).last == .active }
        phone.command("hangup")
        await soon { self.states(app, id).last == .ended }
        // The second RINGING is this app's claim (several.md), before Android answered.
        #expect(states(app, id) == [.ringing, .ringing, .active, .holding, .active, .ended])
        #expect(view(app).log.filter { $0.callID == id }.map(\.owner) == [.none, .you, .you, .you, .you, .you])
        #expect(view(app).log.last?.endReason == .remote)
        #expect(await ask(app) { $0.endCall.callID = id } == .notFound)
        #expect(await ask(app) { $0.answerCall.callID = "nobody" } == .notFound)
    }

    @Test func rejectAndHangUpBeforeTheAnswer() async throws {
        let (phone, app) = try await start()
        let first = await ring(phone, app, "2 withheld")
        #expect(view(app).log.last?.address == "" && view(app).log.last?.subscriptionID == 2)
        #expect(await ask(app) { $0.rejectCall.callID = first } == nil)
        await soon { self.states(app, first).last == .ended }
        let second = await ring(phone, app)
        phone.command("hangup")
        await soon { self.states(app, second).last == .ended }
        print("INTEROP reject reason \(view(app).log.first { $0.callID == first && $0.state == .ended }!.endReason), missed reason \(view(app).log.last!.endReason)")
    }

    @Test func answeredOnThePhone() async throws {
        let (phone, app) = try await start()
        let id = await ring(phone, app)
        phone.command("answer")
        await soon { self.states(app, id).last == .active }
        #expect(await ask(app) { $0.endCall.callID = id } == nil)
        await soon { self.states(app, id).last == .ended }
    }

    @Test func placing() async throws {
        let (phone, app) = try await start()
        let client = UUID().uuidString
        #expect(await place(app, "5550100", client) == nil)
        await soon { self.view(app).log.last?.state == .active }
        #expect(await place(app, "5550100", client) == nil, "a repeat")
        let call = view(app).log[0]
        #expect(call.clientCallID == client && !call.incoming && call.state == .dialing)
        #expect(phone.lines("PHONE place").count == 1)
        #expect(await ask(app) { $0.setMuted.callID = call.callID; $0.setMuted.muted = true } == nil)
        #expect(await ask(app) { $0.sendDtmf.callID = call.callID; $0.sendDtmf.digits = "5" } == nil)
        await phone.wait("PHONE muted")
        await phone.wait("PHONE tone")
        #expect(await place(app, "5550100", UUID().uuidString) == .busy)
        #expect(await ask(app) { $0.endCall.callID = call.callID } == nil)
        await soon { self.states(app, call.callID).last == .ended }
    }

    @Test func placingThatFails() async throws {
        let (phone, app) = try await start()
        let client = UUID().uuidString
        #expect(await place(app, "555019898", client) == nil)
        await soon { self.view(app).log.last?.state == .ended }
        #expect(view(app).log.map(\.state) == [.dialing, .ended] && view(app).log.last?.endReason == .failed)
        #expect(view(app).log.last?.clientCallID == client)
        for number in ["112", "110", "*100#", "**21*5550100#"] { #expect(await place(app, number, UUID().uuidString) == .invalidArgument) }
        // No CallState at all: the app gives up after 10 s.
        #expect(await place(app, "555019899", UUID().uuidString) == nil)
        try await Task.sleep(for: .seconds(1))
        #expect(view(app).log.count == 2 && phone.lines("PHONE place").count == 2)
    }

    @Test func secondCall() async throws {
        let (phone, app) = try await start()
        let first = await ring(phone, app)
        #expect(await ask(app) { $0.answerCall.callID = first } == nil)
        await soon { self.states(app, first).last == .active }
        let second = await ring(phone, app, "1 +15550199")
        #expect(second != first)
        #expect(await ask(app) { $0.answerCall.callID = second } == .busy)
        #expect(await ask(app) { $0.rejectCall.callID = second } == nil)
        await soon { self.states(app, second).last == .ended }
        #expect(states(app, first).last == .active)
        // End and accept: the second one after the first.
        let third = await ring(phone, app, "1 +15550199")
        #expect(await ask(app) { $0.endCall.callID = first } == nil)
        await soon { self.states(app, first).last == .ended }
        var code = await ask(app) { $0.answerCall.callID = third }
        while code == .internal { code = await ask(app) { $0.answerCall.callID = third } }
        #expect(code == nil)
        await soon { self.states(app, third).last == .active }
    }

    @Test func holdSwapAndEnd() async throws {
        let (phone, app) = try await start()
        func hold(_ id: String, _ held: Bool) async -> SBError.Code? { await ask(app) { $0.holdCall.callID = id; $0.holdCall.held = held } }
        func last(_ id: String) -> SBCallState? { view(app).log.last { $0.callID == id } }
        let first = await ring(phone, app)
        #expect(last(first)?.hold == .notNow)
        #expect(await ask(app) { $0.answerCall.callID = first } == nil)
        await soon { last(first)?.state == .active && last(first)?.hold == .ready }
        #expect(await hold(first, true) == nil)
        await soon { last(first)?.state == .holding }
        #expect(await hold(first, false) == nil)
        await soon { last(first)?.state == .active }
        // A second one: the first goes on hold for it.
        let second = await ring(phone, app, "1 +15550199")
        await soon { last(second)?.hold == .ready }
        #expect(await ask(app) { $0.answerCall.callID = second; $0.answerCall.holdOthers = true } == nil)
        await soon { last(first)?.state == .holding && last(second)?.state == .active }
        #expect(await ask(app) { $0.sendDtmf.callID = first; $0.sendDtmf.digits = "5" } == .invalidArgument)
        #expect(await hold(second, true) == .busy)
        #expect(await hold(first, false) == nil)
        await soon { last(first)?.state == .active && last(second)?.state == .holding }
        // Both are in a snapshot, each with what can be done with it.
        let snapshots = view(app).snapshots
        phone.command("drop")
        await soon("snapshot") { self.view(app).snapshots == snapshots + 1 }
        // Ended here: the phone takes the other one back. Ended far away: it does not.
        #expect(await ask(app) { $0.endCall.callID = first } == nil)
        await soon { last(first)?.state == .ended && last(second)?.state == .active }
        #expect(await hold(second, true) == nil)
        await soon { last(second)?.state == .holding }
        phone.command("hangup")
        await soon { last(second)?.state == .ended }
        #expect(phone.lines("PHONE hold").count == 2 && phone.lines("PHONE unhold").count == 2)
    }

    @Test func withoutFullControlNothingIsHeld() async throws {
        let (phone, app) = try await start()
        phone.command("calls public")
        await phone.wait("CALLS")
        let first = await ring(phone, app)
        #expect(await ask(app) { $0.answerCall.callID = first } == nil)
        await soon { self.view(app).log.last?.state == .active }
        #expect(view(app).log.last?.hold == .notAvailable)
        #expect(await ask(app) { $0.holdCall.callID = first; $0.holdCall.held = true } == .permissionDenied)
        phone.command("hangup")
        await soon { self.states(app, first).last == .ended }
    }

    @Test func snapshotAfterReconnect() async throws {
        let (phone, app) = try await start()
        let gone = await ring(phone, app)
        // Not while it listens: what changes meanwhile comes with the snapshot.
        let snapshots = view(app).snapshots
        phone.command("drop")
        phone.command("decline")
        phone.command("ring 2 +15550177")
        await soon("second snapshot") { self.view(app).snapshots == snapshots + 1 }
        await soon { self.states(app, gone).last == .ended || self.view(app).ended == [gone] }
        await soon { self.view(app).log.contains { $0.address == "+15550177" && $0.state == .ringing } }
        #expect(view(app).firstIsSnapshot == view(app).started, "before any CallState, on every session")
        phone.command("drop")
        await soon("third snapshot") { self.view(app).snapshots == snapshots + 2 }
        #expect(view(app).log.filter { $0.address == "+15550177" }.count == 1, "no news")
        phone.command("decline")
        await soon { self.view(app).log.last?.state == .ended }
    }

    @Test func deniedPermissions() async throws {
        let (phone, app) = try await start()
        phone.command("calls denied")
        await phone.wait("CALLS")
        #expect(await place(app, "5550100", UUID().uuidString) == .permissionDenied)
        #expect(view(app).log.isEmpty)
        let id = await ring(phone, app)
        #expect(await ask(app) { $0.answerCall.callID = id } == .permissionDenied)
        #expect(await ask(app) { $0.rejectCall.callID = id } == .permissionDenied)
        #expect(await ask(app) { $0.endCall.callID = id } == .permissionDenied)
        phone.command("hangup")
        await soon { self.states(app, id).last == .ended }
    }

    @Test func withoutFullControlAPlacedCallStaysDialing() async throws {
        let (phone, app) = try await start()
        phone.command("calls public")
        await phone.wait("CALLS")
        #expect(await place(app, "5550100", UUID().uuidString) == nil)
        await soon { self.view(app).log.last?.state == .dialing }
        try await Task.sleep(for: .seconds(1))
        let id = view(app).log[0].callID
        #expect(states(app, id) == [.dialing])
        #expect(await ask(app) { $0.endCall.callID = id } == nil)
        await soon { self.states(app, id).last == .ended }
    }
}
