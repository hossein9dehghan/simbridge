import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// scheduled.md, on the iPhone's side.
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct ScheduledTests {
    @MainActor
    private final class Phone {
        var list: [SBScheduledSms] = []
        var asked: [SBScheduleSms] = []
        var cancels: [String] = []
        var problem: (any Error)?
        var isInexact = false

        func answer(_ envelope: SBEnvelope) throws -> SBEnvelope {
            var reply = SBEnvelope()
            switch envelope.payload {
            case .scheduleSms(let request):
                asked.append(request)
                if let problem { throw problem }
                let id = request.sms.clientMessageID
                if !list.contains(where: { $0.clientMessageID == id }) {
                    var sms = SBScheduledSms()
                    sms.clientMessageID = id
                    sms.state = .waiting
                    sms.sendAtMs = request.sendAtMs
                    sms.address = request.sms.address
                    sms.body = request.sms.body
                    list.append(sms)
                }
                reply.scheduledList.messages = list.filter { $0.clientMessageID == id }
            case .scheduledRequest(let request):
                if let problem { throw problem }
                if request.action == .cancel {
                    cancels.append(request.clientMessageID)
                    guard let index = list.firstIndex(where: { $0.clientMessageID == request.clientMessageID }) else { throw LinkError.remote(.notFound) }
                    if list[index].state == .waiting { list[index].state = .cancelled }
                    reply.scheduledList.messages = [list[index]]
                } else {
                    reply.scheduledList.messages = list
                }
                reply.scheduledList.inexact = isInexact
            default: return FakeLink.accept(envelope)
            }
            return reply
        }

        func set(_ state: SBScheduledSms.State) {
            for index in list.indices {
                list[index].state = state
                list[index].address = ""
                list[index].body = ""
            }
        }
    }

    private func world(_ phone: Phone) async -> (World, UUID) {
        let world = World()
        world.link.answer = { try phone.answer($0) }
        world.controller.launch()
        world.connect()
        await eventually("connected") { world.controller.status.transport != nil }
        let thread = try! await world.store().openThread("+15550100")
        return (world, thread)
    }

    private func push(_ world: World, _ phone: Phone, session: UInt64 = 1) { world.link.tell(session: session) { $0.scheduledList.messages = phone.list } }

    private func add(_ world: World, _ thread: UUID, _ text: String = "Later", at date: Date? = nil) async -> ScheduledTexts.Problem? {
        await world.controller.scheduled.add(text, to: "+1 (555) 0100", in: thread, subscriptionID: 2, at: date ?? world.now.addingTimeInterval(3600))
    }

    @Test func scheduledAndListed() async throws {
        let phone = Phone(), (world, thread) = await world(phone), scheduled = world.controller.scheduled!
        #expect(await add(world, thread) == nil)
        #expect(scheduled.texts.count == 1 && scheduled.texts[0].state == .waiting && scheduled.inThread(thread).count == 1)
        #expect(phone.asked[0].sms.subscriptionID == 2 && phone.asked[0].sendAtMs == UInt64((world.now.timeIntervalSince1970 + 3600) * 1000))
        #expect(phone.asked[0].sms.clientMessageID == scheduled.texts[0].id && phone.asked[0].sms.address == "+1 (555) 0100")
        #expect(try await world.store().threads(limit: 5).isEmpty, "no message yet")
        phone.isInexact = true
        world.connect()
        await eventually("inexact") { scheduled.isInexact }
        #expect(phone.asked.count == 1, "not sent again")
    }

    @Test func handedOverBecomesAMessageWithItsReports() async throws {
        let phone = Phone(), (world, thread) = await world(phone), scheduled = world.controller.scheduled!
        #expect(await add(world, thread) == nil)
        let id = scheduled.texts[0].id
        world.now += 3700
        phone.set(.handedOver)
        push(world, phone)
        await eventually("a message") { (try? await world.store().all(thread).count) == 1 }
        #expect(scheduled.texts.isEmpty)
        world.link.deliverStatus(5, id, .sent, messageID: 99)
        await eventually("sent") { (try? await world.store().all(thread).first?.status) == .sent }
        // Its copy comes with the history: the same bubble.
        _ = try await world.store().addHistory([phoneSMS(99, "Later", at: Int(world.now.timeIntervalSince1970 * 1000), isOutgoing: true, status: .sent)])
        #expect(try await world.store().all(thread).count == 1)
        #expect(world.link.sent.isEmpty, "the phone sent it, not this app")
    }

    @Test func theReportMayComeFirst() async throws {
        let phone = Phone(), (world, thread) = await world(phone)
        #expect(await add(world, thread) == nil)
        let id = world.controller.scheduled.texts[0].id
        world.now += 3700
        world.link.deliverStatus(5, id, .delivered, messageID: 99)
        await eventually("delivered") { (try? await world.store().all(thread).first?.status) == .delivered }
        phone.set(.handedOver)
        push(world, phone)
        await aMoment()
        #expect(try await world.store().all(thread).count == 1 && world.controller.scheduled.texts.isEmpty)
    }

    @Test func theCopyMayComeFirst() async throws {
        let phone = Phone(), (world, thread) = await world(phone)
        #expect(await add(world, thread) == nil)
        world.now += 3700
        _ = try await world.store().addHistory([phoneSMS(99, "Later", at: Int(world.now.timeIntervalSince1970 * 1000), isOutgoing: true, status: .sent)])
        phone.set(.handedOver)
        push(world, phone)
        await eventually("over") { world.controller.scheduled.texts.isEmpty }
        #expect(try await world.store().all(thread).count == 1)
    }

    @Test func cancelled() async throws {
        let phone = Phone(), (world, thread) = await world(phone), scheduled = world.controller.scheduled!
        #expect(await add(world, thread) == nil)
        #expect(await scheduled.cancel(scheduled.texts[0].id) == nil)
        #expect(scheduled.texts.isEmpty && phone.cancels.count == 1)
        // Too late.
        #expect(await add(world, thread) == nil)
        phone.set(.handedOver)
        #expect(await scheduled.cancel(scheduled.texts[0].id) == .tooLate)
        #expect(try await world.store().all(thread).count == 1)
        // The phone does not know it.
        #expect(await add(world, thread, "Other") == nil)
        phone.list = []
        #expect(await scheduled.cancel(scheduled.texts[0].id) == nil && scheduled.texts.isEmpty)
    }

    @Test func notConnectedCannotCancelAndDoesNotSendNow() async throws {
        let phone = Phone(), (world, thread) = await world(phone), model = world.model()
        #expect(await add(world, thread) == nil)
        world.link.set(.searching)
        await eventually("gone") { world.controller.status.transport == nil }
        let text = model.scheduled.texts[0]
        #expect(await model.sendNow(text) == .notConnected)
        #expect(model.scheduled.texts.count == 1 && world.link.sent.isEmpty)
        world.connect()
        await eventually("back") { world.controller.status.transport != nil }
        #expect(await model.sendNow(text) == nil)
        await eventually("sent") { world.link.sent.count == 1 }
        #expect(world.link.sent[0].clientMessageID != text.id && phone.cancels == [text.id])
    }

    @Test func refusals() async throws {
        let phone = Phone(), (world, thread) = await world(phone)
        for (error, problem) in [(SBError.Code.busy, ScheduledTexts.Problem.tooMany), (.invalidArgument, .invalid), (.permissionDenied, .notAllowed), (.unsupported, .needsUpdate)] {
            phone.problem = LinkError.remote(error)
            #expect(await add(world, thread) == problem)
        }
        #expect(world.controller.scheduled.texts.isEmpty)
        world.connect()
        await eventually("an old app") { world.controller.scheduled.needsUpdate }
    }

    @Test func aLostAnswerIsAskedAgainWithTheSameId() async throws {
        let phone = Phone(), (world, thread) = await world(phone), scheduled = world.controller.scheduled!
        phone.problem = LinkError.connectionLost
        #expect(await add(world, thread) == nil)
        #expect(scheduled.texts[0].state == .unconfirmed)
        // Kept over the end of the process.
        let saved = try await world.store().value("scheduledTexts")
        #expect(saved.map { String(decoding: $0, as: UTF8.self).contains(scheduled.texts[0].id) } == true)
        phone.problem = nil
        world.connect()
        await eventually("confirmed") { scheduled.texts.first?.state == .waiting }
        #expect(phone.asked.count == 2 && phone.asked[0].sms.clientMessageID == phone.asked[1].sms.clientMessageID)
    }

    @Test func missedFailedAndForgotten() async throws {
        let phone = Phone(), (world, thread) = await world(phone), scheduled = world.controller.scheduled!
        #expect(await add(world, thread) == nil)
        phone.set(.missed)
        push(world, phone)
        await eventually("missed") { scheduled.texts.first?.state == .missed }
        #expect(await scheduled.cancel(scheduled.texts[0].id) == nil && scheduled.texts.isEmpty, "only from this list")
        #expect(phone.cancels.isEmpty)
        phone.list = []
        #expect(await add(world, thread) == nil)
        phone.list = []
        world.connect()
        await eventually("lost") { scheduled.texts.first?.state == .lost }
        world.link.set(.unpaired)
        await eventually("gone with the pairing") { scheduled.texts.isEmpty }
    }

    @Test func oneThatThisIPhoneForgotIsListed() async throws {
        let phone = Phone()
        var sms = SBScheduledSms()
        sms.clientMessageID = "other"
        sms.state = .waiting
        sms.address = "+15550100"
        sms.body = "From before"
        sms.sendAtMs = 1_800_000_100_000
        phone.list = [sms]
        let (world, thread) = await world(phone)
        await eventually("listed") { world.controller.scheduled.inThread(thread).first?.text == "From before" }
    }
}

/// Rejecting with a text (calls.md).
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct RejectTextTests {
    private func ringing(number: String = "+15550100") async -> (World, UUID) {
        let world = World()
        world.controller.launch()
        world.connect(.bluetooth)
        await eventually("connected") { world.controller.status.transport != nil }
        world.link.call(1, .ringing, number: number)
        await eventually("rings") { world.system.ids.count == 1 }
        return (world, world.system.ids[0])
    }

    private var rejects: (World) -> [SBRejectCall] { { $0.link.requests.compactMap { if case .rejectCall(let reject) = $0.payload { reject } else { nil } } } }

    @Test func thePhoneRejectsAndSends() async throws {
        let (world, id) = await ringing()
        #expect(await world.controller.reject(id, with: " Later! "))
        await eventually("asked") { rejects(world).count == 1 }
        let reject = rejects(world)[0]
        #expect(reject.message == "Later!" && !reject.clientMessageID.isEmpty && world.system.shown.isEmpty)
        world.link.call(2, .ended, reason: .rejected)
        world.link.deliverStatus(9, reject.clientMessageID, .sent, messageID: 12)
        let thread = try await world.store().openThread("+15550100")
        await eventually("sent") { (try? await world.store().all(thread).first?.status) == .sent }
        try await Task.sleep(for: .milliseconds(400))
        #expect(world.link.sent.isEmpty, "not sent twice")
    }

    @Test func anOlderPhoneOnlyRejects() async throws {
        let (world, id) = await ringing()
        #expect(await world.controller.reject(id, with: "Later"))
        await eventually("sent from here") { world.link.sent.count == 1 }
        #expect(world.link.sent[0].clientMessageID == rejects(world)[0].clientMessageID && world.link.sent[0].address == "+15550100")
    }

    @Test func notRejectedNothingIsSent() async throws {
        let (world, id) = await ringing()
        world.link.answer = { envelope in
            if case .rejectCall = envelope.payload { throw LinkError.remote(.permissionDenied) }
            return FakeLink.accept(envelope)
        }
        #expect(await world.controller.reject(id, with: "Later"))
        let thread = try await world.store().openThread("+15550100")
        await eventually("failed") { (try? await world.store().all(thread).first?.status) == .failed }
        try await Task.sleep(for: .milliseconds(400))
        #expect(world.link.sent.isEmpty)
    }

    @Test func withoutAnAnswerNothingIsSentFromHere() async throws {
        let (world, id) = await ringing()
        world.link.answer = { envelope in
            if case .rejectCall = envelope.payload { throw LinkError.timedOut }
            return FakeLink.accept(envelope)
        }
        #expect(await world.controller.reject(id, with: "Later"))
        await eventually("asked") { !rejects(world).isEmpty }
        world.link.call(2, .ended, reason: .rejected)
        let thread = try await world.store().openThread("+15550100")
        await eventually("not confirmed") { (try? await world.store().all(thread).first?.isUnconfirmed) == true }
        #expect(world.link.sent.isEmpty)
    }

    @Test func notToEverybodyAndNotTooLate() async throws {
        for number in ["", "MyBank", "12345", "911"] {
            #expect(!RejectTexts.canSend(to: number))
            let (world, id) = await ringing(number: number)
            #expect(await !world.controller.reject(id, with: "x"))
            #expect(rejects(world).isEmpty)
        }
        let (world, id) = await ringing()
        world.link.call(2, .ended, reason: .remote)
        await eventually("over") { world.calls.calls.isEmpty }
        #expect(await !world.controller.reject(id, with: "x"))
        #expect(await !world.controller.reject(UUID(), with: "x"))
    }

    @Test func aPlainRejectionHasNoText() async {
        let (world, id) = await ringing()
        world.system.hangUp(id)
        await eventually("asked") { rejects(world).count == 1 }
        #expect(rejects(world)[0].message.isEmpty && rejects(world)[0].clientMessageID.isEmpty)
    }

    @Test func theNotificationWhileItRings() async throws {
        let (world, id) = await ringing()
        let model = world.model()
        await eventually("offered") { world.notifier.posted.contains { $0.category == .ringing } }
        let content = world.notifier.posted.first { $0.category == .ringing }!
        #expect(content.isSilent && content.isPassive && model.ringing?.id == id)
        #expect(NotificationResponse(action: NotificationAction.reject + "1", thread: content.thread, identifier: content.identifier, text: nil) == .rejectCall(id, 1))
        #expect(NotificationResponse(action: NotificationAction.rejectTyped, thread: content.thread, identifier: content.identifier, text: " a ") == .rejectCallTyped(id, "a"))
        await model.handle(.rejectCall(id, 0))
        await eventually("asked") { rejects(world).count == 1 }
        #expect(rejects(world)[0].message == model.rejectTexts[0])
        await eventually("gone") { world.notifier.clearedThreads.contains(NotificationBuilder.ringingThread) && model.ringing == nil }
    }

    @Test func theUsersTexts() {
        let defaults = UserDefaults(suiteName: UUID().uuidString)!
        #expect(RejectTexts.load(defaults).count == 3)
        RejectTexts.save([" a ", "", "b"], defaults)
        #expect(RejectTexts.load(defaults) == ["a", "b"])
        RejectTexts.save([], defaults)
        #expect(RejectTexts.load(defaults).isEmpty, "none is a choice too")
    }
}
