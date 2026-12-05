import Foundation
import Network
import SimBridgeProtocol

/// Tells what this iPhone is connected to. ``SystemPathObserver`` is the real one.
protocol PathObserver: Sendable {
    /// Single consumer.
    var paths: AsyncStream<NetworkPath> { get }
    /// Safe to call again.
    func start()
}

/// `NWPathMonitor`. It asks for no permission and sends nothing.
final class SystemPathObserver: PathObserver, @unchecked Sendable {
    let paths: AsyncStream<NetworkPath>
    private let continuation: AsyncStream<NetworkPath>.Continuation
    private let queue = DispatchQueue(label: "dev.simbridge.path")
    private let monitor = NWPathMonitor()
    /// Only touched on `queue`.
    private var isStarted = false

    init() {
        (paths, continuation) = AsyncStream.makeStream()
    }

    func start() {
        queue.async { [self] in
            guard !isStarted else { return }
            isStarted = true
            monitor.pathUpdateHandler = { [continuation] path in
                let interfaces = path.availableInterfaces.map(\.name)
                continuation.yield(NetworkPath(
                    isOnWifi: path.status == .satisfied && path.availableInterfaces.contains { $0.type == .wifi },
                    hasTunnel: path.availableInterfaces.contains { $0.type == .other && Self.isTunnel($0.name) },
                    interfaces: path.status == .satisfied ? interfaces : []
                ))
            }
            monitor.start(queue: queue)
        }
    }

    deinit { monitor.cancel() }

    static func isTunnel(_ name: String) -> Bool { ["utun", "ipsec", "ppp", "tun", "tap"].contains { name.hasPrefix($0) } }
}
