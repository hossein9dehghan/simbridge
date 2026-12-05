import Synchronization

/// Samples from one thread to another without locks or memory allocation: the sound hardware's thread must never wait.
/// One writer, one reader.
nonisolated final class SampleRing: @unchecked Sendable {
    private let storage: UnsafeMutablePointer<Float>
    private let capacity: Int
    private let written = Atomic<Int>(0)
    private let read = Atomic<Int>(0)

    init(capacity: Int) {
        self.capacity = capacity
        storage = .allocate(capacity: capacity)
        storage.initialize(repeating: 0, count: capacity)
    }

    deinit { storage.deallocate() }

    var count: Int { written.load(ordering: .acquiring) - read.load(ordering: .acquiring) }

    /// Writes what fits; the rest is lost, the reader is too slow.
    @discardableResult
    func write(_ source: UnsafePointer<Float>, count: Int) -> Int {
        let start = written.load(ordering: .relaxed)
        let amount = min(count, capacity - (start - read.load(ordering: .acquiring)))
        guard amount > 0 else { return 0 }
        for index in 0..<amount { storage[(start + index) % capacity] = source[index] }
        written.store(start + amount, ordering: .releasing)
        return amount
    }

    /// Reads what is there; returns how much.
    func read(into destination: UnsafeMutablePointer<Float>, count: Int) -> Int {
        let start = read.load(ordering: .relaxed)
        let amount = min(count, written.load(ordering: .acquiring) - start)
        guard amount > 0 else { return 0 }
        for index in 0..<amount { destination[index] = storage[(start + index) % capacity] }
        read.store(start + amount, ordering: .releasing)
        return amount
    }
}
