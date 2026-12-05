import Foundation

/// ``ByteStream`` over a pair of Foundation streams, as CoreBluetooth gives for an L2CAP channel.
/// The streams run on a thread of their own; all mutable state belongs to that thread.
final class StreamByteChannel: ByteStream, @unchecked Sendable {
    /// Unread bytes above which reading pauses, so the peer feels backpressure.
    private static let highWater = 256 * 1024
    private static let readSize = 16 * 1024

    private let input: InputStream
    private let output: OutputStream
    /// Keeps the L2CAP channel open.
    private let owner: AnyObject?
    private let runLoop: CFRunLoop
    private let stopped: StopFlag
    private let proxy: Proxy

    // Owned by the stream thread.
    private var received = Data()
    private var reader: CheckedContinuation<Data?, any Error>?
    private var writes: [(data: Data, offset: Int, continuation: CheckedContinuation<Void, any Error>)] = []
    private var ended = false
    private var closed = false

    private final class StopFlag: @unchecked Sendable {
        /// Only touched on the stream thread.
        var value = false
    }

    /// `Stream` does not retain its delegate; the thread retains this one.
    private final class Proxy: NSObject, StreamDelegate, @unchecked Sendable {
        /// Set before the streams open.
        weak var channel: StreamByteChannel?

        func stream(_ stream: Stream, handle event: Stream.Event) {
            channel?.handle(event, of: stream)
        }
    }

    private final class Handoff: @unchecked Sendable {
        let semaphore = DispatchSemaphore(value: 0)
        var runLoop: CFRunLoop?
    }

    init(input: InputStream, output: OutputStream, owner: AnyObject? = nil) {
        self.input = input
        self.output = output
        self.owner = owner
        let handoff = Handoff()
        let stopped = StopFlag()
        self.stopped = stopped
        let proxy = Proxy()
        self.proxy = proxy
        let thread = Thread {
            handoff.runLoop = CFRunLoopGetCurrent()
            // A port keeps the run loop alive while no stream is scheduled.
            RunLoop.current.add(NSMachPort(), forMode: .default)
            handoff.semaphore.signal()
            while !stopped.value {
                autoreleasepool { _ = RunLoop.current.run(mode: .default, before: .distantFuture) }
            }
            withExtendedLifetime(proxy) {}
        }
        thread.name = "dev.simbridge.stream"
        thread.qualityOfService = .userInitiated
        thread.start()
        handoff.semaphore.wait()
        runLoop = handoff.runLoop!
        proxy.channel = self
        onThread { [self] in
            for stream in [self.input, self.output] as [Stream] {
                stream.delegate = self.proxy
                stream.schedule(in: .current, forMode: .default)
                stream.open()
            }
        }
    }

    func receive() async throws -> Data? {
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                onThread { [self] in
                    guard reader == nil else { return continuation.resume(throwing: LinkError.transport) }
                    if closed && received.isEmpty { return continuation.resume(returning: nil) }
                    reader = continuation
                    deliver()
                }
            }
        } onCancel: {
            close()
        }
    }

    func write(_ data: Data) async throws {
        guard !data.isEmpty else { return }
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
                onThread { [self] in
                    guard !closed else { return continuation.resume(throwing: LinkError.transport) }
                    writes.append((data, 0, continuation))
                    pump()
                }
            }
        } onCancel: {
            close()
        }
    }

    func close() {
        onThread { [self] in shutDown() }
    }

    private func handle(_ event: Stream.Event, of stream: Stream) {
        switch event {
        case .hasBytesAvailable:
            readAvailable()
        case .hasSpaceAvailable:
            pump()
        case .endEncountered:
            if stream === input { ended = true }
            deliver()
            if stream === output { shutDown() }
        case .errorOccurred:
            shutDown()
        default:
            break
        }
    }

    // MARK: - Stream thread

    private func onThread(_ body: @escaping @Sendable () -> Void) {
        CFRunLoopPerformBlock(runLoop, CFRunLoopMode.defaultMode.rawValue, body)
        CFRunLoopWakeUp(runLoop)
    }

    private func readAvailable() {
        var buffer = [UInt8](repeating: 0, count: Self.readSize)
        while !closed, received.count < Self.highWater, input.hasBytesAvailable {
            let count = input.read(&buffer, maxLength: buffer.count)
            guard count > 0 else {
                if count < 0 { return shutDown() }
                ended = true
                break
            }
            received.append(contentsOf: buffer[0..<count])
        }
        deliver()
    }

    private func deliver() {
        guard let reader else { return }
        if !received.isEmpty {
            self.reader = nil
            let chunk = received
            received = Data()
            reader.resume(returning: chunk)
            // Reading may have paused at the high-water mark; no new event comes for bytes already there.
            if !closed, input.hasBytesAvailable { readAvailable() }
        } else if ended || closed {
            self.reader = nil
            reader.resume(returning: nil)
            shutDown()
        }
    }

    private func pump() {
        while !closed, let first = writes.first, output.hasSpaceAvailable {
            let count = first.data.withUnsafeBytes { bytes -> Int in
                let base = bytes.bindMemory(to: UInt8.self).baseAddress!
                return output.write(base + first.offset, maxLength: bytes.count - first.offset)
            }
            guard count > 0 else {
                if count < 0 { shutDown() }
                return
            }
            if first.offset + count == first.data.count {
                writes.removeFirst()
                first.continuation.resume()
            } else {
                writes[0].offset += count
            }
        }
    }

    private func shutDown() {
        guard !closed else { return }
        closed = true
        for stream in [input, output] as [Stream] {
            stream.delegate = nil
            stream.close()
            stream.remove(from: .current, forMode: .default)
        }
        for write in writes { write.continuation.resume(throwing: LinkError.transport) }
        writes = []
        received = Data()
        reader?.resume(returning: nil)
        reader = nil
        // The thread ends only with the last reference: later calls must still get an answer.
    }

    deinit {
        let stopped = stopped
        let closed = closed
        let streams = Streams(list: [input, output], owner: owner)
        onThread {
            if !closed {
                for stream in streams.list {
                    stream.delegate = nil
                    stream.close()
                    stream.remove(from: .current, forMode: .default)
                }
            }
            withExtendedLifetime(streams.owner) {}
            stopped.value = true
            CFRunLoopStop(CFRunLoopGetCurrent())
        }
    }

    private struct Streams: @unchecked Sendable {
        let list: [Stream]
        let owner: AnyObject?
    }
}
