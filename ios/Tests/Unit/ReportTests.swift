import Foundation
import SimBridgeLink
import SimBridgeProtocol
import Synchronization
import Testing
@testable import SimBridge

@MainActor
@Suite(.timeLimit(.minutes(2)))
struct ReportTests {
    /// What must never be in a report, in all the forms that came to mind.
    private let secrets = [
        "+491701234567", "0170 1234567", "0170-123-4567", "(0170)1234567", "09121234567", "۰۹۱۲۱۲۳۴۵۶۷", "٠٩١٢١٢٣٤٥٦٧", "+۹۸۹۱۲۱۲۳۴۵۶۷", "1234567", "482913",
        "Sara Ahmadi", "سارا احمدی", "Meet me at eight", "ساعت هشت بیا", "Your code is 482913", "کد ۴۸۲۹۱۳", "FRITZ!Box 7590", "HomeWiFi_Sara",
        "02:53:42:00:5B:01", "192.168.178.23", "fe80::1c2d:3eff", "[2001:db8::1]:5555", "sara@example.com", "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8A", "3f786850e387550fdab836ed7e6dc881de23001b",
        "token=abcdef0123456789", "holiday.jpg", "/var/mobile/Media/DCIM/IMG_2041.HEIC", "Berlin, Hauptstrasse 5", "52.5200,13.4050", "Sara’s iPhone",
    ]

    private func item(_ check: SBCheckupItem.Check, _ severity: SBCheckupItem.Severity, _ reason: SBCheckupItem.Reason, _ value: UInt32 = 0) -> Checkup.Item {
        var item = SBCheckupItem()
        item.check = check
        item.severity = severity
        item.reason = reason
        item.value = value
        return Checkup.Item(item, index: 0)
    }

    private func facts() -> ReportFacts {
        var facts = ReportFacts()
        facts.app = "0.1.0"
        facts.build = "12"
        facts.system = "26.1"
        facts.systemBuild = "23B85"
        facts.device = "iPhone18,4"
        facts.phase = .wifi
        facts.settings = [.notifications: true, .microphone: false]
        facts.checkup = [item(.helper, .problem, .notConnected), item(.helperKey, .warning, .expiresSoon, 6)]
        var test = SBSoundTestState()
        test.phase = .done
        var result = SBSoundTestState.Result()
        result.step = .headset
        result.outcome = .noSound
        test.results = [result]
        facts.test = test
        facts.sound = ["call1 wifi sent=240 dropped=0 slowest_ms=12 received=250 played=249 empty=0 gaps=1 late=0 skipped=0 undecodable=0 buffer_ms=100"]
        facts.history = [
            HistoryEntry(date: Date(timeIntervalSince1970: 0), kind: .launched(inBackground: true)),
            HistoryEntry(date: Date(timeIntervalSince1970: 1), kind: .sessionClosed("bluetooth", "unresponsive")),
            HistoryEntry(date: Date(timeIntervalSince1970: 2), kind: .soundMoved("wifi", "otherWeak")),
            HistoryEntry(date: Date(timeIntervalSince1970: 3), kind: .woken(40)),
        ]
        return facts
    }

    private func text(_ facts: ReportFacts) -> String { ProblemReport.text(facts, timeZone: .gmt) }

    @Test func everythingThatHelpsIsInIt() {
        let lines = text(facts()).split(separator: "\n").map(String.init)
        for line in [
            ReportGate.title, "app=0.1.0 build=12 ios=26.1 osbuild=23B85 device=iPhone18,4", "link=wifi mode=automatic", "setting=notifications is=on", "setting=microphone is=off",
            "check=helper severity=problem reason=notConnected value=0", "check=helperKey severity=warning reason=expiresSoon value=6",
            "phase=done unavailable=unspecified playstoo=off confirmed=off", "step=headset outcome=noSound", facts().sound[0],
            "1970-01-01 00:00:00 launched background", "1970-01-01 00:00:01 sessionClosed bluetooth unresponsive", "1970-01-01 00:00:02 soundMoved wifi otherWeak", "1970-01-01 00:00:03 woken 40", "[connection]",
        ] { #expect(lines.contains(line), "\(line)") }
    }

    @Test func nothingOfThisComesThroughAnyDoor() {
        for secret in secrets {
            var broken = facts()
            broken.app = secret
            broken.build = secret
            broken.system = secret
            broken.systemBuild = secret
            broken.device = secret
            broken.sound = [secret, "call1 wifi sent=\(secret)", "call1 wifi \(secret)=1", "call1 \(secret) sent=1"]
            broken.history = [.mode(secret), .disconnected(secret), .sessionOpened(secret), .sessionClosed("wifi", secret), .sessionClosed(secret, "reset"), .soundMoved("wifi", secret), .checked(secret, answered: true)]
                .map { HistoryEntry(date: .now, kind: $0) }
            let text = text(broken)
            #expect(!text.contains(secret) && !text.contains(secret.replacingOccurrences(of: " ", with: "_")), "\(secret)")
        }
    }

    @Test func theGateKnowsOnlyWhatItKnows() {
        for secret in secrets {
            for line in [secret, "state \(secret)", "value=\(secret)", "setting=\(secret)", "check=\(secret)", "app=0.1.0 note=\(secret)", "[\(secret)]", "2026-11-25 10:00:00 \(secret)", "2026-11-25 10:00:00 connected \(secret)"] {
                #expect(!ReportGate.isFine(line), "\(line)")
                #expect(!ReportGate.isAndroids(line), "\(line)")
            }
        }
        for check in SBCheckupItem.Check.allCases { for reason in SBCheckupItem.Reason.allCases { #expect(ReportGate.isFine("check=\(check) severity=ok reason=\(reason) value=0")) } }
        for step in SBSoundTestState.Step.allCases { for outcome in SBSoundTestState.Outcome.allCases { #expect(ReportGate.isFine("step=\(step) outcome=\(outcome)")) } }
        for reason in WayReason.allCases { #expect(ReportGate.isFine("2026-11-25 10:00:00 soundMoved wifi \(reason.rawValue)")) }
    }

    @Test func everyReasonOfASessionThatEndsIsKnown() {
        let reasons: [SessionCloseReason] = [.handshakeTimeout, .idleTimeout, .authenticationFailed, .protocolViolation, .transportClosed, .reset, .unresponsive]
        for reason in reasons {
            let entry = HistoryEntry(date: Date(timeIntervalSince1970: 0), kind: HistoryEntry.Kind(.sessionClosed(.tcp, reason)))
            var facts = ReportFacts()
            facts.history = [entry]
            #expect(text(facts).contains("sessionClosed wifi \(reason)"), "\(reason)")
        }
        for reason in [DisconnectReason.local, .timeout, .remote, .bluetoothOff, .other] {
            var facts = ReportFacts()
            facts.history = [HistoryEntry(date: .now, kind: HistoryEntry.Kind(.disconnected(reason)))]
            #expect(text(facts).contains("disconnected \(reason.rawValue)"), "\(reason)")
        }
    }

    @Test func thePhonesTextIsLookedAtAgain() {
        let android = """
        SimBridge problem report, Android
        app=0.9.2-debug android=17 sdk=37
        manufacturer=samsung model=SM-S921B
        build=CP1A.260105.004.S921BXXU1AXA1

        [state]
        link=ON bluetooth=READY helper=WAITING block=NO_WIFI
        check=HELPER severity=PROBLEM reason=NO_WIFI value=0
        call1 app seconds=40 up=240..250 down_db=-30..-12 knobs=0/0/2 echo_way=240ms/-26
        call1 server seconds=40 source=downlink/float silent=-/ear via=TCP
        at=HELPER type=IOException count=3
        2026-11-25 10:00:00 SESSION_CLOSED GATT NO_ACK
        """
        #expect(ProblemReport.android(android) == android + "\n")
        let more = secrets.joined(separator: "\n")
        #expect(ProblemReport.android(android + "\n" + more) == android + "\n")
    }

    @Test func onlyTheLastEvents() {
        var facts = facts()
        facts.history = (0..<300).map { HistoryEntry(date: Date(timeIntervalSince1970: Double($0)), kind: .connected) }
        let text = text(facts)
        #expect(text.split(separator: "\n").filter { $0.hasSuffix(" connected") }.count == ProblemReport.events)
        #expect(text.contains("00:04:59"))
    }

    @Test func systemNames() {
        #expect(SystemNames.build("Version 26.1 (Build 23B85)") == "23B85")
        #expect(SystemNames.build("Version 27.0 (Build 24A5279h)") == "24A5279h")
        #expect(SystemNames.build("سیستم") == "")
        #expect(!SystemNames.now.device.isEmpty)
    }

    @Test func numbersOfTheLastThreeCalls() {
        let numbers = SoundNumbers()
        var now = ContinuousClock.now
        for call in 1...5 {
            numbers.note([("sent", call), ("late", -1)], isWifi: true, at: now)
            now += .seconds(5)
            numbers.note([("sent", 1_000_000)], isWifi: false, at: now)
            now += .seconds(25)
        }
        #expect(numbers.lines.count == 6)
        #expect(numbers.lines[0] == "call1 wifi sent=5 late=0" && numbers.lines[1].hasPrefix("call1 bluetooth sent=99999") && numbers.lines[4].hasPrefix("call3 wifi sent=3 "))
        #expect(numbers.lines.allSatisfy(ReportGate.isFine))
    }

    // --- With the Android phone

    @Test func withThePhonesPartOnlyIfItsUserAllowsThat() async {
        let link = FakeLink()
        link.set(.connected(.bluetooth))
        let maker = ReportMaker(link: link)
        link.answer = { _ in
            var reply = SBEnvelope()
            reply.problemReport.allowed = false
            reply.problemReport.text = "[errors]"
            return reply
        }
        await maker.make(facts())
        #expect(maker.android == .notAllowed && maker.text == ProblemReport.text(facts()))
        link.answer = { _ in
            var reply = SBEnvelope()
            reply.problemReport.allowed = true
            reply.problemReport.text = "SimBridge problem report, Android\nsdk=37\nSara +491701234567\n"
            return reply
        }
        await maker.make(facts())
        #expect(maker.android == .included && maker.text.hasSuffix("\nSimBridge problem report, Android\nsdk=37\n\n"))
        link.answer = { _ in throw LinkError.remote(.unsupported) }
        await maker.make(facts())
        #expect(maker.android == .needsUpdate && !maker.text.contains("Android\nsdk"))
        link.answer = { _ in throw LinkError.notConnected }
        await maker.make(facts())
        #expect(maker.android == .notReached && !maker.text.isEmpty)
    }

    // --- The test of the sound

    private func state(_ change: (inout SBSoundTestState) -> Void) -> SBEnvelope {
        var reply = SBEnvelope()
        change(&reply.soundTestState)
        return reply
    }

    private func sent(_ link: FakeLink) -> [SBSoundTestRequest] {
        link.requests.compactMap { if case .soundTestRequest(let request) = $0.payload { request } else { nil } }
    }

    @Test func theTestIsStartedByATouchAndWatchedWhileItsPageIsOpen() async throws {
        let link = FakeLink()
        link.set(.connected(.bluetooth))
        let pauses = Mutex<[Duration]>([])
        let test = SoundTest(link: link) { duration in
            pauses.withLock { $0.append(duration) }
            try await Task.sleep(for: .milliseconds(5))
        }
        link.answer = { [self] _ in state { $0.phase = .notStarted; $0.unavailable = .noCall } }
        test.opened()
        while sent(link).count < 3 { try await Task.sleep(for: .milliseconds(2)) }
        #expect(sent(link).allSatisfy { $0.action == .get } && test.unavailable == .noCall)
        link.answer = { [self] _ in state { $0.phase = .running; $0.step = .headset; $0.leftS = 12 } }
        await test.start()
        #expect(test.isRunning && test.state?.leftS == 12 && sent(link).contains { $0.action == .start })
        let before = sent(link).count
        while sent(link).count < before + 3 { try await Task.sleep(for: .milliseconds(2)) }
        #expect(pauses.withLock { $0 }.contains(.seconds(1)))
        await test.stop()
        test.closed()
        try await Task.sleep(for: .milliseconds(30))
        let after = sent(link).count
        try await Task.sleep(for: .milliseconds(60))
        #expect(sent(link).count == after)
    }

    @Test func whatWasHeardIsAskedOnlyWhereItMatters() async {
        let link = FakeLink()
        link.set(.connected(.bluetooth))
        let test = SoundTest(link: link)
        func result(_ step: SBSoundTestState.Step, _ outcome: SBSoundTestState.Outcome) -> SBSoundTestState.Result {
            var result = SBSoundTestState.Result()
            result.step = step
            result.outcome = outcome
            return result
        }
        var confirmed = false
        link.answer = { [self] _ in state { $0.phase = .done; $0.confirmed = confirmed; $0.results = [result(.plain, .works), result(.headset, .works), result(.mute, .noSound)] } }
        await test.start()
        #expect(test.asks(about: .headset) && !test.asks(about: .plain) && !test.asks(about: .mute))
        await test.listened(.headset, silent: false)
        #expect(test.heard[.headset] == false && sent(link).last?.action == .listened && sent(link).last?.step == .headset && sent(link).last?.silent == false)
        confirmed = true
        await test.stop()
        #expect(!test.asks(about: .headset))
        link.answer = { _ in throw LinkError.remote(.unsupported) }
        await test.start()
        #expect(test.problem == .needsUpdate && test.heard.isEmpty)
        test.reset()
        #expect(test.state == nil && test.problem == nil)
    }
}
