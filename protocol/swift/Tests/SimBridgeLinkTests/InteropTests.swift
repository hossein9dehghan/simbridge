import Foundation
import Network
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

/// The real Swift client against the real Kotlin server. Opt-in: `scripts/interop.sh`.
/// One test at a time: each starts a Java process.
@Suite("Interop", .serialized, .enabled(if: KotlinPhone.isEnabled), .timeLimit(.minutes(2)))
struct InteropTests {
    // MARK: - Pairing

    @Test func pairAndState() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        #expect(app.storage.record?.confirmed == true)
        #expect(phone.lines("EVENT paired").count == 1)
        await soon { app.sims.count == 1 && app.deviceStatuses.count == 1 }
        #expect(app.sims[0].sims.map(\.subscriptionID) == [1, 2])
        #expect(app.sims[0].sims.map(\.displayName) == ["Harness 1", "Harness 2"])
        #expect(app.sims[0].defaultSmsSubscriptionID == 1 && app.sims[0].defaultVoiceSubscriptionID == 1)
        #expect(app.deviceStatuses[0].batteryPercent == 80 && !app.deviceStatuses[0].callAudioReady)
        #expect(app.deviceStatuses[0].callAudioUnavailableReason == "not_connected")
        #expect(app.deviceStatuses[0].signals.map(\.level) == [3])
        phone.command("battery 7")
        await soon { app.deviceStatuses.count == 2 }
        phone.command("battery 7")
        #expect(await phone.status() == "STATUS sessions=1 paired=1")
        phone.command("audio on")
        await soon { app.deviceStatuses.count == 3 }
        #expect(app.deviceStatuses.map(\.batteryPercent) == [80, 7, 7])
        #expect(app.deviceStatuses.last?.callAudioReady == true)
        #expect(await phone.status() == "STATUS sessions=1 paired=1")
        #expect(app.sims.count == 1)
    }

    @Test func wrongSecret() async throws {
        let phone = try await KotlinPhone()
        let good = try phone.offer
        let bad = PairingOffer(
            responderStaticKey: good.responderStaticKey, deviceID: good.deviceID, pairingSecret: Data(count: 16),
            expiry: good.expiry
        )
        let app = App()
        app.browser.show([phone.service()])
        try await app.client.start()
        // Long enough for one or two attempts, not for the five that burn the secret.
        await #expect(throws: LinkError.pairingFailed) {
            try await app.client.pair(with: bad.url, timeout: .milliseconds(1000))
        }
        #expect(app.storage.record == nil)
        #expect(phone.lines("EVENT paired").isEmpty)
        #expect((1...4).contains(phone.lines("EVENT connection-ended").count))
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.tcp))
    }

    @Test func fiveWrongSecretsBurnTheCode() async throws {
        let phone = try await KotlinPhone()
        for _ in 0..<5 {
            let peer = try await RawPeer(
                port: phone.port, key: SoftwareStaticKey(), offer: phone.offer, secret: Data(count: 16)
            )
            // R sends ServerFinished, which does not verify.
            await #expect(throws: (any Error).self) { try await peer.hello() }
            peer.socket.close()
        }
        await phone.wait("EVENT connection-ended", count: 5)
        let peer = try await RawPeer(
            port: phone.port, key: SoftwareStaticKey(), offer: phone.offer, secret: phone.offer.pairingSecret
        )
        #expect(try await !peer.handshake())
        // And a new code works.
        let app = App()
        app.browser.show([phone.service()])
        try await app.client.start()
        try await app.client.pair(with: phone.newURL())
        await app.reaches(.connected(.tcp))
    }

    @Test func usedSecret() async throws {
        let phone = try await KotlinPhone()
        let first = try await App.paired(with: phone)
        let second = App()
        second.browser.show([phone.service()])
        try await second.client.start()
        await #expect(throws: LinkError.pairingFailed) {
            try await second.client.pair(with: phone.url, timeout: .seconds(5))
        }
        #expect(await second.client.state.phase == .unpaired && second.storage.record == nil)
        #expect(phone.lines("EVENT paired").count == 1)
        _ = try await first.history()
    }

    @Test func wrongPhone() async throws {
        // The code of one phone, the address of another: it has neither the key nor the secret.
        let phone = try await KotlinPhone()
        let offer = try phone.offer
        let other = PairingOffer(
            responderStaticKey: SoftwareStaticKey().publicKey, deviceID: offer.deviceID,
            pairingSecret: offer.pairingSecret, expiry: offer.expiry
        )
        let app = App()
        app.browser.show([phone.service()])
        try await app.client.start()
        await #expect(throws: LinkError.pairingFailed) {
            try await app.client.pair(with: other.url, timeout: .milliseconds(1000))
        }
        #expect(phone.lines("EVENT opened").isEmpty)
    }

    /// Only R enforces the expiry, and by its own clock; unknown items are ignored.
    @Test func codeFromThePastWithUnknownItems() async throws {
        let phone = try await KotlinPhone()
        let app = App()
        app.browser.show([phone.service()])
        try await app.client.start()
        let parts = phone.url.components(separatedBy: "&e=")
        try await app.client.pair(with: parts[0] + "&new=1&new=2&flag&e=1")
        await app.reaches(.connected(.tcp))
    }

    // MARK: - Reconnecting

    @Test func resumeAfterRestartOfEitherSide() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        // R: new port, new advertisement.
        await phone.restart()
        app.browser.show([phone.service()])
        await phone.wait("EVENT opened TCP", count: 2)
        await app.reaches(.connected(.tcp))
        await soon { app.sims.count == 2 && app.deviceStatuses.count == 2 }
        // I: only the Keychain is left.
        let again = await app.relaunched()
        again.browser.show([phone.service()])
        try await again.client.start()
        await again.reaches(.connected(.tcp))
        await soon { again.sims.count == 1 && again.deviceStatuses.count == 1 }
        #expect(phone.lines("EVENT paired").count == 1)
        #expect(await phone.status() == "STATUS sessions=1 paired=1")
    }

    @Test func unknownKeyAfterUnpair() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        await app.client.stop()
        await phone.wait("EVENT closed TCP")
        phone.command("unpair")
        #expect(await phone.status() == "STATUS sessions=0 paired=0")
        // Without a connection only R's copy is deleted. I is refused without an answer, and keeps trying.
        let ended = phone.lines("EVENT connection-ended TCP HANDSHAKE_FAILED").count
        try await app.client.start()
        await phone.wait("EVENT connection-ended TCP HANDSHAKE_FAILED", count: ended + 3)
        #expect(phone.lines("EVENT opened").count == 1)
        #expect(app.storage.record != nil)
        // Its owner unpairs it and scans a new code.
        try await app.client.unpair()
        try await app.client.pair(with: phone.newURL())
        await app.reaches(.connected(.tcp))
    }

    // MARK: - Messages

    @Test func smsInWithBurst() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        phone.command("sms سلام دنیا 👋")
        await soon { app.received.count == 1 }
        #expect(app.received[0].body == "سلام دنیا 👋" && app.received[0].address == "+15550100")
        #expect(app.received[0].box == .inbox && app.received[0].threadID == 1)
        phone.command("burst 150")
        await soon { app.received.count == 151 }
        #expect(app.received.dropFirst().map(\.body) == (1...150).map { "Harness burst \($0)" })
        #expect(Set(app.received.map(\.id)).count == 151)
        // Everything was acknowledged: nothing comes again on a new session, also not to a new process.
        await phone.wait("EVENT response TCP ACK", count: 151)
        await phone.restart()
        let again = await app.relaunched()
        again.browser.show([phone.service()])
        try await again.client.start()
        await again.reaches(.connected(.tcp))
        _ = try await again.history(limit: 1)
        #expect(again.received.isEmpty)
        phone.command("sms last")
        await soon { again.received.count == 1 }
    }

    @Test func smsOut() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        #expect(try await app.client.request(app.sms("a", "سلام")).payload == .ack(SBAck()))
        await soon { app.states(of: "a") == [.queued, .sent, .delivered] }
        #expect(app.statuses.first { $0.state == .sent }?.messageID ?? 0 > 0)
        _ = try await app.client.request(app.sms("b", "x #fail"))
        await soon { app.states(of: "b") == [.queued, .failed] }
        #expect(app.statuses.last?.errorCode == 1)
        // The same id again is not sent again, and the status not delivered again.
        _ = try await app.client.request(app.sms("a", "سلام"))
        _ = try await app.client.request(app.sms("c", String(repeating: "x", count: 1600), sim: 2))
        await soon { app.states(of: "c").last == .delivered }
        #expect(phone.lines("SEND ").map { $0.replacingOccurrences(of: "SEND ", with: "") } == [
            "subscription=1 parts=1 characters=4", "subscription=1 parts=1 characters=7",
            "subscription=2 parts=10 characters=1600",
        ])
        #expect(app.states(of: "a") == [.queued, .sent, .delivered])

        func code(_ envelope: SBEnvelope) async -> SBError.Code? {
            do {
                _ = try await app.client.request(envelope)
                return nil
            } catch LinkError.remote(let code) {
                return code
            } catch {
                return .unspecified
            }
        }
        #expect(await code(app.sms("d", "x", sim: 9)) == .notFound)
        #expect(await code(app.sms("", "x")) == .invalidArgument)
        #expect(await code(app.sms("e", "")) == .invalidArgument)
        #expect(await code(app.sms("f", "x", to: "")) == .invalidArgument)
        #expect(await code(app.sms("g", String(repeating: "x", count: 1601))) == .invalidArgument)
        for payload: SBEnvelope.OneOf_Payload in [
            .markThreadRead(.init()), .contactsSyncRequest(.init()), .callLogSyncRequest(.init()),
        ] {
            var envelope = SBEnvelope()
            envelope.payload = payload
            #expect(await code(envelope) == .unsupported)
        }
        #expect(phone.lines("SEND ").count == 3)
        #expect(await app.client.state.phase == .connected(.tcp))
    }

    @Test func historyPaging() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        let pages = try await app.allHistory(limit: 7)
        #expect(pages.map(\.messages.count) == [7, 7, 7, 7, 7, 7, 3])
        let all = pages.flatMap(\.messages)
        #expect(Set(all.map(\.id)).count == 45 && all.map(\.dateMs) == all.map(\.dateMs).sorted(by: >))
        #expect(all.filter { $0.box == .sent }.count == 15)
        let threads = try await [app.allHistory(limit: 4, thread: 1), app.allHistory(limit: 4, thread: 2)]
        #expect(threads.map { $0.flatMap(\.messages).count } == [22, 23])
        await #expect(throws: LinkError.remote(.invalidArgument)) { try await app.history(thread: -1) }
        #expect(try await app.history(before: 1).messages.isEmpty)
        // Default and largest page.
        #expect(try await app.history().messages.count == 45)

        phone.command("rows 500 1000")
        await phone.wait("ROWS 500")
        let large = try await app.allHistory(limit: 200)
        #expect(large.flatMap(\.messages).count == 545)
        #expect(Set(large.flatMap(\.messages).map(\.id)).count == 545)
        // Every page also fits in a GATT message.
        for page in large { #expect(try (page.serializedBytes() as Data).count + 64 <= TransportLimits.maxGattMessage) }
        #expect(large.count > 10)
    }

    // MARK: - Broken connections

    @Test func dropAndResend() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone, acks: .never)
        phone.command("burst 5")
        await soon { app.received.count == 5 }
        _ = try await app.client.request(app.sms("a", "x"))
        await soon { app.states(of: "a") == [.queued, .sent, .delivered] }
        // Nothing was stored yet. The phone sends all of it again, the app sees none of it twice.
        for round in 1...3 {
            phone.command("drop")
            await phone.wait("EVENT opened TCP", count: 1 + round)
            await app.reaches(.connected(.tcp))
        }
        _ = try await app.history(limit: 1)
        #expect(app.received.count == 5 && app.states(of: "a") == [.queued, .sent, .delivered])
        // Stored now: each Ack goes where the last copy came from.
        for incoming in app.incoming { await incoming.acknowledge() }
        _ = try await app.history(limit: 1)
        // Nothing is left to send, also not to an app that remembers nothing.
        let again = await app.relaunched()
        again.browser.show([phone.service()])
        try await again.client.start()
        await again.reaches(.connected(.tcp))
        _ = try await again.history(limit: 1)
        #expect(again.received.isEmpty && again.statuses.isEmpty)
    }

    @Test func notStoredComesAgainAfterARelaunch() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone, acks: .never)
        phone.command("burst 3")
        await soon { app.received.count == 3 }
        await app.incoming.first { $0.envelope.smsReceived.message.body == "Harness burst 1" }?.acknowledge()
        await phone.wait("EVENT response TCP ACK")
        let again = await app.relaunched()
        again.browser.show([phone.service()])
        try await again.client.start()
        await soon { again.received.count == 2 }
        #expect(again.received.map(\.body) == ["Harness burst 2", "Harness burst 3"])
    }

    /// The connection breaks at every kind of place, with traffic in both directions.
    @Test func nothingIsLostOrDuplicated() async throws {
        let phone = try await KotlinPhone()
        let proxy = try await Proxy(to: phone.port)
        let app = try await App.paired(with: phone, port: proxy.port)
        var budgets = (0..<24).map { 400 + $0 * 120 } // small enough that the traffic always meets more than 10
        budgets.shuffle()
        proxy.limit(budgets)
        proxy.cut()
        phone.command("burst 200")
        for id in 1...20 {
            // The app repeats what has no answer; the id makes that safe.
            var tries = 0
            while (try? await app.client.request(app.sms("id-\(id)", "out \(id)"), timeout: .seconds(20))) == nil {
                tries += 1
                try #require(tries < 500)
                // A new advertisement ends the pause after a failure.
                if tries.isMultiple(of: 5) { app.browser.show([phone.service(port: proxy.port, name: "\(id) \(tries)")]) }
                try await Task.sleep(for: .milliseconds(20))
            }
        }
        await soon("\(app.received.count) received, \(proxy.accepted) connections") {
            app.received.count >= 200 && (1...20).allSatisfy { app.states(of: "id-\($0)").last == .delivered }
        }
        #expect(app.received.map(\.body).sorted() == (1...200).map { "Harness burst \($0)" }.sorted())
        #expect(phone.lines("SEND ").count == 20)
        for id in 1...20 {
            let states = app.states(of: "id-\(id)")
            #expect(Set(states).count == states.count && states == states.sorted { $0.rawValue < $1.rawValue })
        }
        #expect(proxy.accepted > 10)
        // The end of it is acknowledged too, once the connections last.
        proxy.limit([])
        let opened = phone.lines("EVENT opened TCP").count
        proxy.cut()
        app.browser.show([phone.service(port: proxy.port, name: "last")])
        await phone.wait("EVENT opened TCP", count: opened + 1)
        await app.reaches(.connected(.tcp))
        _ = try await app.history(limit: 1)
        #expect(app.received.count == 200 && phone.lines("SEND ").count == 20)
        let again = await app.relaunched()
        again.browser.show([phone.service()])
        try await again.client.start()
        await again.reaches(.connected(.tcp))
        _ = try await again.history(limit: 1)
        #expect(again.received.isEmpty && again.statuses.isEmpty)
    }

    /// Android gives the id of a deleted message to the next one.
    @Test func reusedMessageID() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        phone.command("sms first")
        await soon { app.received.count == 1 }
        await phone.wait("EVENT response TCP ACK")
        phone.command("delete")
        await phone.wait("DELETED")
        phone.command("sms second")
        await soon { app.received.count == 2 }
        #expect(app.received.map(\.body) == ["first", "second"])
        #expect(app.received[0].id == app.received[1].id)
        // The same while the phone is away.
        await app.client.stop()
        await phone.wait("EVENT closed TCP")
        phone.command("delete")
        // As the content observer does: it looks between the two.
        _ = await phone.status()
        _ = await phone.status()
        phone.command("sms third")
        await phone.wait("RECEIVED", count: 3)
        try await app.client.start()
        await soon { app.received.count == 3 }
        #expect(app.received.last?.body == "third" && app.received.last?.id == app.received[0].id)
    }

    // MARK: - Pings and idle sessions

    /// I does not ping in this time (iOS suspended it, as it were): R's pings and I's Pongs keep the session.
    @Test func pingsOfTheAndroidPhoneKeepTheSession() async throws {
        let phone = try await KotlinPhone(ping: 300, idle: 1000)
        let app = try await App.paired(with: phone, speed: 1)
        try await Task.sleep(for: .seconds(4))
        #expect(await app.client.state.phase == .connected(.tcp))
        #expect(phone.lines("EVENT closed").isEmpty && phone.lines("EVENT opened").count == 1)
    }

    /// R does not ping in this time: I's pings and R's Pongs keep the session on both sides.
    @Test func pingsOfTheIPhoneKeepTheSession() async throws {
        let phone = try await KotlinPhone(ping: 60_000, idle: 2000)
        let app = try await App.paired(with: phone, speed: 20) // 0.75 s and 2.25 s
        try await Task.sleep(for: .seconds(6))
        #expect(await app.client.state.phase == .connected(.tcp))
        #expect(phone.lines("EVENT closed").isEmpty && phone.lines("EVENT opened").count == 1)
    }

    @Test func androidPhoneClosesASilentSession() async throws {
        let phone = try await KotlinPhone(ping: 300, idle: 1000)
        let app = try await App.paired(with: phone, speed: 1)
        let key = try app.storage.record.map { try SoftwareKeys().restore(handle: $0.staticKeyHandle) }!
        await app.client.stop()
        await phone.wait("EVENT closed TCP")
        let silent = try await RawPeer(port: phone.port, key: key, offer: phone.offer)
        try await silent.handshake()
        let start = ContinuousClock.now
        var pings: [SBEnvelope] = []
        while let envelope = try await silent.receive() { if case .ping = envelope.payload { pings.append(envelope) } }
        let lasted = ContinuousClock.now - start
        #expect(lasted > .milliseconds(850) && lasted < .seconds(4))
        #expect(pings.count == 3)
        #expect(pings.allSatisfy { $0.requestID != 0 && $0.inReplyTo == 0 && $0.ping.sentAtMs != 0 })
        await phone.wait("EVENT closed TCP IDLE_TIMEOUT")
        // Anything valid keeps it, also what is ignored. Sending is not receiving: R pushes all the time here.
        let odd = try await RawPeer(port: phone.port, key: key, offer: phone.offer)
        try await odd.handshake()
        for i in 0..<8 {
            try await Task.sleep(for: .milliseconds(300))
            var late = SBEnvelope()
            late.inReplyTo = 4_000_000
            late.ack = SBAck()
            try await odd.send(late)
            phone.command("battery \(i)")
        }
        #expect(phone.lines("EVENT closed TCP IDLE_TIMEOUT").count == 1)
        for i in 20..<40 where phone.lines("EVENT closed TCP IDLE_TIMEOUT").count == 1 {
            phone.command("battery \(i)")
            try await Task.sleep(for: .milliseconds(150))
        }
        #expect(phone.lines("EVENT closed TCP IDLE_TIMEOUT").count == 2)
    }

    @Test func iPhoneClosesASilentSessionAndComesBack() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone, speed: 20) // 2.25 s
        phone.freeze()
        let start = ContinuousClock.now
        await soon { await app.client.state.phase != .connected(.tcp) }
        let lasted = ContinuousClock.now - start
        #expect(lasted > .milliseconds(1500) && lasted < .seconds(6))
        await #expect(throws: LinkError.notConnected) { try await app.client.send(app.sms("x", "x")) }
        phone.thaw()
        await app.reaches(.connected(.tcp))
        _ = try await app.client.request(app.sms("a", "x"))
    }

    @Test func handshakeTimeout() async throws {
        let phone = try await KotlinPhone(handshake: 700)
        let start = ContinuousClock.now
        let mute = try await LocalSocket.open(phone.port)
        #expect(try await mute.receive() == nil)
        #expect(ContinuousClock.now - start > .milliseconds(600))
        await phone.wait("EVENT connection-ended TCP HANDSHAKE_TIMEOUT")
    }

    // MARK: - Unpair

    @Test func unpairByTheIPhone() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        for round in 1...3 {
            try await app.client.unpair()
            #expect(app.storage.record == nil)
            await app.reaches(.unpaired)
            await phone.wait("EVENT unpaired-by-peer", count: round)
            await phone.wait("EVENT closed TCP UNPAIRED", count: round)
            #expect(await phone.status() == "STATUS sessions=0 paired=0")
            try await app.client.pair(with: phone.newURL())
            await app.reaches(.connected(.tcp))
        }
        // The old key is gone, and nothing of the old pairing is sent to the new one.
        #expect(await phone.status() == "STATUS sessions=1 paired=1")
        phone.command("sms new")
        await soon { app.received.map(\.body) == ["new"] }
    }

    @Test func unpairByTheAndroidPhone() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        for round in 1...3 {
            // Records on their way in both directions must not cost the Unpair.
            phone.command("burst 20")
            let noise = Task { for i in 0..<20 { _ = try? await app.client.send(app.sms("n\(round)-\(i)", "x")) } }
            phone.command("unpair")
            await app.reaches(.unpaired)
            await noise.value
            #expect(app.storage.record == nil)
            #expect(await phone.status() == "STATUS sessions=0 paired=0")
            await phone.wait("EVENT closed TCP UNPAIRED", count: round)
            try await app.client.pair(with: phone.newURL())
            await app.reaches(.connected(.tcp))
        }
        #expect(app.storage.state.withLock { $0.deletes } == 3)
        #expect(phone.lines("EVENT unpaired-by-peer").isEmpty)
    }

    // MARK: - Audio

    private func echo(_ audio: AudioLink, frames count: Int) async throws {
        var frames = audio.frames.makeAsyncIterator()
        for i in 0..<count {
            let frame = Data((0..<(20 + i % 100)).map { UInt8(truncatingIfNeeded: $0 &+ i) })
            try await audio.send(frame)
            #expect(await frames.next() == frame)
        }
    }

    @Test func audioOverTCP() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        let first = try await app.client.openAudio()
        try await echo(first, frames: 300)
        #expect(phone.lines("EVENT audio opened TCP").count == 1)
        // Control goes on next to it.
        _ = try await app.history(limit: 1)
        phone.command("sms x")
        await soon { app.received.count == 1 }
        // A second one ends the first.
        let second = try await app.client.openAudio()
        await phone.wait("EVENT audio closed TCP")
        try await echo(second, frames: 50)
        await #expect(throws: LinkError.notConnected) { try await first.send(Data([1])) }
        // The end of control is the end of audio.
        phone.command("drop")
        await phone.wait("EVENT audio closed TCP", count: 2)
        var rest = second.frames.makeAsyncIterator()
        #expect(await rest.next() == nil)
        await app.reaches(.connected(.tcp))
        let third = try await app.client.openAudio()
        try await echo(third, frames: 10)
        await third.close()
        await phone.wait("EVENT audio closed TCP PEER_CLOSED")
        #expect(await app.client.state.phase == .connected(.tcp))
    }

    @Test func audioRules() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        let key = try app.storage.record.map { try SoftwareKeys().restore(handle: $0.staticKeyHandle) }!
        func audio() async throws -> RawPeer {
            try await RawPeer(port: phone.port, key: key, offer: phone.offer, channel: .audio)
        }
        // A newer one replaces the older only after its ClientFinished, and not through a broken one.
        let older = try await audio()
        try await older.handshake()
        await phone.wait("EVENT audio opened")
        let newer = try await audio()
        let finished = try #require(try await newer.hello())
        let broken = try await audio()
        try await broken.send(flipped(try #require(try await broken.hello()), at: 5))
        #expect(await broken.isClosed())
        try await older.send(older.seal(Data([1, 2])))
        #expect(try older.session.opener(for: .audio).open(try #require(await older.socket.readFrame())) == Data([1, 2]))
        try await newer.send(finished)
        #expect(await older.isClosed())
        try await newer.send(newer.seal(Data([3])))
        #expect(try newer.session.opener(for: .audio).open(try #require(await newer.socket.readFrame())) == Data([3]))
        // A control record on it.
        var ping = SBEnvelope()
        ping.requestID = 1
        ping.ping.sentAtMs = 1
        try await newer.send(newer.session.sealer(for: .control).seal(ping.serializedBytes() as Data))
        #expect(await newer.isClosed())
        // Pair mode, and another phone's key.
        let url = await phone.newURL()
        let pairing = try await RawPeer(
            port: phone.port, key: SoftwareStaticKey(), offer: phone.offer,
            secret: PairingOffer(url: url).pairingSecret, channel: .audio
        )
        #expect(try await !pairing.handshake())
        // Without control.
        await app.client.stop()
        await phone.wait("EVENT closed TCP")
        let alone = try await audio()
        try await alone.handshake()
        #expect(await alone.isClosed())
        await phone.wait("EVENT connection-ended TCP AUDIO_WITHOUT_CONTROL")
    }

    // MARK: - Limits and rules

    /// What R must refuse, sent by an initiator that can do anything.
    @Test func androidPhoneEnforcesTheRules() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        let key = try app.storage.record.map { try SoftwareKeys().restore(handle: $0.staticKeyHandle) }!
        await app.client.stop()
        func peer() async throws -> RawPeer { try await RawPeer(port: phone.port, key: key, offer: phone.offer) }
        func open() async throws -> RawPeer {
            let peer = try await peer()
            try await peer.handshake()
            _ = try await peer.receiveUpToPong()
            return peer
        }

        // Before the handshake: 1024 bytes at most, judged by the length alone.
        for (length, closes) in [(1025, true), (0, true), (1 << 31, true)] {
            let early = try await peer()
            var header = Data()
            withUnsafeBytes(of: UInt32(length).bigEndian) { header.append(contentsOf: $0) }
            try await early.socket.write(header)
            #expect(await early.isClosed() == closes)
        }
        for preface: UInt8 in [0x00, 0x42, 0xff] {
            let bad = try await LocalSocket.open(phone.port)
            try await bad.write(Data([preface]))
            #expect(try await bad.receive() == nil)
        }
        // After it: 1 MiB, and not a byte more.
        let large = try await open()
        var request = app.sms("big", "")
        request.requestID = 7
        var size = (1 << 20) - 25
        while true {
            request.sendSms.body = String(repeating: "x", count: size)
            let total = try (request.serializedBytes() as Data).count + 25
            if total == 1 << 20 { break }
            size -= total - (1 << 20)
        }
        try await large.send(request)
        let refused = try await large.receive { $0.inReplyTo == 7 }
        #expect(refused?.error.code == .invalidArgument)
        try await large.socket.write(Data([0, 0x10, 0, 1]))
        #expect(await large.isClosed())
        // Two handshake flights, a tampered record, a replay, a gap, an audio record, garbage that is sealed well.
        for attack in 0..<6 {
            let peer = try await open()
            var ping = peer.ping(1)
            ping.requestID = 1
            let record = try peer.seal(ping.serializedBytes())
            switch attack {
            case 0: try await peer.send(Data([0x01]) + Data(count: 164))
            case 1: try await peer.send(flipped(record, at: 20))
            case 2:
                try await peer.send(record)
                try await peer.send(record)
            case 3: try await peer.send(peer.seal(ping.serializedBytes()))
            case 4: try await peer.send(peer.session.sealer(for: .audio).seal(Data([1])))
            default: try await peer.send(peer.seal(Data([0xff, 0xff, 0xff])))
            }
            #expect(await peer.isClosed(), "attack \(attack)")
        }
        // At most three connections that did not authenticate.
        var pending: [LocalSocket] = []
        for _ in 0..<3 { pending.append(try await LocalSocket.open(phone.port)) }
        try await Task.sleep(for: .milliseconds(300))
        let fourth = try await LocalSocket.open(phone.port)
        #expect(try await fourth.receive() == nil)
        for socket in pending { socket.close() }
        try await Task.sleep(for: .milliseconds(300))
        // A newer session replaces the older only after its ClientFinished.
        let older = try await open()
        let newer = try await peer()
        let finished = try #require(try await newer.hello())
        _ = try await older.receiveUpToPong()
        try await newer.send(finished)
        #expect(await older.isClosed())
        _ = try await newer.receiveUpToPong()
        #expect(phone.lines("ERROR").isEmpty)
    }

    /// The rules for Errors, request ids and replies, as R follows them.
    @Test func errorsAndReplies() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        let key = try app.storage.record.map { try SoftwareKeys().restore(handle: $0.staticKeyHandle) }!
        await app.client.stop()
        let peer = try await RawPeer(port: phone.port, key: key, offer: phone.offer)
        try await peer.handshake()
        #expect(try await peer.receiveUpToPage().count == 3) // CallSnapshot, SimList, DeviceStatus

        // request_id 0.
        var pingZero = peer.ping(0)
        pingZero.ping.sentAtMs = 5
        var unpairZero = SBEnvelope()
        unpairZero.unpair = SBUnpair()
        for bad in [app.sms("z", "x"), pingZero, unpairZero, SBEnvelope()] {
            try await peer.send(bad)
            let answers = try await peer.receiveUpToPage()
            #expect(answers.count == 1)
            #expect(answers.first?.error.code == .invalidArgument && answers.first?.inReplyTo == 0)
            #expect(answers.first?.requestID != 0)
        }
        #expect(await phone.status() == "STATUS sessions=1 paired=1")
        #expect(phone.lines("SEND ").isEmpty)

        // Never an answer to an Error, to a reply, or to something unknown.
        var error = SBEnvelope()
        error.error.code = .internal
        var numbered = error
        numbered.requestID = 50
        var lateError = error
        lateError.inReplyTo = 3_000_000
        var lateAck = SBEnvelope()
        lateAck.requestID = 51
        lateAck.inReplyTo = 3_000_001
        lateAck.ack = SBAck()
        var lateUnpair = unpairZero
        lateUnpair.requestID = 52
        lateUnpair.inReplyTo = 3_000_002
        var pong = SBEnvelope()
        pong.requestID = 53
        pong.pong.pingSentAtMs = 1
        for ignored in [error, numbered, lateError, lateAck, lateAck, lateUnpair, pong] {
            try await peer.send(ignored)
            #expect(try await peer.receiveUpToPage().isEmpty)
        }
        // A payload kind of the future, and a field of the future.
        try await peer.send(peer.seal(Data([0xc2, 0x3e, 0x01, 0x00, 0x08, 0x07])))
        #expect(try await peer.receiveUpToPage().isEmpty)
        #expect(await phone.status() == "STATUS sessions=1 paired=1")

        // An Error for a push counts as handled; an Ack twice changes nothing.
        phone.command("burst 2")
        let pushed = try await peer.receive { $0.payload?.isSMS == true }
        let second = try await peer.receive { $0.payload?.isSMS == true }
        numbered.inReplyTo = try #require(pushed).requestID
        try await peer.send(numbered)
        lateAck.inReplyTo = try #require(second).requestID
        try await peer.send(lateAck)
        try await peer.send(lateAck)
        #expect(try await peer.receiveUpToPage().isEmpty)
        peer.socket.close()
        await phone.wait("EVENT closed TCP", count: 2)
        let again = try await RawPeer(port: phone.port, key: key, offer: phone.offer)
        try await again.handshake()
        #expect(try await again.receiveUpToPage().filter { $0.payload?.isSMS == true }.isEmpty)
        // A repeated reply to a request of the past.
        var answered = app.sms("twice", "x")
        answered.requestID = 60
        try await again.send(answered)
        try await again.send(answered)
        let replies = try await again.receiveUpToPage().filter { $0.inReplyTo == 60 }
        #expect(replies.count == 2 && replies.allSatisfy { $0.payload == .ack(SBAck()) && $0.requestID != 0 })
        #expect(Set(replies.map(\.requestID)).count == 2)
        #expect(phone.lines("SEND ").count == 1)
    }

    /// The same rules, as I follows them.
    @Test func iPhoneFollowsTheRulesForErrorsAndReplies() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        _ = try await app.history(limit: 1)
        let before = app.envelopes.count
        var ping = SBEnvelope()
        ping.ping.sentAtMs = 1
        var status = SBEnvelope()
        status.deviceStatus.batteryPercent = 99
        for bad in [ping, status, SBEnvelope()] { try phone.send(bad) }
        await phone.wait("EVENT response TCP ERROR 0", count: 3)
        var error = SBEnvelope()
        error.error.code = .busy
        var late = SBEnvelope()
        late.requestID = 70
        late.inReplyTo = 3_000_000
        late.ack = SBAck()
        var lateUnpair = late
        lateUnpair.unpair = SBUnpair()
        for ignored in [error, late, late, lateUnpair] { try phone.send(ignored) }
        // A numbered Ping is answered with a Pong, which R's listener does not see.
        ping.requestID = 71
        try phone.send(ping)
        await phone.wait("ENVELOPE 1", count: 8)
        _ = try await app.history(limit: 1)
        #expect(phone.lines("EVENT response").count == 3)
        #expect(app.envelopes.count == before)
        #expect(await app.client.state.phase == .connected(.tcp) && app.storage.record != nil)
        #expect(phone.lines("EVENT closed").isEmpty)
    }

    @Test func largeMessagesOverTCP() async throws {
        let phone = try await KotlinPhone()
        let app = try await App.paired(with: phone)
        // 2 bytes per character: more than GATT allows, less than 1 MiB.
        phone.command("big 400000")
        await soon { app.received.count == 1 }
        #expect(app.received.first?.body == String(repeating: "پ", count: 400_000))
        await #expect(throws: LinkError.messageTooLarge) {
            try await app.client.request(app.sms("a", String(repeating: "x", count: 1 << 20)))
        }
        await #expect(throws: LinkError.remote(.invalidArgument)) {
            try await app.client.request(app.sms("b", String(repeating: "x", count: 1_000_000)))
        }
        _ = try await app.history(limit: 1)
        #expect(phone.lines("EVENT closed").isEmpty)
    }

    // MARK: - Bluetooth, without a radio

    @Test(arguments: [23, 185, 517]) func overGATT(mtu: Int) async throws {
        let phone = try await KotlinPhone()
        let radio = BridgeCentral(phone, mtu: mtu)
        let app = App(speed: mtu == 23 ? 2 : 10, radio: radio)
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.ble))
        await soon { app.sims.count == 1 && app.deviceStatuses.count == 1 }
        #expect(phone.lines("EVENT opened GATT").count == 1)
        _ = try await app.client.request(app.sms("a", String(repeating: "س", count: 500)))
        await soon { app.states(of: "a") == [.queued, .sent, .delivered] }
        phone.command("burst 30")
        await soon { app.received.count == 30 }
        #expect(app.received.map(\.body) == (1...30).map { "Harness burst \($0)" })
        #expect(Set(try await app.allHistory(limit: 20).flatMap(\.messages).map(\.id)).count == 76)
        #expect(radio.largestNotification == min(mtu - 3, 512))
        // Close to 64 KiB, in one message.
        phone.command("big 32000")
        await soon { app.received.count == 31 }
        #expect(app.received.last?.body == String(repeating: "پ", count: 32_000))
        await #expect(throws: LinkError.messageTooLarge) {
            try await app.client.request(app.sms("b", String(repeating: "x", count: 1 << 16)))
        }
        await #expect(throws: LinkError.remote(.invalidArgument)) {
            try await app.client.request(app.sms("c", String(repeating: "x", count: 65_000)), timeout: .seconds(100))
        }
        // Pages fit, although all of it together is far larger.
        if mtu > 23 {
            phone.command("rows 300 1000")
            await phone.wait("ROWS")
            #expect(try await app.allHistory(limit: 200).flatMap(\.messages).count == 377)
        }
        // Reconnect with fresh fragment numbers.
        radio.dropLink()
        await phone.wait("EVENT opened GATT", count: 2)
        await app.reaches(.connected(.ble))
        phone.command("sms again")
        await soon { app.received.last?.body == "again" }
        #expect(phone.lines("EVENT closed").count == 1)
    }

    /// A GATT message above 64 KiB closes, in the direction that only a raw peer can try.
    @Test func gattLimitOfTheAndroidPhone() async throws {
        let phone = try await KotlinPhone()
        let radio = BridgeCentral(phone, mtu: 517)
        let app = App(radio: radio)
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.ble))
        let key = try app.storage.record.map { try SoftwareKeys().restore(handle: $0.staticKeyHandle) }!
        let responder = try phone.offer.responderStaticKey
        await app.client.stop()
        for (total, closes) in [(65_536, false), (65_537, true)] {
            let socket = try await LocalSocket.open(phone.gattPort)
            func op(_ name: String, _ value: Data) async throws {
                var bytes = Data(name.utf8)
                withUnsafeBytes(of: UInt32(value.count).bigEndian) { bytes.append(contentsOf: $0) }
                try await socket.write(bytes + value)
            }
            /// Nil when R disconnected.
            func next() async -> (op: UInt8, value: Data)? {
                guard let header = await socket.read(5),
                      let value = await socket.read(Int(header.readBigEndian(offset: 1, length: 4))) else { return nil }
                return (header[0], value)
            }
            try await op("M", Data([2, 5]))
            try await op("N", Data([1]))
            var initiator = try Initiator(
                mode: .resume, staticKey: key, responderStaticKey: responder, pairingSecret: nil
            )
            var fragmenter = try Fragmenter(limit: 512)
            var reassembler = Reassembler(maxMessageLength: TransportLimits.maxGattMessage)
            for fragment in try fragmenter.fragments(of: initiator.makeClientHello()) { try await op("W", fragment) }
            var finished: Data?
            while finished == nil {
                let (name, value) = try #require(await next())
                guard name == UInt8(ascii: "n"), let message = try reassembler.append(value) else { continue }
                if message[0] == 0x02 { try initiator.receiveServerHello(message) } else {
                    finished = try initiator.receiveServerFinished(message).clientFinished
                }
            }
            for fragment in try fragmenter.fragments(of: finished!) { try await op("W", fragment) }
            await phone.wait("EVENT opened GATT", count: closes ? 3 : 2)
            // Only the first fragment of it: the announced length decides.
            var start = Data([0x82])
            withUnsafeBytes(of: UInt32(total).bigEndian) { start.append(contentsOf: $0) }
            try await op("W", start + Data([0x10]))
            if closes { await phone.wait("EVENT closed GATT PROTOCOL_VIOLATION") }
            try await Task.sleep(for: .milliseconds(300))
            #expect(phone.lines("EVENT closed GATT PROTOCOL_VIOLATION").count == (closes ? 1 : 0))
            socket.close()
            await phone.wait("EVENT closed GATT", count: closes ? 3 : 2)
        }
    }

    /// transport.md, "Sleeping phones": silence closes nothing on Bluetooth, and nobody sends into it.
    @Test func silenceKeepsABluetoothSession() async throws {
        let phone = try await KotlinPhone(ping: 300, idle: 1000)
        let radio = BridgeCentral(phone)
        let app = App(speed: 20, radio: radio)
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.ble))
        try await Task.sleep(for: .milliseconds(500))
        let before = radio.notifications
        // 80 s for this side.
        try await Task.sleep(for: .seconds(4))
        #expect(await app.client.state.phase == .connected(.ble) && phone.lines("EVENT closed").isEmpty)
        #expect(radio.notifications == before)
        phone.command("sms still there")
        await soon { app.received.map(\.body) == ["still there"] }
        #expect(phone.lines("EVENT opened GATT").count == 1)
    }

    /// The second field bug of 2026-11-23: a page of the call log that nobody acknowledged ended the session every 20 s.
    @Test func callLogPushesOverBluetoothAreAcknowledged() async throws {
        let phone = try await KotlinPhone(options: ["--sync"])
        let radio = BridgeCentral(phone)
        let app = App(speed: 1, radio: radio)
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.ble))
        var request = SBEnvelope()
        request.callLogSyncRequest.limit = 200
        #expect(try await app.client.request(request).callLogPage.entries.count == 12)
        phone.command("log missed 1 +15550142")
        await soon { app.envelopes.contains { $0.callLogPage.entries.first?.address == "+15550142" } }
        await phone.wait("EVENT response GATT ACK")
        // What nobody handles is answered too: a SendSms in the wrong direction, and a payload of a later version.
        var odd = SBEnvelope()
        odd.requestID = 900_001
        odd.sendSms.body = "x"
        try phone.send(odd, on: "GATT")
        await phone.wait("EVENT response GATT ERROR")
        // Longer than the phone waits for an Ack.
        try await Task.sleep(for: .seconds(23))
        #expect(phone.lines("EVENT closed").isEmpty && phone.lines("EVENT opened GATT").count == 1)
    }

    /// The phone ends the session and leaves the connection up, as on 2026-11-23: its reset is enough.
    @Test func aResetByThePhoneIsReplaced() async throws {
        let phone = try await KotlinPhone()
        let radio = BridgeCentral(phone)
        let app = App(speed: 1, radio: radio)
        try await app.client.start()
        await app.client.setForeground(false)
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.ble))
        phone.command("drop")
        await phone.wait("EVENT opened GATT", count: 2)
        await app.reaches(.connected(.ble))
        phone.command("sms after the reset")
        await soon { app.received.map(\.body) == ["after the reset"] }
        print("RESET seen: \(radio.resets)")
    }

    /// A phone that stopped without a word (its process is frozen): asked, given up after 5 s, and found again.
    @Test func aFrozenPhoneIsAskedAndReplaced() async throws {
        let phone = try await KotlinPhone()
        let radio = BridgeCentral(phone)
        let app = App(speed: 5, radio: radio)
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.ble))
        await app.client.verify()
        #expect(await app.client.state.phase == .connected(.ble))
        phone.freeze()
        await app.client.verify()
        #expect(await app.client.state.phase != .connected(.ble))
        phone.thaw()
        await app.reaches(.connected(.ble))
        phone.command("sms awake")
        await soon { app.received.map(\.body) == ["awake"] }
    }

    @Test func bothTransports() async throws {
        let phone = try await KotlinPhone()
        let radio = BridgeCentral(phone)
        let app = App(radio: radio)
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.ble))
        await soon { app.sims.count == 1 }
        app.browser.show([phone.service()])
        await app.reaches(.connected(.tcp))
        await soon { app.sims.count == 2 && app.deviceStatuses.count == 2 }
        #expect(await app.client.state.open == [.tcp, .ble])
        #expect(await phone.status() == "STATUS sessions=2 paired=1")

        // Messages go to the active session, calls to both, and arrive once.
        phone.command("sms one")
        for state in ["RINGING", "ACTIVE", "HOLDING", "ACTIVE", "ENDED"] { phone.command("call c \(state)") }
        await soon { app.calls.count == 5 && app.received.count == 1 }
        await phone.wait("EVENT response TCP ACK")
        _ = try await app.history(limit: 1)
        #expect(app.calls == [.ringing, .active, .holding, .active, .ended])
        #expect(phone.lines("EVENT response GATT").isEmpty)

        // Unsolicited messages are accepted on the other session too, and acknowledged there.
        var status = SBEnvelope()
        status.requestID = 900_000
        status.smsStatus.clientMessageID = "elsewhere"
        status.smsStatus.state = .sent
        try phone.send(status, on: "GATT")
        await phone.wait("EVENT response GATT ACK 900000")

        // Wi-Fi goes away in the middle of a call and of a burst.
        phone.command("call d RINGING")
        await soon { app.calls.count == 6 }
        phone.command("burst 60")
        app.browser.show([])
        await app.client.setForeground(false)
        await app.reaches(.connected(.ble))
        phone.command("call d ACTIVE")
        phone.command("sms two")
        await soon { app.received.count == 62 && app.calls.count == 7 }
        #expect(app.received.map(\.body).sorted()
            == (["one", "two"] + (1...60).map { "Harness burst \($0)" }).sorted())
        #expect(app.calls.suffix(2) == [.ringing, .active])
        await soon { app.sims.count == 3 }
        #expect(phone.lines("EVENT opened GATT").count == 1)

        // And back, then Bluetooth fails: nothing happens to Wi-Fi.
        await app.client.setForeground(true)
        app.browser.show([phone.service()])
        await app.reaches(.connected(.tcp))
        radio.setPower(false)
        await phone.wait("EVENT closed GATT")
        phone.command("sms three")
        await soon { app.received.count == 63 }
        _ = try await app.client.request(app.sms("a", "x"))
        radio.setPower(true)
        await phone.wait("EVENT opened GATT", count: 2)
        await soon { await app.client.state.open == [.tcp, .ble] }
        // Unpair ends both.
        phone.command("unpair")
        await app.reaches(.unpaired)
        #expect(await phone.status() == "STATUS sessions=0 paired=0")
        #expect(app.storage.record == nil)
    }

    /// Not acknowledged on Wi-Fi when that breaks: the phone sends it again over Bluetooth, the app sees it once.
    @Test func resendOnTheOtherTransport() async throws {
        let phone = try await KotlinPhone()
        let radio = BridgeCentral(phone)
        let proxy = try await Proxy(to: phone.port)
        let app = App(radio: radio, acks: .never)
        app.browser.show([phone.service(port: proxy.port)])
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await soon { await app.client.state.open == [.tcp, .ble] }
        phone.command("burst 4")
        await soon { app.received.count == 4 }
        app.browser.show([])
        proxy.cut()
        await app.reaches(.connected(.ble))
        await phone.wait("EVENT closed TCP")
        // Stored only now: the Acks of the copies go out on Bluetooth, those of the first copies are lost.
        _ = try await app.history(limit: 1)
        for incoming in app.incoming { await incoming.acknowledge() }
        await phone.wait("EVENT response GATT ACK", count: 4)
        #expect(app.received.count == 4)
        radio.dropLink()
        await phone.wait("EVENT opened GATT", count: 2)
        await app.reaches(.connected(.ble))
        _ = try await app.history(limit: 1)
        #expect(app.received.count == 4 && phone.lines("EVENT response GATT ACK").count == 4)
    }

    @Test func unpairByTheIPhoneOverGATT() async throws {
        let phone = try await KotlinPhone()
        let radio = BridgeCentral(phone, mtu: 23)
        let app = App(radio: radio)
        try await app.client.start()
        for round in 1...2 {
            try await app.client.pair(with: round == 1 ? phone.url : phone.newURL())
            await app.reaches(.connected(.ble))
            try await app.client.unpair()
            await phone.wait("EVENT closed GATT UNPAIRED", count: round)
            #expect(await phone.status() == "STATUS sessions=0 paired=0")
        }
        // The other way.
        try await app.client.pair(with: phone.newURL())
        await app.reaches(.connected(.ble))
        phone.command("unpair")
        await app.reaches(.unpaired)
        #expect(app.storage.record == nil)
    }

    @Test func audioOverL2CAP() async throws {
        let phone = try await KotlinPhone()
        let radio = BridgeCentral(phone)
        let app = App(radio: radio)
        try await app.client.start()
        try await app.client.pair(with: phone.url)
        await app.reaches(.connected(.ble))
        let audio = try await app.client.openAudio()
        try await echo(audio, frames: 200)
        #expect(phone.lines("EVENT audio opened L2CAP").count == 1)
        radio.dropLink()
        await phone.wait("EVENT audio closed L2CAP")
        // Control does not exist on L2CAP.
        let key = try app.storage.record.map { try SoftwareKeys().restore(handle: $0.staticKeyHandle) }!
        let control = try await RawPeer(port: phone.l2capPort, key: key, offer: phone.offer)
        #expect(await control.isClosed())
    }
}

private extension SBEnvelope.OneOf_Payload {
    var isSMS: Bool { if case .smsReceived = self { true } else { false } }
}
