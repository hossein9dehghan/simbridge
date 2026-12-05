import Foundation
import Testing
@testable import SimBridgeProtocol

extension Array where Element == InitiatorSession.Event {
    var chunks: [Data] { compactMap { if case .write(let chunk) = $0 { chunk } else { nil } } }
    var received: [SBEnvelope] { compactMap { if case .received(let envelope) = $0 { envelope } else { nil } } }
    var closeReason: SessionCloseReason? {
        for case .closed(let reason) in self { return reason }
        return nil
    }
}

/// An engine and a phone joined without any transport.
private struct Pair {
    var session: InitiatorSession
    var phone: PhoneSide
    var now: Duration = .zero
    var events: [InitiatorSession.Event] = []

    init(
        framing: LinkFraming = .gatt(limit: 182),
        channel: Channel = .control,
        pair: Bool = false,
        trusted: Data = Fixed.responderStatic.publicKey,
        phoneKey: any StaticKeyAgreement = Fixed.responderStatic,
        phoneSecret: Data? = Fixed.pairingSecret
    ) throws {
        session = try InitiatorSession(
            channel: channel, framing: framing,
            credentials: .init(
                staticKey: Fixed.initiatorStatic, responderStaticKey: trusted,
                pairingSecret: pair ? Fixed.pairingSecret : nil
            ),
            connectedAt: .zero
        )
        phone = try PhoneSide(framing: framing, staticKey: phoneKey, secret: pair ? phoneSecret : nil)
    }

    /// Starts and delivers everything until both sides are quiet.
    mutating func handshake() throws {
        try deliver(session.start(now: now))
    }

    mutating func deliver(_ new: [InitiatorSession.Event]) throws {
        events += new
        for chunk in new.chunks {
            let output = try phone.receive(chunk)
            for reply in output.chunks { try deliver(session.receive(reply, now: now)) }
            for envelope in output.envelopes {
                guard let answer = PhoneSide.answer(to: envelope) else { continue }
                for reply in try phone.seal(answer) { try deliver(session.receive(reply, now: now)) }
            }
        }
    }

    /// Delivers chunks from the phone, returns only the new events.
    mutating func receive(_ chunks: [Data]) -> [InitiatorSession.Event] {
        chunks.flatMap { session.receive($0, now: now) }
    }

    static func established(_ framing: LinkFraming = .gatt(limit: 182)) throws -> Pair {
        var pair = try Pair(framing: framing)
        try pair.handshake()
        #expect(pair.session.isEstablished)
        return pair
    }
}

private func sms(_ body: String, id: UInt64 = 0) -> SBEnvelope {
    var envelope = SBEnvelope()
    envelope.requestID = id
    envelope.sendSms.body = body
    return envelope
}

private let framings: [LinkFraming] = [.gatt(limit: 20), .gatt(limit: 182), .gatt(limit: 512), .tcp]

@Suite("Session engine: handshake", .timeLimit(.minutes(2)))
struct SessionHandshakeTests {
    @Test(arguments: framings) func resume(framing: LinkFraming) throws {
        var pair = try Pair(framing: framing)
        try pair.handshake()
        #expect(pair.session.isEstablished && pair.phone.session != nil)
        // The Ping after ClientFinished brings the first record, which proves the phone accepted it.
        let established = try #require(pair.events.firstIndex(of: .established))
        let confirmed = try #require(pair.events.firstIndex(of: .confirmed))
        #expect(established < confirmed)
        #expect(pair.events.filter { $0 == .confirmed }.count == 1)
    }

    @Test(arguments: [LinkFraming.gatt(limit: 182), .tcp]) func pairMode(framing: LinkFraming) throws {
        var pair = try Pair(framing: framing, pair: true)
        try pair.handshake()
        #expect(pair.phone.initiatorKey == Fixed.initiatorStatic.publicKey)
        #expect(pair.events.contains(.confirmed))
    }

    @Test func prefaceAndFirstMessage() throws {
        for (framing, channel, first) in [
            (LinkFraming.tcp, Channel.control, UInt8(0x43)), (.tcp, .audio, 0x41), (.l2cap, .audio, 0x41),
        ] {
            var pair = try Pair(framing: framing, channel: channel)
            let bytes = pair.session.start(now: .zero).chunks.reduce(Data(), +)
            #expect(bytes.count == 1 + 4 + 165)
            #expect(bytes.prefix(6) == Data([first, 0, 0, 0, 165, 0x01]))
            #expect(bytes[7] == HandshakeMode.resume.rawValue)
        }
        var gatt = try Pair(framing: .gatt(limit: 512))
        #expect(gatt.session.start(now: .zero).chunks[0].prefix(6) == Data([0xc0, 0, 0, 0, 165, 0x01]))
        var pairing = try Pair(framing: .tcp, pair: true)
        #expect(pairing.session.start(now: .zero).chunks[0][7] == HandshakeMode.pair.rawValue)
    }

    @Test func forbiddenCombinations() {
        for (channel, framing, pair) in [
            (Channel.audio, LinkFraming.gatt(limit: 182), false), (.audio, .tcp, true), (.audio, .l2cap, true),
            (.control, .l2cap, true), (.control, .l2cap, false), (.control, .gatt(limit: 19), false),
        ] {
            #expect(throws: SimBridgeError.invalidArgument) {
                _ = try Pair(framing: framing, channel: channel, pair: pair)
            }
        }
    }

    @Test(arguments: framings) func wrongResponderKey(framing: LinkFraming) throws {
        // The phone holds another key than the one from the QR.
        var pair = try Pair(framing: framing, phoneKey: SoftwareStaticKey())
        let hello = pair.session.start(now: .zero)
        try pair.deliver(hello)
        #expect(pair.events.closeReason == .authenticationFailed)
        #expect(!pair.events.contains(.established))
        // No ClientFinished left this side.
        #expect(pair.events.chunks == hello.chunks)
        #expect(pair.phone.session == nil)
    }

    @Test func wrongPairingSecret() throws {
        var pair = try Pair(pair: true, phoneSecret: Data(count: 16))
        try pair.deliver(pair.session.start(now: .zero))
        #expect(pair.events.closeReason == .authenticationFailed)
        #expect(pair.phone.session == nil)
    }

    @Test func tamperedServerMessages() throws {
        // Every byte of ServerHello and ServerFinished matters.
        for index in 0..<(99 + 33) {
            var pair = try Pair(framing: .gatt(limit: 512))
            let replies = try pair.phone.receive(pair.session.start(now: .zero).chunks[0]).chunks
            var changed = replies
            // Skip the 5 bytes of fragment header.
            if index < 99 { changed[0][5 + index] ^= 1 } else { changed[1][5 + index - 99] ^= 1 }
            let events = pair.receive(changed)
            let reason = events.closeReason
            #expect(reason == .authenticationFailed || reason == .protocolViolation)
            #expect(!events.contains(.established) && events.chunks.isEmpty)
        }
    }

    @Test func messagesOutOfOrder() throws {
        // ServerFinished first, ServerHello twice, a record instead of ServerFinished.
        for order in [[1, 0], [0, 0], [0, 2], [2]] {
            var pair = try Pair(framing: .tcp)
            let replies = try pair.phone.receive(pair.session.start(now: .zero).chunks[0]).chunks
            let messages = replies + [try Framing.frame(Data([0x10]) + Data(count: 40))]
            #expect(pair.receive(order.map { messages[$0] }).closeReason == .protocolViolation)
        }
    }

    @Test func dataBeforeStartAndSecondStart() throws {
        var pair = try Pair()
        #expect(pair.session.receive(Data([0xc0]), now: .zero).closeReason == .protocolViolation)
        var twice = try Pair()
        _ = twice.session.start(now: .zero)
        #expect(twice.session.start(now: .zero).closeReason == .protocolViolation)
    }

    @Test func limitBeforeTheHandshake() throws {
        // Announcing 1024 bytes is allowed, 1025 is not, whatever follows.
        for (length, closes) in [(1024, false), (1025, true), (1 << 20, true)] {
            var header = Data()
            withUnsafeBytes(of: UInt32(length).bigEndian) { header.append(contentsOf: $0) }
            var gatt = try Pair()
            _ = gatt.session.start(now: .zero)
            #expect(gatt.receive([Data([0x80]) + header + Data([0x02])]).closeReason
                == (closes ? .protocolViolation : nil))
            var stream = try Pair(framing: .tcp)
            _ = stream.session.start(now: .zero)
            #expect(stream.receive([header]).closeReason == (closes ? .protocolViolation : nil))
        }
        // Still 1024 between ServerHello and ServerFinished.
        var pair = try Pair(framing: .tcp)
        let replies = try pair.phone.receive(pair.session.start(now: .zero).chunks[0]).chunks
        #expect(pair.receive([replies[0], Data([0, 0, 4, 1])]).closeReason == .protocolViolation)
    }

    @Test func emptyMessages() throws {
        var stream = try Pair(framing: .tcp)
        _ = stream.session.start(now: .zero)
        #expect(stream.receive([Data(count: 4)]).closeReason == .protocolViolation)
        var established = try Pair.established(.tcp)
        #expect(established.receive([Data(count: 4)]).closeReason == .protocolViolation)
    }

    @Test func timeout() throws {
        var pair = try Pair()
        #expect(pair.session.nextDeadline == .seconds(10))
        _ = pair.session.start(now: .seconds(1))
        #expect(pair.session.nextDeadline == .seconds(10))
        #expect(pair.session.tick(now: .milliseconds(9999)) == [])
        #expect(pair.session.tick(now: .seconds(10)) == [.closed(.handshakeTimeout)])
        #expect(pair.session.nextDeadline == nil)
    }

    @Test func timeoutBeatsLateDataOnStreams() throws {
        var pair = try Pair(framing: .tcp)
        let replies = try pair.phone.receive(pair.session.start(now: .zero).chunks[0]).chunks
        pair.now = .milliseconds(9999)
        #expect(pair.receive([replies[0]]).isEmpty)
        pair.now = .seconds(10)
        #expect(pair.receive([replies[1]]) == [.closed(.handshakeTimeout)])
        var late = try Pair()
        #expect(late.session.start(now: .seconds(10)) == [.closed(.handshakeTimeout)])
    }

    @Test func trickledBytesDoNotExtendTheTimeout() throws {
        var pair = try Pair(framing: .tcp)
        let replies = try pair.phone.receive(pair.session.start(now: .zero).chunks[0]).chunks
        var closed: SessionCloseReason?
        for (index, byte) in replies[0].enumerated() {
            pair.now = .milliseconds(index * 200)
            closed = closed ?? pair.receive([Data([byte])]).closeReason
        }
        #expect(closed == .handshakeTimeout)
    }

    @Test func streamSplitAtEveryByteAndCoalesced() throws {
        for size in [1, 2, 3, 50, 1000] {
            var pair = try Pair(framing: .tcp)
            let hello = pair.session.start(now: .zero).chunks[0]
            var replies: [Data] = []
            for byte in hello { replies += try pair.phone.receive(Data([byte])).chunks }
            let bytes = replies.reduce(Data(), +)
            var events: [InitiatorSession.Event] = []
            for start in stride(from: 0, to: bytes.count, by: size) {
                events += pair.receive([Data(bytes[start..<min(start + size, bytes.count)])])
            }
            #expect(events.contains(.established))
            #expect(try events.chunks.contains { try pair.phone.receive($0).established })
        }
    }

    @Test func randomChunksNeverEstablish() throws {
        var random = SeededRandom(seed: 4)
        for _ in 0..<500 {
            var pair = try Pair(framing: [.tcp, .gatt(limit: 182)].randomElement(using: &random)!)
            _ = pair.session.start(now: .zero)
            for _ in 0..<10 {
                let events = pair.receive([random.data(Int.random(in: 0...200, using: &random))])
                #expect(!events.contains(.established))
            }
            #expect(!pair.session.isEstablished)
        }
    }
}

@Suite("Session engine: records", .timeLimit(.minutes(2)))
struct SessionRecordTests {
    @Test(arguments: framings) func bothDirections(framing: LinkFraming) throws {
        var pair = try Pair.established(framing)
        let (id, events) = try pair.session.send(sms("سلام"), now: pair.now)
        #expect(id != 0)
        var envelopes: [SBEnvelope] = []
        for chunk in events.chunks { envelopes += try pair.phone.receive(chunk).envelopes }
        #expect(envelopes.map(\.sendSms.body) == ["سلام"])
        #expect(envelopes[0].requestID == id)

        var incoming = SBEnvelope()
        incoming.requestID = 5
        incoming.smsReceived.message.body = String(repeating: "x", count: 3000)
        #expect(pair.receive(try pair.phone.seal(incoming)).received == [incoming])
    }

    @Test(arguments: [LinkFraming.gatt(limit: 182), .tcp]) func tamperEveryByte(framing: LinkFraming) throws {
        var status = SBEnvelope()
        status.requestID = 4
        status.deviceStatus.batteryPercent = 50
        var length = 1
        var index = 0
        while index < length {
            var pair = try Pair.established(framing)
            var record = try pair.phone.session!.sealer(for: .control).seal(status)
            length = record.count
            record[index] ^= 0x01
            let events = pair.receive(try pair.phone.frame(record))
            #expect(events == [.closed(.protocolViolation)])
            index += 1
        }
        #expect(length > 25)
    }

    @Test func replayedSkippedAndForeignRecords() throws {
        var status = SBEnvelope()
        status.requestID = 4
        status.deviceStatus.batteryPercent = 50
        // Replay.
        var pair = try Pair.established()
        let record = try pair.phone.session!.sealer(for: .control).seal(status)
        #expect(pair.receive(try pair.phone.frame(record)).received.count == 1)
        #expect(pair.receive(try pair.phone.frame(record)).closeReason == .protocolViolation)
        #expect(pair.events.contains(.confirmed))
        // Skip.
        pair = try Pair.established()
        _ = try pair.phone.session!.sealer(for: .control).seal(status)
        #expect(pair.receive(try pair.phone.seal(status)).closeReason == .protocolViolation)
        // Audio record on the control channel.
        pair = try Pair.established()
        let audio = try pair.phone.session!.sealer(for: .audio).seal(Data([1]))
        #expect(pair.receive(try pair.phone.frame(audio)).closeReason == .protocolViolation)
        // A record of another connection.
        pair = try Pair.established()
        let other = try Pair.established()
        let foreign = try other.phone.session!.sealer(for: .control).seal(status)
        #expect(pair.receive(try pair.phone.frame(foreign)).closeReason == .protocolViolation)
        // Too short, and a handshake message after the handshake.
        for message in [Data([0x10]), Data(count: 24), Data([0x03]) + Data(count: 32)] {
            pair = try Pair.established()
            #expect(pair.receive(try pair.phone.frame(message)).closeReason == .protocolViolation)
        }
    }

    @Test func authenticButNotAnEnvelope() throws {
        var pair = try Pair.established()
        #expect(pair.receive(try pair.phone.seal(Data([0xff, 0xff, 0xff]))).closeReason == .protocolViolation)
    }

    @Test func limitAfterTheHandshake() throws {
        for (limit, framing) in [(1 << 16, LinkFraming.gatt(limit: 182)), (1 << 20, .tcp)] {
            for (length, closes) in [(limit, false), (limit + 1, true)] {
                var start = Data()
                withUnsafeBytes(of: UInt32(length).bigEndian) { start.append(contentsOf: $0) }
                // ServerHello, ServerFinished and Pong used sequence 0 to 2.
                if framing != .tcp { start = Data([0x83]) + start + Data([0x10]) }
                var pair = try Pair.established(framing)
                #expect(pair.receive([start]).closeReason == (closes ? .protocolViolation : nil))
            }
        }
    }

    @Test(arguments: [LinkFraming.gatt(limit: 182), .tcp]) func largestRecord(framing: LinkFraming) throws {
        var pair = try Pair.established(framing)
        // Find the body that makes the record exactly as large as it may be.
        let limit = framing == .tcp ? 1 << 20 : 1 << 16
        var body = limit - 25 - 20
        var envelope = sms("")
        func size(_ count: Int) throws -> Int {
            envelope.requestID = 1
            envelope.sendSms.body = String(repeating: "x", count: count)
            return try envelope.serializedData().count + 25
        }
        while try size(body + 1) <= limit { body += 1 }
        #expect(try size(body) == limit)

        // One byte more is refused, and no counter is used up by it.
        #expect(throws: SimBridgeError.frameTooLarge) {
            try pair.session.send(sms(String(repeating: "x", count: body + 1)), now: .zero)
        }
        let (_, events) = try pair.session.send(sms(String(repeating: "x", count: body)), now: .zero)
        var got: [SBEnvelope] = []
        for chunk in events.chunks { got += try pair.phone.receive(chunk).envelopes }
        #expect(got.first?.sendSms.body.utf8.count == body)

        let back = pair.receive(try pair.phone.seal(Data(try envelope.serializedData())))
        #expect(back.received.count == 1)
    }

    /// The phone may wait for an answer, and end the session over it.
    @Test func unknownPayloadIsAnsweredWithUnsupported() throws {
        var pair = try Pair.established()
        // Field 1000, length-delimited, then request_id.
        let events = pair.receive(try pair.phone.seal(Data([0xc2, 0x3e, 0x01, 0x00, 0x08, 0x07])))
        #expect(events.received.isEmpty && !pair.session.isClosed)
        let answers = try events.chunks.flatMap { try pair.phone.receive($0).envelopes }
        #expect(answers.map(\.inReplyTo) == [7] && answers.first?.error.code == .unsupported)
        // As a reply it is nothing.
        var reply = Data([0xc2, 0x3e, 0x01, 0x00, 0x08, 0x08, 0x10, 0x63])
        #expect(pair.receive(try pair.phone.seal(reply)) == [])
        reply = Data()
    }

    @Test func closedSessionIsDead() throws {
        var pair = try Pair.established()
        #expect(pair.session.close(.closedLocally) == [.closed(.closedLocally)])
        #expect(pair.session.close(.transportClosed) == [])
        #expect(pair.session.start(now: .zero) == [])
        #expect(pair.session.tick(now: .seconds(100)) == [])
        #expect(pair.receive(try pair.phone.seal(sms("x", id: 3))) == [])
        #expect(throws: SimBridgeError.invalidState) { try pair.session.send(sms("x"), now: .zero) }
        #expect(throws: SimBridgeError.invalidState) { try pair.session.sendAudio(Data([1])) }
    }

    @Test func nothingIsSentBeforeTheHandshake() throws {
        var pair = try Pair()
        #expect(throws: SimBridgeError.invalidState) { try pair.session.send(sms("x"), now: .zero) }
        _ = pair.session.start(now: .zero)
        #expect(throws: SimBridgeError.invalidState) { try pair.session.send(sms("x"), now: .zero) }
    }

    @Test(arguments: [LinkFraming.tcp, .l2cap]) func audio(framing: LinkFraming) throws {
        var pair = try Pair(framing: framing, channel: .audio)
        try pair.handshake()
        #expect(pair.phone.preface == .audio)
        let frame = Data((0..<80).map { UInt8($0) })
        #expect(try pair.phone.receive(pair.session.sendAudio(frame).chunks[0]).audio == [frame])
        #expect(pair.receive(try pair.phone.seal(frame)) == [.confirmed, .audioFrame(frame)])
        #expect(throws: SimBridgeError.invalidState) { try pair.session.send(sms("x"), now: .zero) }
        // No ping and no idle timeout on audio: the spec defines them for the control channel only.
        #expect(pair.session.nextDeadline == nil)
        #expect(pair.session.tick(now: .seconds(1000)) == [])
        #expect(!pair.session.isClosed)
        // A control record on the audio channel.
        let control = try pair.phone.session!.sealer(for: .control).seal(sms("x"))
        #expect(pair.receive(try pair.phone.frame(control)).closeReason == .protocolViolation)
    }

    @Test func prefaceChangedOnTheWayOnlyBreaksTheConnection() throws {
        var pair = try Pair(framing: .tcp, channel: .audio)
        var hello = pair.session.start(now: .zero).chunks[0]
        hello[0] = StreamPreface.control.rawValue
        for reply in try pair.phone.receive(hello).chunks {
            for chunk in pair.session.receive(reply, now: .zero).chunks { _ = try pair.phone.receive(chunk) }
        }
        // The handshake does not cover the preface, but no record opens.
        #expect(pair.session.isEstablished)
        let chunk = try pair.session.sendAudio(Data([1])).chunks[0]
        #expect(throws: SimBridgeError.unexpectedRecordType) { try pair.phone.receive(chunk) }
    }
}

@Suite("Session engine: liveness and requests", .timeLimit(.minutes(2)))
struct SessionLivenessTests {
    private func pings(_ pair: inout Pair, at now: Duration) throws -> Int {
        var count = 0
        for chunk in pair.session.tick(now: now).chunks {
            for envelope in try pair.phone.receive(chunk).envelopes {
                if case .ping = envelope.payload { count += 1 }
            }
        }
        return count
    }

    @Test func pingEvery15sAndCloseAt45s() throws {
        var pair = try Pair.established(.tcp)
        #expect(pair.session.nextDeadline == .seconds(15))
        #expect(try pings(&pair, at: .milliseconds(14999)) == 0)
        #expect(try pings(&pair, at: .seconds(15)) == 1)
        #expect(try pings(&pair, at: .seconds(16)) == 0)
        #expect(pair.session.nextDeadline == .seconds(30))
        #expect(try pings(&pair, at: .seconds(30)) == 1)
        #expect(pair.session.nextDeadline == .seconds(45))
        #expect(pair.session.tick(now: .milliseconds(44999)) == [])
        #expect(pair.session.tick(now: .seconds(45)) == [.closed(.idleTimeout)])
    }

    @Test func pongKeepsItAlive() throws {
        var pair = try Pair.established(.tcp)
        for step in 1...20 {
            pair.now = .seconds(15 * step)
            let events = pair.session.tick(now: pair.now)
            #expect(events.chunks.count == 1)
            try pair.deliver(events)
        }
        #expect(!pair.session.isClosed)
        // The Pongs are not delivered to the app.
        #expect(pair.events.received.isEmpty)
    }

    @Test func sendingAloneDoesNotCountAsAlive() throws {
        var pair = try Pair.established(.tcp)
        for second in stride(from: 5, through: 40, by: 5) {
            _ = try pair.session.send(sms("x"), now: .seconds(second))
        }
        // The phone said nothing: ping even though this side sends all the time.
        #expect(pair.session.nextDeadline == .seconds(15))
        #expect(pair.session.tick(now: .seconds(45)) == [.closed(.idleTimeout)])
    }

    @Test func receivingAloneStillPings() throws {
        // R also closes after 45 s of silence, so a busy phone must hear from us.
        var pair = try Pair.established(.tcp)
        var status = SBEnvelope()
        status.requestID = 4
        status.deviceStatus.batteryPercent = 1
        pair.now = .seconds(14)
        _ = pair.receive(try pair.phone.seal(status))
        #expect(try pings(&pair, at: .seconds(15)) == 1)
    }

    @Test func onlyValidRecordsCountAsReceived() throws {
        let framing = LinkFraming.tcp
        var pair = try Pair.established(framing)
        let bytes = try pair.phone.seal(sms(String(repeating: "x", count: 300), id: 3))
        let chunks = bytes[0].map { Data([$0]) }
        for (index, chunk) in chunks.dropLast().enumerated() {
            pair.now = .seconds(min(44, index * 5))
            #expect(pair.receive([chunk]).isEmpty)
        }
        pair.now = .seconds(45)
        #expect(pair.receive([chunks.last!]) == [.closed(.idleTimeout)])

        // Complete in time, it counts from the moment it was complete.
        pair = try Pair.established(framing)
        pair.now = .seconds(44)
        #expect(pair.receive(try pair.phone.seal(sms("x", id: 3))).received.count == 1)
        #expect(pair.session.tick(now: .seconds(88)).closeReason == nil)
        #expect(pair.session.tick(now: .seconds(89)) == [.closed(.idleTimeout)])
    }

    @Test func handshakeCountsAsReceived() throws {
        var pair = try Pair(framing: .tcp)
        pair.now = .seconds(9)
        for chunk in pair.session.start(now: pair.now).chunks {
            for reply in try pair.phone.receive(chunk).chunks { _ = pair.session.receive(reply, now: pair.now) }
        }
        // No Pong arrived.
        #expect(pair.session.isEstablished)
        #expect(pair.session.tick(now: .milliseconds(53_999)).closeReason == nil)
        #expect(pair.session.tick(now: .seconds(54)) == [.closed(.idleTimeout)])
    }

    // MARK: GATT: sleeping phones

    @Test func silenceNeverClosesGATT() throws {
        var pair = try Pair.established(.gatt(limit: 182))
        #expect(pair.session.nextDeadline == nil, "nothing to wake up for")
        for hours in [1, 24, 24 * 30] { #expect(try pings(&pair, at: .seconds(hours * 3600)) == 0) }
        #expect(!pair.session.isClosed)
        // What arrives then is handled, and nothing is closed before or after it.
        pair.now = .seconds(40 * 24 * 3600)
        let events = pair.receive(try pair.phone.seal(sms("late", id: 3)))
        #expect(events.received.count == 1 && events.closeReason == nil)
        #expect(pair.session.tick(now: pair.now) == [])
    }

    @Test func handshakeOnGATTTakesWhatArrivesLate() throws {
        var pair = try Pair()
        let replies = try pair.phone.receive(pair.session.start(now: .zero).chunks[0]).chunks
        // Woken long after the deadline by the answer itself.
        pair.now = .seconds(3600)
        for reply in replies { #expect(pair.receive([reply]).closeReason == nil) }
        #expect(pair.session.isEstablished)
    }

    /// Without a first record the phone may have refused; nothing else would ever notice on GATT.
    @Test func anUnconfirmedGATTSessionEnds() throws {
        var pair = try Pair()
        for chunk in pair.session.start(now: .zero).chunks {
            for reply in try pair.phone.receive(chunk).chunks { _ = pair.session.receive(reply, now: .seconds(1)) }
        }
        #expect(pair.session.isEstablished && pair.session.nextDeadline == .seconds(11))
        #expect(pair.session.tick(now: .milliseconds(10_999)) == [])
        #expect(pair.session.tick(now: .seconds(11)) == [.closed(.handshakeTimeout)])
    }

    @Test(arguments: [true, false]) func aResetCloses(inTheMiddle: Bool) throws {
        var pair = try Pair.established(.gatt(limit: 20))
        if inTheMiddle {
            let chunks = try pair.phone.seal(sms("a longer text than one fragment", id: 3))
            #expect(pair.receive(Array(chunks.dropLast())).isEmpty)
        }
        #expect(pair.receive([Data([0])]) == [.closed(.reset)])
        // On a stream it is only a byte.
        var stream = try Pair.established(.tcp)
        #expect(stream.receive([Data([0])]).isEmpty)
        // And before the handshake.
        var early = try Pair()
        _ = early.session.start(now: .zero)
        #expect(early.receive([Data([0])]) == [.closed(.reset)])
    }

    @Test func aPingIsAnsweredWithARecord() throws {
        var pair = try Pair.established(.gatt(limit: 182))
        let ping = try pair.session.ping(now: .seconds(50))
        try pair.deliver(ping.events)
        #expect(pair.events.contains(.pong(ping.id)))
    }

    @Test func repliesHaveTheirOwnRequestID() throws {
        var pair = try Pair.established()
        var ping = SBEnvelope()
        ping.requestID = 500
        ping.ping.sentAtMs = 1
        var ids: [UInt64] = []
        for _ in 0..<3 {
            for chunk in pair.receive(try pair.phone.seal(ping)).chunks {
                for pong in try pair.phone.receive(chunk).envelopes {
                    #expect(pong.inReplyTo == 500)
                    ids.append(pong.requestID)
                }
            }
        }
        var ack = SBEnvelope()
        ack.inReplyTo = 500
        ack.ack = SBAck()
        ids.append(try pair.session.send(ack, now: .zero).id)
        #expect(ids.count == 4 && Set(ids).count == 4 && !ids.contains(0) && !ids.contains(500))
    }

    @Test func lateDataAfter45sCloses() throws {
        var pair = try Pair.established(.tcp)
        let chunks = try pair.phone.seal(sms("x", id: 3))
        pair.now = .seconds(45)
        #expect(pair.receive(chunks) == [.closed(.idleTimeout)])
    }

    @Test func pingIsAnswered() throws {
        var pair = try Pair.established()
        var ping = SBEnvelope()
        ping.requestID = 77
        ping.ping.sentAtMs = 123
        let events = pair.receive(try pair.phone.seal(ping))
        #expect(events.received.isEmpty)
        let pong = try #require(try events.chunks.flatMap { try pair.phone.receive($0).envelopes }.first)
        #expect(pong.inReplyTo == 77 && pong.pong.pingSentAtMs == 123 && pong.requestID != 0)
    }

    @Test func requestIDZeroIsInvalidExceptInReplies() throws {
        var pair = try Pair.established()
        func answers(_ envelope: SBEnvelope) throws -> (delivered: [SBEnvelope], answers: [SBEnvelope]) {
            let events = pair.receive(try pair.phone.seal(envelope))
            return (events.received, try events.chunks.flatMap { try pair.phone.receive($0).envelopes })
        }
        var ping = SBEnvelope()
        ping.ping.sentAtMs = 1
        for bad in [sms("x"), ping, SBEnvelope()] {
            let result = try answers(bad)
            #expect(result.delivered.isEmpty && result.answers.count == 1)
            #expect(result.answers[0].error.code == .invalidArgument && result.answers[0].requestID != 0)
            #expect(result.answers[0].error.detail.isEmpty)
        }
        // No endless exchange of Errors.
        var error = SBEnvelope()
        error.error.code = .internal
        #expect(try answers(error) == ([], []))
        // A reply may have request_id 0.
        let id = try pair.session.send(sms("x"), replyWithin: .seconds(5), now: .zero).id
        var ack = SBEnvelope()
        ack.inReplyTo = id
        ack.ack = SBAck()
        let events = pair.receive(try pair.phone.seal(ack))
        #expect(events == [.reply(id, ack)])
        #expect(!pair.session.isClosed)
    }

    @Test func requestAndReply() throws {
        var pair = try Pair.established()
        let (id, events) = try pair.session.send(sms("x"), replyWithin: .seconds(5), now: .zero)
        try pair.deliver(events)
        guard case .reply(let replyID, let reply) = pair.events.last else {
            Issue.record("no reply")
            return
        }
        #expect(replyID == id && reply.payload == .ack(SBAck()))
        // Answered once: the same reply again is ignored.
        var again = SBEnvelope()
        again.inReplyTo = id
        again.ack = SBAck()
        #expect(pair.receive(try pair.phone.seal(again)) == [])
        #expect(!pair.session.isClosed)
        #expect(pair.session.tick(now: .seconds(5)) == [])
    }

    @Test func requestTimesOut() throws {
        var pair = try Pair.established()
        let first = try pair.session.send(sms("x"), replyWithin: .seconds(5), now: .zero).id
        let second = try pair.session.send(sms("x"), replyWithin: .seconds(3), now: .zero).id
        #expect(pair.session.nextDeadline == .seconds(3))
        #expect(pair.session.tick(now: .seconds(3)) == [.requestTimedOut(second)])
        #expect(pair.session.tick(now: .seconds(6)) == [.requestTimedOut(first)])
        var late = SBEnvelope()
        late.inReplyTo = first
        late.ack = SBAck()
        pair.now = .seconds(7)
        #expect(pair.receive(try pair.phone.seal(late)) == [])
        #expect(!pair.session.isClosed)
    }

    @Test func cancelledRequestAndCapacity() throws {
        var pair = try Pair.established()
        var ids: Set<UInt64> = []
        for _ in 0..<RequestTracker.capacity {
            ids.insert(try pair.session.send(sms("x"), replyWithin: .seconds(5), now: .zero).id)
        }
        #expect(ids.count == RequestTracker.capacity && !ids.contains(0))
        #expect(throws: SimBridgeError.tooManyRequests) {
            try pair.session.send(sms("x"), replyWithin: .seconds(5), now: .zero)
        }
        // Messages without a reply are still possible.
        _ = try pair.session.send(sms("x"), now: .zero)
        pair.session.cancelRequest(ids.first!)
        var late = SBEnvelope()
        late.inReplyTo = ids.first!
        late.ack = SBAck()
        #expect(pair.receive(try pair.phone.seal(late)) == [])
        _ = try pair.session.send(sms("x"), replyWithin: .seconds(5), now: .zero)
    }

    @Test func replyToAnUnknownRequestIsIgnored() throws {
        var pair = try Pair.established()
        var call = SBEnvelope()
        call.requestID = 8
        call.inReplyTo = 999
        call.callState.callID = "c"
        #expect(pair.receive(try pair.phone.seal(call)) == [])
        call.unpair = SBUnpair()
        #expect(pair.receive(try pair.phone.seal(call)) == [])
        var error = SBEnvelope()
        error.inReplyTo = 999
        error.error.code = .internal
        #expect(pair.receive(try pair.phone.seal(error)) == [])
    }

    @Test func firstReplyToAMessageNobodyWaitsFor() throws {
        var pair = try Pair.established()
        func replies(to id: UInt64) throws -> [SBEnvelope] {
            var ack = SBEnvelope()
            ack.inReplyTo = id
            ack.ack = SBAck()
            return pair.receive(try pair.phone.seal(ack)).received
        }
        let ids = try (0...RequestTracker.capacity).map { _ in try pair.session.send(sms("x"), now: .zero).id }
        #expect(try replies(to: ids[1]).count == 1)
        #expect(try replies(to: ids[1]).isEmpty)
        // Only the newest are remembered.
        #expect(try replies(to: ids[0]).isEmpty)
        // A reply is not a message that is replied to.
        var ack = SBEnvelope()
        ack.inReplyTo = 5
        ack.ack = SBAck()
        #expect(try replies(to: pair.session.send(ack, now: .zero).id).isEmpty)
    }

    @Test func callerCannotChooseTheRequestID() throws {
        var pair = try Pair.established()
        var envelope = sms("x")
        envelope.requestID = 42
        envelope.inReplyTo = 9
        let (id, events) = try pair.session.send(envelope, now: .zero)
        let sent = try #require(try events.chunks.flatMap { try pair.phone.receive($0).envelopes }.first)
        #expect(id != 42 && sent.requestID == id && sent.inReplyTo == 9)
    }
}
