import Foundation
import os
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// The sound of a call against the real Kotlin side with invented sound: PCM over TCP, and Opus over a loopback socket in the
/// place of the L2CAP channel, with libopus on both sides (audio.md).
@Suite("Interop audio", .serialized, .enabled(if: KotlinPhone.isEnabled), .timeLimit(.minutes(2)))
struct AudioInteropTests {
    /// A call that was answered here, with sound on the phone's side.
    private func active(_ phone: KotlinPhone, _ app: App) async throws -> String {
        let id = await ringing(phone, app)
        var envelope = SBEnvelope()
        envelope.answerCall.callID = id
        _ = try await app.client.request(envelope)
        await soon("active") { app.calls.last == .active }
        return id
    }

    private func ringing(_ phone: KotlinPhone, _ app: App) async -> String {
        phone.command("ring 1")
        await soon("ring") { app.calls.last == .ringing }
        return app.envelopes.compactMap { if case .callState(let state) = $0.payload { state.callID } else { nil } }.last ?? ""
    }

    private func start() async throws -> (KotlinPhone, App) {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone, speed: 1)
        phone.command("audio on")
        await soon("audio ready") { app.deviceStatuses.last?.callAudioReady == true }
        return (phone, app)
    }

    /// A sine of 800 Hz: whole periods in a frame, so every frame is the same.
    private static let tone: [Int16] = (0..<PCM.samplesPerFrame).map { Int16(8000 * sin(Double($0) * 2 * .pi * 800 / 16_000)) }

    /// How late this Mac was to feed the sound: a busy one makes holes that are nobody's fault.
    private static let latest = OSAllocatedUnfairLock(initialState: Duration.zero)

    /// Runs the channel like the sound hardware: every 20 ms one frame each way. Returns what was heard.
    private func run(_ channel: AudioChannel, frames: Int, isMuted: Bool = false) async throws -> [[Int16]] {
        var heard: [[Int16]] = []
        let begin = ContinuousClock.now
        for i in 0..<frames {
            channel.send(Self.tone, isMuted: isMuted)
            heard.append(channel.playout())
            try await Task.sleep(until: begin + .milliseconds(20) * (i + 1), tolerance: .milliseconds(1))
            let late = ContinuousClock.now - (begin + .milliseconds(20) * (i + 1))
            Self.latest.withLock { $0 = max($0, late) }
        }
        return heard
    }

    @Test func toneThereAndBack() async throws {
        let (phone, app) = try await start()
        phone.command("sound echo")
        let channel = try await app.client.openAudio(callID: active(phone, app))
        let heard = try await run(channel, frames: 250)
        let statistics = channel.statistics
        print("AUDIO sent=\(statistics.sent) received=\(statistics.received) dropped=\(statistics.dropped) target=\(statistics.playoutTarget) \(statistics.playout)")
        #expect(heard.filter { $0 == Self.tone }.count > 200, "the tone comes back unchanged")
        #expect(statistics.received > 230 && statistics.dropped == 0)
        // Muted: the other side gets silence, so silence comes back.
        _ = try await run(channel, frames: 60, isMuted: true)
        #expect(try await run(channel, frames: 40, isMuted: true).filter { $0 == Self.tone }.isEmpty)
        #expect(try await run(channel, frames: 100).suffix(30).filter { $0 == Self.tone }.count > 20)
        await channel.stop()
        await phone.wait("EVENT audio closed")
        #expect(await app.client.state.phase == .connected(.tcp))
    }

    @Test func theToneOfThePhone() async throws {
        let (phone, app) = try await start()
        phone.command("sound tone")
        let channel = try await app.client.openAudio(callID: active(phone, app))
        let heard = try await run(channel, frames: 150)
        #expect(heard.suffix(100).filter { $0.contains { abs(Int($0)) > 500 } }.count > 90)
        // Hung up by the other side: the sound ends too.
        phone.command("hangup")
        #expect(await channel.ended(), "STOP")
    }

    /// What the test phone does: three frames at a time, 60 ms apart.
    @Test func burstsLikeTheTestPhone() async throws {
        let (phone, app) = try await start()
        phone.command("sound echo")
        phone.command("sound pieces 3")
        let channel = try await app.client.openAudio(callID: active(phone, app))
        _ = try await run(channel, frames: 60)
        let heard = try await run(channel, frames: 500)
        let statistics = channel.statistics
        print("AUDIO BURSTS received=\(statistics.received) target=\(statistics.playoutTarget) \(statistics.playout) tone=\(heard.filter { $0 == Self.tone }.count)")
        #expect(heard.filter { $0 == Self.tone }.count > 480)
        #expect(statistics.playout.underruns <= 1 && (3...8).contains(statistics.playoutTarget))
        // The shell server restarts: the connection stays, the sound comes back.
        phone.command("sound fail")
        #expect(try await run(channel, frames: 200).suffix(50).filter { $0 == Self.tone }.count > 40)
        #expect(!channel.isEnded)
        await channel.stop()
    }

    /// No MEDIA while the call is held; the connection stays. A START on a held call is refused.
    @Test func hold() async throws {
        let (phone, app) = try await start()
        phone.command("sound tone")
        let id = try await active(phone, app)
        let channel = try await app.client.openAudio(callID: id)
        _ = try await run(channel, frames: 50)
        phone.command("hold")
        await soon("held") { app.calls.last == .holding }
        _ = try await run(channel, frames: 30, isMuted: true)
        let before = channel.statistics.received
        _ = try await run(channel, frames: 50, isMuted: true)
        #expect(channel.statistics.received == before && !channel.isEnded)
        phone.command("unhold")
        await soon("active") { app.calls.last == .active }
        #expect(try await run(channel, frames: 100).suffix(30).filter { $0.contains { abs(Int($0)) > 500 } }.count > 25)
        phone.command("hold")
        await soon("held") { app.calls.last == .holding }
        await channel.stop()
        await #expect(throws: LinkError.audioUnavailable) { try await app.client.openAudio(callID: id) }
    }

    @Test func dialingHasSoundToo() async throws {
        let (phone, app) = try await start()
        phone.command("calls public")
        await phone.wait("CALLS")
        phone.command("sound tone")
        var envelope = SBEnvelope()
        envelope.placeCall.address = "5550100"
        envelope.placeCall.clientCallID = UUID().uuidString
        envelope.placeCall.subscriptionID = 1
        _ = try await app.client.request(envelope)
        await soon("dialing") { app.calls.last == .dialing }
        let id = app.envelopes.compactMap { if case .callState(let state) = $0.payload { state.callID } else { nil } }.last ?? ""
        let channel = try await app.client.openAudio(callID: id)
        #expect(try await run(channel, frames: 100).suffix(50).filter { $0.contains { abs(Int($0)) > 500 } }.count > 40)
        await channel.stop()
    }

    @Test func refusals() async throws {
        let (phone, app) = try await start()
        await #expect(throws: LinkError.audioUnavailable) { try await app.client.openAudio(callID: "no such call") }
        let id = try await active(phone, app)
        phone.command("audio off")
        await soon { app.deviceStatuses.last?.callAudioReady == false }
        await #expect(throws: LinkError.audioUnavailable) { try await app.client.openAudio(callID: id) }
        phone.command("audio on")
        await soon { app.deviceStatuses.last?.callAudioReady == true }
        let channel = try await app.client.openAudio(callID: id)
        // The end of control is the end of sound; it opens again afterwards.
        phone.command("drop")
        await channel.ended()
        await app.reaches(.connected(.tcp))
        await soon("again") { (try? await app.client.openAudio(callID: id)) != nil }
    }

    // MARK: Opus over the stand-in for L2CAP

    /// Connected over the stand-in radio, and over TCP too with `wifi`.
    private func startOverBLE(mtu: Int = 185, wifi: Bool = false) async throws -> (KotlinPhone, App, BridgeCentral) {
        let phone = try await KotlinPhone()
        let radio = BridgeCentral(phone, mtu: mtu)
        let app = App(speed: 1, radio: radio)
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.ble))
        if wifi {
            app.browser.show([phone.service()])
            await app.reaches(.connected(.tcp))
        }
        phone.command("audio on")
        await soon("audio ready") { app.deviceStatuses.last?.callAudioReady == true }
        return (phone, app, radio)
    }

    private func isLoud(_ frame: [Int16]) -> Bool { frame.contains { abs(Int($0)) > 2000 } }

    @Test(arguments: [23, 185, 517]) func opusThereAndBack(mtu: Int) async throws {
        let (phone, app, _) = try await startOverBLE(mtu: mtu)
        phone.command("sound echo")
        phone.command("sound pieces 3")
        let channel = try await app.client.openAudio(callID: active(phone, app))
        #expect(channel.transport == .ble && channel.codec == .opus)
        let heard = try await run(channel, frames: 250)
        let statistics = channel.statistics
        print("AUDIO OPUS mtu \(mtu): sent=\(statistics.sent) received=\(statistics.received) dropped=\(statistics.dropped) undecodable=\(statistics.undecodable) target=\(statistics.playoutTarget) \(statistics.playout)")
        #expect(heard.suffix(150).filter(isLoud).count > 145 && statistics.undecodable == 0 && statistics.dropped == 0)
        // The same tone: its frequency and level survive both encoders and both buffers.
        let middle = heard.suffix(100).flatMap { $0 }
        let crossings = zip(middle, middle.dropFirst()).count { $0 < 0 && $1 >= 0 }
        #expect(abs(Double(crossings) / (Double(middle.count) / 16_000) - 800) < 20)
        // Muted: silence comes back.
        _ = try await run(channel, frames: 60, isMuted: true)
        #expect(try await run(channel, frames: 40, isMuted: true).filter(isLoud).isEmpty)
        #expect(try await run(channel, frames: 100).suffix(30).filter(isLoud).count > 25)
        await channel.stop()
        await phone.wait("EVENT audio closed")
        #expect(await app.client.state.phase == .connected(.ble))
    }

    /// Bytes for each connection event of 30 or 15 ms: the phone's own sender is limited by them.
    @Test(arguments: ["512 30", "182 15", "251 30"]) func opusOverASlowRadio(radio: String) async throws {
        let (phone, app, _) = try await startOverBLE()
        phone.command("sound tone")
        phone.command("sound pieces 3")
        phone.command("radio \(radio)")
        let channel = try await app.client.openAudio(callID: active(phone, app))
        let heard = try await run(channel, frames: 400)
        let statistics = channel.statistics
        print("AUDIO OPUS radio \(radio): received=\(statistics.received) target=\(statistics.playoutTarget) \(statistics.playout) loud=\(heard.suffix(200).filter(isLoud).count)/200")
        #expect(heard.suffix(200).filter { $0.contains { abs(Int($0)) > 500 } }.count > (radio == "251 30" ? 120 : 190) && statistics.undecodable == 0)
        phone.command("radio stall 1000")
        _ = try await run(channel, frames: 100)
        #expect(try await run(channel, frames: 100).suffix(30).filter { $0.contains { abs(Int($0)) > 500 } }.count > 18, "it comes back")
        #expect(!channel.isEnded)
        await channel.stop()
    }

    /// C-04 and C-05 against the real phone side: the call goes on, the sound goes on on the other way.
    @Test func wifiIsCutDuringACall() async throws {
        let (phone, app, _) = try await startOverBLE(wifi: true)
        phone.command("sound tone")
        let id = try await active(phone, app)
        let first = try await app.client.openAudio(callID: id)
        #expect(first.transport == .tcp)
        // Before there is a second connection: as in version 1.
        _ = try await run(first, frames: 50)
        let begin = ContinuousClock.now
        phone.command("cut wifi")
        #expect(await first.ended() == false)
        let noticed = ContinuousClock.now - begin
        let second = try await app.client.openAudio(callID: id)
        #expect(second.transport == .ble)
        var frames = 0
        while !isLoudEnough(second.playout()), frames < 200 {
            second.send(Self.tone, isMuted: false)
            frames += 1
            try await Task.sleep(for: .milliseconds(20))
        }
        print("GAP interop wifi cut: noticed after \(noticed.ms) ms, sound again after \((ContinuousClock.now - begin).ms) ms")
        #expect(ContinuousClock.now - begin < .seconds(2) && frames < 200)
        #expect(app.calls.last == .active && !app.calls.contains(.ended))
        #expect(await app.client.state.phase == .connected(.ble))
        // Wi-Fi comes back: control goes there, the sound stays where it is for a while.
        phone.command("mend wifi")
        app.browser.show([phone.service(name: "again")])
        await app.reaches(.connected(.tcp))
        #expect(try await run(second, frames: 60).suffix(20).filter(isLoudEnough).count > 15 && !second.isEnded)
        await second.stop()
    }

    @Test func bluetoothIsCutDuringACall() async throws {
        let (phone, app, radio) = try await startOverBLE()
        phone.command("sound tone")
        let id = try await active(phone, app)
        let first = try await app.client.openAudio(callID: id)
        #expect(first.transport == .ble)
        app.browser.show([phone.service()])
        await app.reaches(.connected(.tcp))
        _ = try await run(first, frames: 60)
        let begin = ContinuousClock.now
        phone.command("cut ble")
        radio.dropLink()
        #expect(await first.ended() == false)
        let second = try await app.client.openAudio(callID: id)
        #expect(second.transport == .tcp)
        #expect(try await run(second, frames: 60).suffix(20).filter(isLoudEnough).count > 15)
        print("GAP interop ble cut: \((ContinuousClock.now - begin).ms) ms until the test saw 1.2 s of sound")
        #expect(app.calls.last == .active && !app.calls.contains(.ended))
        phone.command("mend ble")
        await soon("Bluetooth comes back") { await app.client.state.open == [.tcp, .ble] }
        #expect(!second.isEnded)
        await second.stop()
    }

    // MARK: Two ways

    /// A call on both, with the second connection open. Wi-Fi goes through something that can fail.
    private func startOnBoth() async throws -> (KotlinPhone, App, Proxy, AudioChannel) {
        let phone = try await KotlinPhone()
        let app = App(speed: 1, radio: BridgeCentral(phone))
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.ble))
        let proxy = try await Proxy(to: phone.port)
        app.browser.show([phone.service(port: proxy.port)])
        await app.reaches(.connected(.tcp))
        phone.command("audio on")
        await soon("audio ready") { app.deviceStatuses.last?.callAudioReady == true }
        phone.command("sound tone")
        phone.command("sound pieces 3")
        let channel = try await app.client.openAudio(callID: active(phone, app))
        #expect(channel.transport == .tcp)
        for _ in 0..<40 where channel.open.count < 2 { _ = try await run(channel, frames: 10) }
        #expect(channel.open == [.tcp, .ble] && channel.flowing == [.tcp])
        return (phone, app, proxy, channel)
    }

    /// The longest time without the phone's tone, in ms.
    private func hole(_ heard: [[Int16]]) -> Int {
        var longest = 0, now = 0
        for frame in heard {
            now = isLoudEnough(frame) ? 0 : now + 20
            longest = max(longest, now)
        }
        return longest
    }

    /// What the phone made up so far of this side's sound.
    private func madeUp(_ phone: KotlinPhone) async -> Int {
        let before = phone.lines("SOUND ").count
        phone.command("sound")
        await soon("stats") { phone.lines("SOUND ").count > before }
        return phone.lines("SOUND ").last!.split(separator: " ").first { $0.hasPrefix("concealed=") }.flatMap { Int($0.dropFirst(10)) } ?? -1
    }

    private enum Trouble: String, CaseIterable { case cut, stall, slow, jitter }

    @Test(arguments: Trouble.allCases) private func wifiFailsAndTheSoundGoesOn(_ trouble: Trouble) async throws {
        let (phone, app, proxy, channel) = try await startOnBoth()
        _ = try await run(channel, frames: 50)
        let before = await madeUp(phone)
        switch trouble {
        case .cut: phone.command("cut wifi")
        case .stall: proxy.air { $0.isStalled = true }
        case .slow: proxy.air { $0.rate = 150 }
        case .jitter: proxy.air { $0.jitter = 220 }
        }
        let heard = try await run(channel, frames: 300)
        let there = await madeUp(phone) - before
        let way = await app.client.state.sound
        print("GAP interop two ways, Wi-Fi \(trouble.rawValue): \(hole(heard)) ms here, \(there * 20) ms made up there, now \(channel.transport), \(channel.statistics.playout), \(String(describing: way))")
        #expect(!channel.isEnded && channel.transport == .ble && way?.kind == .ble)
        #expect(hole(heard) <= 500 && there <= 40)
        #expect(hole(Array(heard.suffix(100))) <= 60)
        #expect(app.calls.last == .active)
        await channel.stop()
        await phone.wait("EVENT audio closed")
    }

    /// Back and forth, with a tone in both directions, by the rule of audio.md alone.
    @Test func changesUnderLoad() async throws {
        let (phone, app, _, channel) = try await startOnBoth()
        await app.client.stopCarrying()
        _ = try await run(channel, frames: 50)
        let before = await madeUp(phone)
        let at = channel.statistics
        Self.latest.withLock { $0 = .zero }
        var heard: [[Int16]] = []
        var kind = TransportKind.tcp
        for i in 0..<24 {
            let other: TransportKind = kind == .tcp ? .ble : .tcp
            await channel.setFlow(true, on: other)
            heard += try await run(channel, frames: 20 + i % 5)
            await channel.setFlow(false, on: kind)
            channel.setPrimary(other)
            kind = other
            heard += try await run(channel, frames: 10 + i % 7)
        }
        let there = await madeUp(phone) - before
        let now = channel.statistics
        print("CHANGES interop: 24 of them, hole \(hole(heard)) ms here, \(there * 20) ms made up there, \(now.playout), this Mac late by \(Self.latest.withLock { $0 }.ms) ms")
        #expect(!channel.isEnded && channel.open == [.tcp, .ble] && now.undecodable == 0)
        guard Self.latest.withLock({ $0 }) < .milliseconds(60) else { return await channel.stop() }
        #expect(hole(heard) <= 40 && there <= 12 && now.undecodable == 0)
        #expect(now.playout.underruns - at.playout.underruns <= 1)
        await channel.stop()
    }

    /// The real phone closes what does not fit, and the sound does not notice.
    @Test func joinsThatDoNotFit() async throws {
        let (phone, app, _, channel) = try await startOnBoth()
        await app.client.stopCarrying()
        // A third connection takes the place of the one on the same way, as in version 1.
        let sessions = await app.client.sessions
        let runner = try #require(sessions[.ble]?.runner)
        var opened = try? await app.client.connectAudio(via: runner)
        if opened == nil {
            print("THIRD", await app.client.state, app.history.suffix(12), phone.lines("EVENT ").suffix(12))
            opened = try await app.client.connectAudio(via: runner)
        }
        let link = try #require(opened)
        try await link.send(AudioMessage.join(.opus, callID: "no such call").encoded())
        var count = 0
        for await _ in link.frames { count += 1 }
        #expect(count == 0)
        await soon("the older one of that way is gone") { channel.open == [.tcp] }
        #expect(hole(Array(try await run(channel, frames: 100).suffix(80))) <= 20 && !channel.isEnded)
        await channel.stop()
    }

    /// Ping.use: what the phone says by itself comes on the session that was asked for.
    @Test func messagesFollow() async throws {
        let (phone, app, _, channel) = try await startOnBoth()
        await channel.stop()
        func session(of text: String) -> UInt64? { app.sessions(of: text).last }
        for (kind, text) in [(TransportKind?.some(.ble), "on Bluetooth"), (nil, "by the rule")] {
            await app.client.prefer(kind)
            let active = await app.client.state.activeSession
            await soon("the phone knows") { await app.client.sessions[kind ?? .tcp]?.number == active }
            try await Task.sleep(for: .milliseconds(300))
            phone.command("sms \(text)")
            await soon("it comes") { session(of: text) != nil }
            #expect(session(of: text) == active)
        }
    }

    private func isLoudEnough(_ frame: [Int16]) -> Bool { frame.contains { abs(Int($0)) > 500 } }
}
