import Foundation
import Testing
@testable import SimBridgeLink
@testable import SimBridgeProtocol

@Suite("Stream channel", .timeLimit(.minutes(1)))
struct StreamChannelTests {
    /// Two channels joined by bound streams, as two ends of an L2CAP channel.
    private func pair(buffer: Int = 4096) -> (StreamByteChannel, StreamByteChannel) {
        var inA: InputStream?, outA: OutputStream?, inB: InputStream?, outB: OutputStream?
        Stream.getBoundStreams(withBufferSize: buffer, inputStream: &inA, outputStream: &outB)
        Stream.getBoundStreams(withBufferSize: buffer, inputStream: &inB, outputStream: &outA)
        return (StreamByteChannel(input: inA!, output: outA!), StreamByteChannel(input: inB!, output: outB!))
    }

    private func read(_ channel: StreamByteChannel, _ count: Int) async throws -> Data {
        var data = Data()
        while data.count < count, let chunk = try await channel.receive() { data.append(chunk) }
        return data
    }

    @Test func largeTransfersBothWays() async throws {
        let (a, b) = pair()
        var random = SystemRandomNumberGenerator()
        let data = Data((0..<1_200_000).map { _ in UInt8.random(in: 0...255, using: &random) })
        async let written: Void = a.write(data)
        async let back: Void = b.write(data)
        #expect(try await read(b, data.count) == data)
        #expect(try await read(a, data.count) == data)
        _ = try await (written, back)
        a.close()
        b.close()
    }

    @Test func writesKeepTheirOrder() async throws {
        let (a, b) = pair(buffer: 16)
        _ = Task { for i in 0..<100 { try await a.write(Data(repeating: UInt8(i), count: 37)) } }
        #expect(try await read(b, 3700) == (0..<100).reduce(Data()) { $0 + Data(repeating: UInt8($1), count: 37) })
        a.close()
        b.close()
    }

    @Test func writeWaitsForTheReader() async throws {
        let (a, b) = pair(buffer: 16)
        let size = 2 * 256 * 1024
        let task = Task { try await a.write(Data(count: size)) }
        try await Task.sleep(for: .milliseconds(200))
        // Nobody reads: at most the high-water mark is taken in.
        let finished = Task { (try? await task.value) != nil }
        try await Task.sleep(for: .milliseconds(50))
        #expect(try await read(b, size).count == size)
        #expect(await finished.value)
        a.close()
        b.close()
    }

    @Test func endOfStream() async throws {
        let (a, b) = pair()
        try await a.write(Data([1, 2, 3]))
        #expect(try await b.receive() == Data([1, 2, 3]))
        a.close()
        #expect(try await b.receive() == nil)
        #expect(try await b.receive() == nil)
        await #expect(throws: LinkError.transport) { try await b.write(Data([1])) }
    }

    @Test func closeWakesReaderAndWriter() async throws {
        let (a, b) = pair(buffer: 16)
        let reader = Task { try await a.receive() }
        let writer = Task { try await a.write(Data(count: 10_000_000)) }
        try await Task.sleep(for: .milliseconds(50))
        a.close()
        #expect(try await reader.value == nil)
        await #expect(throws: LinkError.transport) { try await writer.value }
        #expect(try await a.receive() == nil)
        b.close()
    }

    @Test func cancellationCloses() async throws {
        let (a, b) = pair()
        let reader = Task { try await a.receive() }
        try await Task.sleep(for: .milliseconds(20))
        reader.cancel()
        #expect(try await reader.value == nil)
        await #expect(throws: LinkError.transport) { try await a.write(Data([1])) }
        b.close()
    }

    @Test func secondReaderIsRefused() async throws {
        let (a, b) = pair()
        let reader = Task { try await a.receive() }
        try await Task.sleep(for: .milliseconds(50))
        await #expect(throws: LinkError.transport) { try await a.receive() }
        try await b.write(Data([5]))
        #expect(try await reader.value == Data([5]))
    }

    @Test func threadEndsWithTheChannel() async throws {
        final class Owner {}
        weak var owner: Owner?
        do {
            var input: InputStream?, output: OutputStream?
            Stream.getBoundStreams(withBufferSize: 64, inputStream: &input, outputStream: &output)
            let strong = Owner()
            owner = strong
            let channel = StreamByteChannel(input: input!, output: output!, owner: strong)
            try await channel.write(Data([1]))
        }
        await eventually { owner == nil }
    }

    /// The whole control handshake through the L2CAP adapter.
    @Test func handshakeThroughTheAdapter() async throws {
        let (near, far) = pair(buffer: 64)
        let phone = FakePhone()
        let connection = FakePhoneConnection(
            phone: phone, kind: .ble, framing: .l2cap,
            write: { data in
                // Ordered by the single writer queue of the adapter.
                let sent = DispatchSemaphore(value: 0)
                Task.detached {
                    try? await far.write(data)
                    sent.signal()
                }
                sent.wait()
            },
            hangUp: { far.close() }
        )
        let server = Thread {
            let done = DispatchSemaphore(value: 0)
            Task.detached {
                while let chunk = try? await far.receive() {
                    await withCheckedContinuation { continuation in
                        DispatchQueue.global().async {
                            connection.receive(chunk)
                            continuation.resume()
                        }
                    }
                }
                done.signal()
            }
            done.wait()
        }
        server.start()
        let clock = SystemLinkClock()
        let runner = try SessionRunner(
            channel: .audio,
            transport: L2CAPTransport(stream: near, candidate: .peripheral(UUID()), connectedAt: clock.now),
            credentials: .init(staticKey: Fixed.initiatorStatic, responderStaticKey: Fixed.responderStatic.publicKey),
            clock: clock
        )
        await runner.start()
        var events = runner.events.makeAsyncIterator()
        guard case .established = await events.next() else {
            Issue.record("not established")
            return
        }
        try await runner.sendAudio(Data([9, 8, 7]))
        guard case .confirmed = await events.next(), case .audioFrame(Data([9, 8, 7])) = await events.next() else {
            Issue.record("no frame")
            return
        }
        #expect(phone.prefaces == [.audio])
        await runner.close()
    }
}

@Suite("Plumbing", .timeLimit(.minutes(1)))
struct PlumbingTests {
    @Test func inboxOrderAndFinish() async {
        let inbox = ChunkInbox()
        for i in 0..<10 { #expect(inbox.push(Data([UInt8(i)]))) }
        inbox.finish()
        inbox.push(Data([99]))
        for i in 0..<10 { #expect(await inbox.next() == Data([UInt8(i)])) }
        #expect(await inbox.next() == nil)
    }

    @Test func inboxWakesWaiterAndCancels() async {
        let inbox = ChunkInbox()
        let first = Task { await inbox.next() }
        await settle()
        inbox.push(Data([1]))
        #expect(await first.value == Data([1]))
        let second = Task { await inbox.next() }
        await settle()
        second.cancel()
        #expect(await second.value == nil)
        inbox.push(Data([2]))
        #expect(await inbox.next() == Data([2]))
    }

    @Test func inboxIsBounded() async {
        let inbox = ChunkInbox()
        var accepted = 0
        while inbox.push(Data(count: 65536)), accepted < 1000 { accepted += 1 }
        #expect(accepted * 65536 <= ChunkInbox.capacity)
        #expect(await inbox.next() == nil)
    }

    @Test func deadline() async throws {
        let clock = ManualClock()
        #expect(try await withDeadline(clock.now + .seconds(1), clock: clock) { 5 } == 5)
        let task = Task {
            try await withDeadline(clock.now + .seconds(1), clock: clock) {
                try await Task.sleep(for: .seconds(60))
            }
        }
        await settle()
        clock.advance(.seconds(1))
        await #expect(throws: LinkError.timedOut) { try await task.value }
        await #expect(throws: LinkError.transport) {
            try await withDeadline(clock.now + .seconds(1), clock: clock) { throw LinkError.transport }
        }
    }

    @Test func systemClock() async throws {
        let clock = SystemLinkClock()
        let start = clock.now
        try await clock.sleep(until: start + .milliseconds(30))
        #expect(clock.now - start >= .milliseconds(30))
    }

    /// A transport that completes the handshake and then takes nothing more.
    private final class StuckTransport: LinkTransport {
        let inbox = ChunkInbox()
        let connection: FakePhoneConnection
        let phone = FakePhone()
        var kind: TransportKind { .tcp }
        var framing: LinkFraming { .tcp }
        var candidate: Candidate { .service("x") }
        var connectedAt: Duration { .seconds(1000) }

        init() {
            connection = FakePhoneConnection(
                phone: phone, kind: .tcp, framing: .tcp, write: { [inbox] in inbox.push($0) }, hangUp: {}
            )
        }
        func receive() async throws -> Data? { await inbox.next() }
        func write(_ chunk: Data) async throws {
            if phone.handshakes > 0 { try await Task.sleep(for: .seconds(3600)) }
            connection.receive(chunk)
        }
        func close() { inbox.finish() }
        func openAudio() async throws -> any LinkTransport { throw LinkError.transport }
    }

    @Test func unsentDataIsBounded() async throws {
        let transport = StuckTransport()
        let runner = try SessionRunner(
            channel: .control, transport: transport,
            credentials: .init(staticKey: Fixed.initiatorStatic, responderStaticKey: Fixed.responderStatic.publicKey),
            clock: ManualClock()
        )
        await #expect(throws: LinkError.notConnected) { try await runner.send(Fixture.sms("x")) }
        await runner.start()
        var events = runner.events.makeAsyncIterator()
        guard case .established = await events.next() else {
            Issue.record("not established")
            return
        }
        await eventually { transport.phone.handshakes == 1 }
        let body = String(repeating: "x", count: 1 << 19)
        var sent = 0
        do {
            while sent < 100 {
                _ = try await runner.send(Fixture.sms(body))
                sent += 1
            }
        } catch {
            #expect(error as? LinkError == .busy)
        }
        #expect((3...5).contains(sent))
        // Pongs cannot be refused, so a peer that only pings ends in a close.
        let pings = 70_000
        for _ in 0..<pings {
            var ping = SBEnvelope()
            ping.ping.sentAtMs = .max
            transport.phone.links.last?.send(ping)
        }
        guard case .confirmed = await events.next(), case .closed(.transportClosed) = await events.next() else {
            Issue.record("not closed")
            return
        }
        #expect(await events.next() == nil)
    }
}
