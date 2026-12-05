import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// This iPhone and another device on the same Android phone (several.md). The other device is only what the phone says of it.
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct SeveralDevicesTests {
    private func connected() async -> (World, AppModel) {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.connect(.bluetooth)
        await eventually("connected") { world.controller.status.transport != nil }
        return (world, model)
    }

    private func active(_ world: World) async -> UUID {
        world.link.call(1, .ringing, owner: .none)
        await eventually("rings") { world.system.ids.count == 1 }
        let action = world.system.answer(world.system.ids[0])
        world.link.call(2, .active, owner: .you)
        await eventually("answered") { action.result == true }
        return world.system.ids[0]
    }

    private var endsTheCall: (String) -> Bool { { $0.hasPrefix("end") || $0.hasPrefix("reject") } }

    @Test func theOtherDeviceAnsweredFirst() async {
        let (world, model) = await connected()
        world.link.call(1, .ringing, owner: .none)
        await eventually("rings") { world.system.ids.count == 1 }
        // The phone tells of the other's claim before it answers this one.
        world.link.answer = {
            if case .answerCall = $0.payload {
                try await Task.sleep(for: .milliseconds(300))
                throw LinkError.remote(.busy)
            }
            return FakeLink.accept($0)
        }
        let action = world.system.answer(world.system.ids[0])
        await aMoment()
        world.link.call(2, .ringing, owner: .other)
        await eventually("over here") { action.result == false && world.system.shown.isEmpty }
        #expect(world.system.reasons == [.answeredElsewhere])
        #expect(model.callProblem == .otherDevice)
        world.link.call(3, .active, owner: .other)
        await aMoment()
        #expect(world.system.shown.isEmpty)
        #expect(!world.link.callRequests.contains(where: endsTheCall), "its call is never hung up from here")
    }

    @Test func aCallThatTheOtherAnsweredDoesNotRingHere() async {
        let (world, _) = await connected()
        world.link.call(1, .active, owner: .other)
        await aMoment()
        #expect(world.system.ids.isEmpty)
    }

    @Test func theOtherDeviceTakesTheCall() async {
        let (world, model) = await connected()
        let id = await active(world)
        world.link.call(3, .active, owner: .other)
        await eventually("gone from CallKit") { world.system.shown.isEmpty }
        #expect(world.system.reasons == [.answeredElsewhere])
        #expect(model.callProblem == .otherDevice)
        #expect(!world.link.callRequests.contains(where: endsTheCall), "never EndCall")
        // Still on the screen, to be taken back.
        await eventually("shown") { model.activeCall?.isElsewhere == true && model.activeCall?.isOnPhone == true && model.activeCall?.canTake == true }
        model.takeHere(id)
        await eventually("asked") { world.link.callRequests.last == "move here c" }
        world.link.call(4, .active, owner: .you)
        await eventually("back in CallKit") { world.system.shown.count == 1 }
        world.link.call(5, .ended, owner: .you)
        await eventually("over") { world.system.shown.isEmpty && model.activeCall == nil }
    }

    @Test func declinedHereWhileTheOtherAnswered() async {
        let (world, _) = await connected()
        world.link.call(1, .ringing, owner: .none)
        await eventually("rings") { world.system.ids.count == 1 }
        world.link.answer = {
            if case .rejectCall = $0.payload {
                try await Task.sleep(for: .milliseconds(300))
                throw LinkError.remote(.invalidArgument)
            }
            return FakeLink.accept($0)
        }
        world.system.hangUp(world.system.ids[0])
        await aMoment()
        world.link.call(2, .ringing, owner: .other)
        world.link.call(3, .active, owner: .other)
        await eventually("refused") { world.link.callRequests == ["reject c"] }
        try? await Task.sleep(for: .milliseconds(500))
        #expect(world.link.callRequests == ["reject c"], "no EndCall of the other's call")
    }

    @Test func aTextSentOnTheOtherIsHereAtOnce() async throws {
        let (world, _) = await connected()
        await eventually("asked") { world.link.requests.contains { if case .elsewhereRequest = $0.payload { true } else { false } } }
        world.link.tell { $0.elsewhere.sent = FakeLink.sms(9, "+15550100", "From the iPad", 1_800_000_000_000, box: .sent) }
        await eventually("stored") { (try? await world.store().threads(limit: 10))?.first?.lastText == "From the iPad" }
        let thread = try #require(try await world.store().threads(limit: 10).first)
        #expect(thread.lastIsOutgoing && thread.unreadCount == 0)
        #expect(world.notifier.posted.isEmpty, "nobody is told of one's own text")
    }

    @Test func readOnTheOtherIsReadHere() async throws {
        let (world, _) = await connected()
        world.link.deliverSMS(1, id: 1, from: "+15550100", "One", dateMs: 1_800_000_000_000)
        world.link.deliverSMS(2, id: 2, from: "+15550100", "Two", dateMs: 1_800_000_001_000)
        await eventually("both unread") { (try? await world.store().unreadCount()) == 2 && world.notifier.posted.count == 2 }
        world.link.tell {
            $0.elsewhere.read.threadID = 7
            $0.elsewhere.read.sms.id = 1
            $0.elsewhere.read.sms.dateMs = 1_800_000_000_000
        }
        await eventually("one read") { (try? await world.store().unreadCount()) == 1 }
        await eventually("its notification goes") { world.notifier.clearedIdentifiers.count == 1 }
        await eventually("the badge too") { world.notifier.badge == 1 }
    }
}
