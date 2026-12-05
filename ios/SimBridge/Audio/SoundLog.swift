#if DEBUG
import Foundation
import os
import Synchronization
import SimBridgeLink

/// Numbers of a connection that carried sound, for measurements on phones. No sound, no call, nobody's number. Debug builds only.
nonisolated enum SoundLog {
    private static let log = Logger(subsystem: "dev.simbridge.ios", category: "sound")

    static func write(_ sound: any CallSound) {
        guard let channel = sound as? AudioChannel else { return }
        let numbers = channel.statistics, playout = numbers.playout
        note("""
        \(channel.transport == .tcp ? "wifi" : "bluetooth"): sent \(numbers.sent) dropped \(numbers.dropped) \
        slowest send \(Int(numbers.slowestSend / .milliseconds(1))) ms, received \(numbers.received) played \(playout.played) \
        ran empty \(playout.underruns) gaps \(playout.gaps) late \(playout.late) skipped \(playout.skipped) \
        undecodable \(numbers.undecodable) buffer \(numbers.playoutTarget * 20) ms
        """)
    }

    /// Also in a file, which is fetched from the phone after a call: Caches/sound.log, at most about 400 KB.
    static func note(_ text: String) {
        log.notice("\(text, privacy: .public)")
        let line = Data("\(Date.now.formatted(.iso8601.time(includingFractionalSeconds: true))) \(text)\n".utf8)
        file.withLock { handle in
            if handle == nil {
                let url = URL.cachesDirectory.appending(path: "sound.log")
                if let size = try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize, size > 400_000 { try? FileManager.default.removeItem(at: url) }
                if !FileManager.default.fileExists(atPath: url.path) { FileManager.default.createFile(atPath: url.path, contents: nil) }
                handle = try? FileHandle(forWritingTo: url)
                _ = try? handle?.seekToEnd()
            }
            try? handle?.write(contentsOf: line)
        }
    }

    private static let file = Mutex<FileHandle?>(nil)

    static func gap(_ gap: Duration) { note("reopened after \(Int(gap / .milliseconds(1))) ms") }
}
#endif
