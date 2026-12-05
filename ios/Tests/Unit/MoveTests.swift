import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Testing
@testable import SimBridge

/// Going on with a call on the other phone (calls.md).
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct MoveTests {
    private func active(number: String = "+15550100", gap: Duration = .zero) async -> (World, AppModel, UUID) {
        let world = World()
        let model = world.model(gap: gap)
        world.controller.launch()
        world.connect(.bluetooth)
        await eventually("connected") { world.controller.status.transport != nil }
        world.link.call(1, .ringing, number: number)
        await eventually("rings") { world.system.ids.count == 1 }
        let action = world.system.answer(world.system.ids[0])
        world.link.call(2, .active, number: number)
        await eventually("answered") { action.result == true }
        return (world, model, world.system.ids[0])
    }

    @Test func aShortGapLeavesTheCallScreenAsItIs() async {
        let (world, model, _) = await active(gap: .milliseconds(400))
        await eventually("shown") { model.activeCall?.phase == .connected }
        let shown = model.activeCall
        world.link.set(.searching)
        await eventually("known to the logic") { world.calls.isLinkLost }
        await aMoment()
        #expect(model.activeCall?.isLinkLost == false && model.activeCall?.phase == .connected && model.activeCall?.id == shown?.id)
        world.connect(.bluetooth)
        await eventually("back") { !world.calls.isLinkLost }
        world.link.set(.searching)
        await eventually("a gap that lasts is said") { model.activeCall == nil || model.activeCall?.isLinkLost == true }
    }

    @Test func whyThereIsNoSound() async throws {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.connect(.bluetooth)
        await eventually("connected") { model.connection == .connected }
        #expect(model.soundProblem == nil, "nothing was said yet")
        var said: [NotificationContent] { world.notifier.posted.filter { $0.thread == NotificationBuilder.soundThread } }
        func tell(_ word: String?) {
            world.link.tell {
                $0.deviceStatus.callAudioReady = word == nil
                $0.deviceStatus.callAudioUnavailableReason = word ?? ""
            }
        }
        for problem in SoundProblem.allCases {
            tell(problem.rawValue)
            await eventually("\(problem)") { model.soundProblem == problem }
            #expect(SoundNotice.isShown(model) == (problem != .helperStarting) && !problem.adviceText.isEmpty)
        }
        tell("something new")
        await eventually("in general") { model.soundProblem == .notConnected }

        // A call that rings says it, without anything about the caller, and only while it rings.
        world.link.call(1, .ringing, number: "+15550100")
        await eventually("said") { said.count == 1 }
        #expect(said[0].isSilent && said[0].thread == NotificationBuilder.soundThread)
        #expect(!said[0].body.contains("5550100") && !said[0].title.contains("5550100"))
        tell("no_wifi")
        await aMoment()
        #expect(said.count == 1, "once")
        world.link.call(2, .ended, number: "+15550100")
        await eventually("gone") { world.notifier.clearedThreads.contains(NotificationBuilder.soundThread) }

        tell(nil)
        await eventually("ready") { model.soundProblem == nil }
        world.link.call(1, .ringing, "d", number: "+15550100")
        await eventually("rings") { world.system.ids.count == 2 }
        await aMoment()
        #expect(said.count == 1)
        // Not kept: it belongs to the connection that told it.
        var phone = PhoneSnapshot()
        phone.soundProblem = .noWifi
        #expect(try JSONDecoder().decode(PhoneSnapshot.self, from: JSONEncoder().encode(phone)).soundProblem == nil)
    }

    @Test func toTheAndroidPhoneAndBack() async {
        let (world, model, id) = await active()
        model.giveToPhone()
        await eventually("gone from CallKit") { world.system.shown.isEmpty }
        #expect(world.system.reasons == [.answeredElsewhere])
        #expect(world.link.callRequests == ["answer c", "move phone c"], "never EndCall")
        // Still on the screen, to be taken back.
        await eventually("shown") { model.activeCall?.isOnPhone == true && model.activeCall?.canTake == true }
        world.link.call(3, .active, onPhone: true)
        await aMoment()
        #expect(model.activeCall?.isOnPhone == true && world.system.reasons.count == 1)
        model.takeHere(id)
        await eventually("back in CallKit") { world.system.shown.count == 1 && world.system.events.contains(.start("+15550100")) }
        #expect(world.link.callRequests.last == "move here c")
        #expect(!world.system.shown.contains(id), "CallKit does not take an old id")
        await eventually("carried") { model.activeCall?.isOnPhone == false && model.activeCall?.phase == .connected }
        #expect(world.link.placed.isEmpty, "no new call")
        world.link.call(4, .ended)
        await eventually("over") { world.system.shown.isEmpty && model.activeCall == nil }
    }

    @Test func anAndroidAppThatDoesNotKnowIt() async {
        let (world, model, _) = await active()
        model.setMuted(true)
        await eventually("muted") { model.activeCall?.isMuted == true }
        world.link.answer = {
            if case .moveCall = $0.payload { throw LinkError.remote(.unsupported) }
            return FakeLink.accept($0)
        }
        model.giveToPhone()
        await eventually("gone from CallKit") { world.system.reasons == [.answeredElsewhere] }
        #expect(Array(world.link.callRequests.suffix(2)) == ["move phone c", "mute false"])
        // Its states know nothing of it; it stays what it is here.
        world.link.call(3, .active)
        await aMoment()
        #expect(world.system.shown.isEmpty && model.activeCall?.isOnPhone == true)
    }

    @Test func withoutAnAnswerTheCallStays() async {
        let (world, model, id) = await active()
        world.link.answer = { _ in throw LinkError.timedOut }
        model.giveToPhone()
        await eventually("said") { model.callProblem == .moveFailed }
        #expect(world.system.shown == [id] && model.activeCall?.isOnPhone == false && model.activeCall?.isMoving == false)
    }

    @Test func takenOnTheAndroidPhone() async {
        let (world, model, _) = await active()
        world.link.call(3, .active, onPhone: true)
        await eventually("gone from CallKit") { world.system.reasons == [.answeredElsewhere] }
        #expect(world.link.callRequests == ["answer c"])
        await eventually("said") { model.activeCall?.isOnPhone == true }
    }

    @Test func aSnapshotDoesNotBringItIntoCallKit() async {
        let (world, model, _) = await active()
        model.giveToPhone()
        await eventually("gone") { world.system.shown.isEmpty }
        world.link.set(.searching)
        world.connect(.wifi)
        var state = FakeLink.callState(9, .active)
        state.onPhone = true
        world.link.snapshot(session: 2, [state])
        await aMoment()
        #expect(world.system.shown.isEmpty && world.system.ids.count == 1)
        #expect(model.phoneCalls.count == 1)
    }

    @Test func anEmergencyCallIsNeverTaken() async {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.connect(.bluetooth)
        await eventually("connected") { world.controller.status.transport != nil }
        world.link.call(1, .active, incoming: false, number: "112", onPhone: true)
        await eventually("listed") { model.phoneCalls.count == 1 }
        #expect(model.phoneCalls[0].canTake == false)
        model.takeHere(model.phoneCalls[0].id)
        await aMoment()
        #expect(world.link.callRequests.isEmpty && world.system.events.isEmpty)
    }

    @Test func aCallOfTheAndroidPhoneIsTakenHere() async throws {
        let world = World()
        let model = world.model()
        world.controller.launch()
        world.connect(.bluetooth)
        await eventually("connected") { world.controller.status.transport != nil }
        world.link.call(1, .active, number: "")
        await eventually("listed") { model.phoneCalls.first?.canTake == true }
        model.takeHere(try #require(model.phoneCalls.first).id)
        await eventually("in CallKit") { world.system.shown.count == 1 && model.activeCall != nil }
        #expect(world.link.callRequests == ["move here c"] && world.link.placed.isEmpty)
    }

    @Test func callKitRefusesSoThePhoneKeepsIt() async throws {
        let (world, model, id) = await active()
        model.giveToPhone()
        await eventually("gone") { world.system.shown.isEmpty && model.activeCall?.canTake == true }
        world.system.startError = CocoaError(.featureUnsupported)
        model.takeHere(id)
        await eventually("given back") { world.link.callRequests.suffix(2) == ["move here c", "move phone c"] && model.callProblem == .system }
    }

    @Test func endedWhileItIsTaken() async {
        let (world, model, id) = await active()
        model.giveToPhone()
        await eventually("gone") { world.system.shown.isEmpty && model.activeCall?.canTake == true }
        world.link.answer = { envelope in
            if case .moveCall = envelope.payload {
                world.link.call(5, .ended)
                try? await Task.sleep(for: .milliseconds(100))
            }
            return FakeLink.accept(envelope)
        }
        model.takeHere(id)
        await eventually("over") { model.activeCall == nil }
        await aMoment()
        #expect(world.system.shown.isEmpty && world.link.placed.isEmpty)
    }
}

/// What is asked of the phone itself (device.md).
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct PhoneRequestTests {
    // MARK: Service codes

    @Test(arguments: ["*141#", "*140*1#", "*#21#", "*#100#", "*100*123*5#", "۱۲", "*123*#"])
    func codesThatAsk(_ code: String) {
        #expect(ServiceCode.kind(of: code) == (code == "۱۲" ? nil : .ask))
    }

    @Test(arguments: [
        ("**21*15550100#", ServiceCode.Change.forwarding), ("##002#", .forwarding), ("*33*0000#", .barring), ("*43#", .waiting), ("#31#", .callerID), ("*67*1#", .forwarding),
    ])
    func codesThatChange(_ code: String, _ change: ServiceCode.Change) { #expect(ServiceCode.kind(of: code) == .changes(change)) }

    @Test(arguments: ["*#06#", "**04*1234*5678*5678#", "*112#", "#911#", "*2767*3855#", "*03*330*1#", "**05*1*2*2#"])
    func codesThatAreRefused(_ code: String) { #expect(ServiceCode.kind(of: code) == .refused) }

    @Test(arguments: ["", "141", "*141", "141#", "*1#4#", "*#", "***1#", "*14a#", "*21#5550100", "*141#, "])
    func notCodes(_ text: String) { #expect(ServiceCode.kind(of: text) == nil || text.hasSuffix(", ")) }

    private func state(_ id: String, _ state: SBUssdState.State, text: String = "", failure: SBUssdState.Failure = .unspecified) -> SBUssdState {
        var message = SBUssdState()
        message.clientID = id
        message.state = state
        message.text = text
        message.failure = failure
        return message
    }

    private func requests(_ link: FakeLink) -> [SBUssdRequest] {
        link.requests.compactMap { if case .ussdRequest(let request) = $0.payload { request } else { nil } }
    }

    private func connectedLink() -> FakeLink {
        let link = FakeLink()
        link.set(.connected(.wifi))
        return link
    }

    @Test func aCodeIsRunOnceAndAnswered() async throws {
        let link = connectedLink(), runner = ServiceCodeRunner(link: link)
        link.answer = { [self] envelope in
            var reply = SBEnvelope()
            reply.ussdState = state(envelope.ussdRequest.clientID, .running)
            return reply
        }
        await runner.start("*۱۴۱#", subscriptionID: 2, changesService: false)
        let request = try #require(requests(link).first)
        #expect(request.code == "*141#" && request.subscriptionID == 2 && !request.changesService && request.action == .run)
        #expect(runner.run?.phase == .running)
        // Not while one runs.
        await runner.start("*142#", subscriptionID: 0, changesService: false)
        #expect(requests(link).count == 1)
        runner.receive(state("another", .answered, text: "no"))
        #expect(runner.run?.phase == .running)
        runner.receive(state(request.clientID, .answered, text: "Balance"))
        #expect(runner.run?.phase == .answered("Balance"))
        // Only the first answer is one.
        runner.receive(state(request.clientID, .failed, failure: .timeout))
        #expect(runner.run?.phase == .answered("Balance"))
        runner.dismiss()
        #expect(runner.run == nil)
    }

    @Test func aLostRunIsAskedAboutAndNeverSentAgain() async {
        let link = connectedLink(), runner = ServiceCodeRunner(link: link)
        link.answer = { _ in throw LinkError.connectionLost }
        await runner.start("*141#", subscriptionID: 0, changesService: false)
        #expect(runner.run?.isOver == false)
        link.answer = { [self] envelope in
            var reply = SBEnvelope()
            reply.ussdState = state(envelope.ussdRequest.clientID, .answered, text: "Balance")
            return reply
        }
        runner.connected()
        await eventually("answered") { runner.run?.phase == .answered("Balance") }
        #expect(requests(link).map(\.action) == [.run, .get])
        #expect(Set(requests(link).map(\.clientID)).count == 1)
        runner.connected()
        await aMoment()
        #expect(requests(link).count == 2)
    }

    @Test func aPhoneThatKnowsNothingLeavesTheOutcomeUnknown() async {
        let link = connectedLink(), runner = ServiceCodeRunner(link: link, timing: .init(answer: .milliseconds(80)))
        link.answer = { envelope in
            if envelope.ussdRequest.action == .run { throw LinkError.timedOut }
            throw LinkError.remote(.notFound)
        }
        await runner.start("*141#", subscriptionID: 0, changesService: false)
        await eventually("unknown") { runner.run?.phase == .unknown }
        #expect(requests(link).map(\.action) == [.run, .get])
    }

    @Test(arguments: [
        (SBError.Code.busy, PhoneRequestProblem.busy), (.invalidArgument, .invalid), (.permissionDenied, .notAllowed), (.notFound, .notFound), (.unsupported, .needsUpdate),
    ])
    func refusals(_ code: SBError.Code, _ problem: PhoneRequestProblem) async {
        let link = connectedLink(), runner = ServiceCodeRunner(link: link)
        link.answer = { _ in throw LinkError.remote(code) }
        await runner.start("*141#", subscriptionID: 0, changesService: false)
        #expect(runner.run?.phase == .failed(problem))
    }

    @Test func notConnectedIsNotRun() async {
        let runner = ServiceCodeRunner(link: FakeLink())
        await runner.start("*141#", subscriptionID: 0, changesService: false)
        #expect(runner.run?.phase == .failed(.notConnected))
    }

    @Test func withoutTheYesItIsNotRun() async {
        let link = connectedLink(), runner = ServiceCodeRunner(link: link)
        link.answer = { [self] envelope in
            var reply = SBEnvelope()
            reply.ussdState = state(envelope.ussdRequest.clientID, .failed, failure: .changesService)
            return reply
        }
        await runner.start("*43#", subscriptionID: 0, changesService: false)
        #expect(runner.run?.phase == .changesService)
    }

    // MARK: Ringing

    @Test func ringing() async {
        let link = connectedLink(), now = Date(timeIntervalSince1970: 1_800_000_000), ringer = PhoneRinger(link: link, now: { now })
        link.answer = { envelope in
            var reply = SBEnvelope()
            reply.ringState.ringing = envelope.ringDevice.action == .start
            reply.ringState.endsInS = 60
            reply.ringState.mayBeSilent = true
            return reply
        }
        await ringer.start()
        #expect(ringer.isRinging && ringer.mayBeSilent && ringer.endsAt == now.addingTimeInterval(60))
        var found = SBRingState()
        found.ended = .onPhone
        ringer.receive(found, session: 1)
        #expect(!ringer.isRinging && ringer.ended == .onPhone && ringer.endsAt == nil)
        // Never by itself after a lost session.
        ringer.connected()
        await aMoment()
        #expect(link.requests.count == 1)
        link.answer = { _ in throw LinkError.remote(.busy) }
        await ringer.start()
        #expect(ringer.problem == .busy)
    }

    // MARK: Check-up

    @Test func theReport() async {
        let link = connectedLink(), checkup = Checkup(link: link)
        func item(_ check: SBCheckupItem.Check, _ severity: SBCheckupItem.Severity, _ reason: SBCheckupItem.Reason = .unspecified) -> SBCheckupItem {
            var item = SBCheckupItem()
            item.check = check
            item.severity = severity
            item.reason = reason
            return item
        }
        link.answer = { _ in
            var reply = SBEnvelope()
            reply.checkupReport.manufacturer = "Samsung"
            reply.checkupReport.model = "S24"
            reply.checkupReport.items = [
                item(.helper, .problem, .notConnected), item(.bluetooth, .ok), item(.UNRECOGNIZED(99), .UNRECOGNIZED(9), .UNRECOGNIZED(77)), item(.permissionSaveContacts, .note, .notAllowed),
            ]
            return reply
        }
        await checkup.opened()
        #expect(checkup.report?.attention.map(\.severity) == [.problem, .warning, .note], "unknown counts as a warning; the phone's order")
        #expect(checkup.report?.attention[1].check == .unspecified && checkup.report?.phone == "Samsung S24")
        // Again on a new session while the page is open, and only then.
        checkup.connected()
        await eventually("again") { link.requests.count == 2 }
        checkup.closed()
        checkup.connected()
        await aMoment()
        #expect(link.requests.count == 2)
        var message = SBCheckupReport()
        message.items = [item(.bluetooth, .ok)]
        checkup.receive(message, session: 1)
        #expect(checkup.report?.attention.isEmpty == true)
    }

    /// Every check and reason that this version knows has its words.
    @Test func everythingIsSaidInWords() {
        for check in SBCheckupItem.Check.allCases where check != .unspecified {
            for reason in SBCheckupItem.Reason.allCases {
                var message = SBCheckupItem()
                message.check = check
                message.reason = reason
                message.severity = .problem
                let item = Checkup.Item(message, index: 0)
                #expect("\(item.detail)" != "\(Checkup.Item(SBCheckupItem(), index: 0).detail)", "\(check) \(reason)")
            }
        }
    }
}
