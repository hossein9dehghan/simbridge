import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// blocking.md, on the iPhone's side.
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct BlockingTests {
    @MainActor
    private final class Phone {
        var state = SBBlockState()
        var sets: [SBBlockRequest] = []
        var problem: (any Error)?
        var loses = false

        func answer(_ envelope: SBEnvelope) throws -> SBEnvelope {
            guard case .blockRequest(let request) = envelope.payload else { return FakeLink.accept(envelope) }
            if let problem { throw problem }
            if request.action == .set {
                sets.append(request)
                if request.revision == state.revision {
                    state.rules = request.rules
                    state.rejectOnPhone = request.rejectOnPhone
                    state.revision += 1
                }
                if loses { throw LinkError.connectionLost }
            }
            var reply = SBEnvelope()
            reply.blockState = state
            return reply
        }
    }

    private func world(_ phone: Phone = Phone(), connects: Bool = true) async -> World {
        let world = World()
        world.link.answer = { try phone.answer($0) }
        world.controller.launch()
        if connects {
            world.connect()
            await eventually("asked") { world.link.requests.contains { if case .blockRequest = $0.payload { true } else { false } } }
            await eventually("connected") { world.controller.status.transport != nil }
        }
        return world
    }

    private func number(_ value: String, calls: Bool = true, messages: Bool = true) -> BlockRule { BlockRule(kind: .number, value: value, calls: calls, messages: messages) }

    // MARK: Matching

    @Test func matching() {
        func call(_ number: String, _ rule: BlockRule) -> Bool { BlockMatcher.call(from: number, [rule]) != nil }
        let rule = number("+989125550132")
        for same in ["+98 912 555 0132", "00989125550132", "09125550132", "۰۹۱۲۵۵۵۰۱۳۲"] { #expect(call(same, rule), "\(same)") }
        for other in ["+989125550133", "5550132", "", "MyBank"] { #expect(!call(other, rule), "\(other)") }
        #expect(call("12345", number("12345")) && !call("912345", number("12345")), "short ones only when equal")
        let prefix = BlockRule(kind: .prefix, value: "+4470", calls: true, messages: true)
        #expect(call("+447012345678", prefix) && call("00447012345678", prefix) && !call("07012345678", prefix) && !call("+4471", prefix))
        #expect(call("0900123", BlockRule(kind: .prefix, value: "0900", calls: true, messages: true)))
        let withheld = BlockRule(kind: .withheld, value: "", calls: true, messages: false)
        #expect(call("", withheld) && !call("+15550100", withheld))
        let sender = BlockRule(kind: .sender, value: "MyBank", calls: false, messages: true)
        #expect(BlockMatcher.message(from: "MYBANK", [sender]) != nil && BlockMatcher.message(from: "MyBank2", [sender]) == nil)
        #expect(!call("+15550100", number("+15550100", calls: false)))
    }

    @Test func emergencyNumbersAreNeverBlocked() {
        for value in ["112", "911", "999", "000"] {
            #expect(!number(value).isValid)
            #expect(BlockMatcher.call(from: value, [number(value), BlockRule(kind: .prefix, value: value, calls: true, messages: true)]) == nil)
            #expect(BlockMatcher.message(from: value, [number(value)]) == nil)
        }
        #expect(!BlockRule(kind: .prefix, value: "91", calls: true, messages: true).isValid)
        #expect(!BlockRule(kind: .prefix, value: "112", calls: true, messages: true).isValid)
        #expect(BlockRule(kind: .prefix, value: "+4470", calls: true, messages: true).isValid)
        #expect(!BlockRule(kind: .sender, value: "123456", calls: false, messages: true).isValid && !number("12").isValid)
        #expect(!BlockRule(kind: .sender, value: "TwelveLetter", calls: false, messages: true).isValid)
    }

    // MARK: The list

    @Test func kept() throws {
        let file = URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory).appending(path: "blocks.json")
        let link = FakeLink()
        let list = BlockList(link: link, file: file, now: { .now })
        #expect(list.add([number("+15550100")]) == nil)
        let again = BlockList(link: link, file: file, now: { .now })
        #expect(again.rules == [number("+15550100")] && again.blocksCall(from: "+15550100") && !again.isOnPhone)
        again.reset()
        #expect(!FileManager.default.fileExists(atPath: file.path) && BlockList(link: link, file: file, now: { .now }).rules.isEmpty)
    }

    @Test func thePhoneGetsTheWholeList() async {
        let phone = Phone(), world = await world(phone), blocks = world.controller.blocks
        #expect(blocks.add([number("+15550100")]) == nil)
        await eventually("there") { blocks.isOnPhone }
        #expect(phone.sets.count == 1 && phone.sets[0].revision == 0 && phone.state.revision == 1)
        blocks.setRejectsOnPhone(true)
        await eventually("there") { blocks.isOnPhone }
        #expect(phone.state.rejectOnPhone && phone.state.rules.count == 1)
        blocks.remove(blocks.rules[0])
        await eventually("there") { blocks.isOnPhone }
        #expect(phone.state.rules.isEmpty && phone.state.revision == 3)
    }

    @Test func changedWhileAway() async {
        let phone = Phone(), world = await world(phone, connects: false), blocks = world.controller.blocks
        #expect(blocks.add([number("+15550100")]) == nil)
        #expect(blocks.blocksCall(from: "+15550100"), "here at once")
        world.connect()
        await eventually("there") { blocks.isOnPhone && phone.state.rules.count == 1 }
    }

    @Test func aLostAnswerIsNoConflict() async {
        let phone = Phone(), world = await world(phone), blocks = world.controller.blocks
        phone.loses = true
        #expect(blocks.add([number("+15550100")]) == nil)
        await eventually("asked") { phone.sets.count == 1 }
        phone.loses = false
        world.connect()
        await eventually("settled") { blocks.isOnPhone }
        #expect(blocks.conflict == nil && phone.sets.count == 1)
    }

    @Test func anotherListIsTheUsersDecision() async {
        let phone = Phone()
        for keepsMine in [true, false] {
            phone.state = SBBlockState()
            let world = await world(phone), blocks = world.controller.blocks
            phone.state.revision = 7
            phone.state.rules = [number("+15550199").message]
            #expect(blocks.add([number("+15550100")]) == nil)
            await eventually("asks") { blocks.conflict != nil }
            #expect(phone.state.rules.count == 1 && phone.state.rules[0].value == "+15550199", "untouched")
            #expect(blocks.blocksCall(from: "+15550100"))
            blocks.settle(keepingMine: keepsMine)
            await eventually("settled") { blocks.isOnPhone }
            #expect(blocks.rules.map(\.value) == [keepsMine ? "+15550100" : "+15550199"] && phone.state.rules.map(\.value) == blocks.rules.map(\.value))
        }
    }

    @Test func anOlderPhoneOrOneThatRefuses() async {
        let phone = Phone()
        phone.problem = LinkError.remote(.unsupported)
        let world = await world(phone), blocks = world.controller.blocks
        await eventually("old") { blocks.needsUpdate }
        #expect(blocks.add([number("+15550100")]) == nil && blocks.blocksCall(from: "+15550100"))
        let strict = Phone(), other = await self.world(strict)
        strict.problem = LinkError.remote(.invalidArgument)
        #expect(other.controller.blocks.add([number("+15550100")]) == nil)
        await eventually("refused") { other.controller.blocks.isRefused }
        #expect(other.controller.blocks.blocksCall(from: "+15550100"))
    }

    @Test func thePauseAfterAnEmergencyCall() async {
        let phone = Phone(), world = await world(phone), blocks = world.controller.blocks
        #expect(blocks.add([number("+15550100")]) == nil)
        await eventually("there") { blocks.isOnPhone }
        phone.state.pausedUntilMs = UInt64((world.now.timeIntervalSince1970 + 3600) * 1000)
        world.link.tell { $0.blockState = phone.state }
        await eventually("paused") { blocks.pausedUntil != nil }
        #expect(!blocks.blocksCall(from: "+15550100"))
        world.now += 3601
        #expect(blocks.blocksCall(from: "+15550100"))
    }

    // MARK: Calls

    private func blocking(_ rules: [BlockRule]) async -> World {
        let world = await world()
        #expect(world.controller.blocks.add(rules) == nil)
        return world
    }

    @Test func aBlockedCallDoesNotRing() async {
        let world = await blocking([number("+15550100")]), model = world.model()
        world.link.call(1, .ringing, number: "+1 555 0100")
        await eventually("known") { world.calls.calls.count == 1 }
        await aMoment()
        #expect(world.system.ids.isEmpty && model.phoneCalls.isEmpty && model.ringing == nil)
        // Answered on the phone: still nothing.
        world.link.call(2, .active)
        await aMoment()
        #expect(world.system.ids.isEmpty && model.phoneCalls.isEmpty)
        world.link.call(3, .ended)
        await eventually("over") { world.calls.calls.isEmpty }
        world.link.call(1, .ringing, "d", number: "+15550101")
        await eventually("others ring") { world.system.ids.count == 1 }
    }

    @Test func aNumberThatComesLater() async {
        let world = await blocking([number("+15550100")])
        world.link.call(1, .ringing, number: "")
        await eventually("rings") { world.system.shown.count == 1 }
        world.link.call(2, .ringing, number: "+15550100")
        await eventually("silent") { world.system.shown.isEmpty }
        #expect(world.link.callRequests.isEmpty, "the phone is not told anything")
        // The other way round: not withheld after all.
        let other = await blocking([BlockRule(kind: .withheld, value: "", calls: true, messages: false)])
        other.link.call(1, .ringing, number: "")
        await eventually("known") { other.calls.calls.count == 1 }
        #expect(other.system.ids.isEmpty)
        other.link.call(2, .ringing, number: "+15550100")
        await eventually("rings") { other.system.shown.count == 1 }
    }

    @Test func aMissedCallIsNoNews() async throws {
        let world = await blocking([number("+15550100")])
        world.link.deliver(1) {
            var entry = SBCallLogEntry()
            entry.id = 1
            entry.dateMs = UInt64(world.now.timeIntervalSince1970 * 1000)
            entry.type = .missed
            entry.address = "+15550100"
            $0.callLogPage.entries = [entry]
        }
        await eventually("stored") { world.link.acknowledged.contains(1) }
        await aMoment()
        #expect(world.notifier.posted.isEmpty)
        #expect(try await world.store().newMissedCount() == 0)
        #expect(try await world.store().calls(limit: 5).count == 1, "the row is there")
    }

    // MARK: Messages

    @Test func messagesArePutAside() async throws {
        let world = await blocking([number("+15550100"), BlockRule(kind: .sender, value: "promo", calls: false, messages: true)]), model = world.model()
        world.link.deliverSMS(1, id: 1, from: "+15550100", "Hi")
        world.link.deliverSMS(2, id: 2, from: "PROMO", "Buy", dateMs: 1_800_000_000_001)
        world.link.deliverSMS(3, id: 3, from: "+15550101", "Good", dateMs: 1_800_000_000_002)
        await eventually("stored") { world.link.acknowledged.count == 3 }
        #expect(world.notifier.posted.map(\.body) == ["Good"])
        #expect(try await world.store().unreadCount() == 1)
        await eventually("apart") { model.asideThreads.count == 2 && model.threads.count == 1 }
        model.unblock(["+15550100"])
        await eventually("back") { model.threads.count == 2 }
        // Only calls: messages come as always.
        #expect(world.controller.blocks.add([number("+15550101", messages: false)]) == nil)
        world.link.deliverSMS(4, id: 4, from: "+15550101", "Again", dateMs: 1_800_000_000_003)
        await eventually("told") { world.notifier.posted.count == 2 }
    }

    @Test func aRuleForManyHidesNoConversationOfTheUser() async throws {
        let world = await blocking([BlockRule(kind: .prefix, value: "+1555", calls: false, messages: true)]), model = world.model()
        let thread = try await world.store().openThread("+15550100")
        await world.controller.send("Hello", in: thread, subscriptionID: 1)
        world.link.deliverSMS(1, id: 1, from: "+15550100", "Hi")
        world.link.deliverSMS(2, id: 2, from: "+15550102", "Spam", dateMs: 1_800_000_000_001)
        await eventually("stored") { world.link.acknowledged.count == 2 }
        #expect(world.notifier.posted.map(\.body) == ["Hi"])
        await eventually("apart") { model.asideThreads.count == 1 && model.threads.count == 1 }
        // Blocked by itself, after the question: hidden.
        #expect(await model.hasWritten(to: ["+15550100"]))
        #expect(model.block(["+15550100"], calls: true, messages: true) == nil)
        await eventually("hidden") { model.threads.isEmpty && model.asideThreads.count == 2 }
        #expect(try await world.store().unreadCount() == 0)
    }

    @Test func unpairingForgetsTheList() async {
        let world = await blocking([number("+15550100")])
        world.link.set(.unpaired)
        await eventually("gone") { world.controller.blocks.rules.isEmpty }
    }
}
