import Foundation
import Observation
import SimBridgeLink
import SimBridgeProtocol

/// What a problem report of this iPhone is made of: kinds, states and numbers. There is no field into which a name, a number of a person, a message or a network would fit.
nonisolated struct ReportFacts: Sendable {
    enum Phase: String, CaseIterable, Sendable { case stopped, locked, unpaired, searching, connecting, bluetooth, wifi }
    enum Switch: String, CaseIterable, Sendable { case notifications, microphone }

    var app = ""
    var build = ""
    var system = ""
    var systemBuild = ""
    var device = ""
    var phase = Phase.stopped
    var mode = ConnectionMode.automatic
    var settings: [Switch: Bool] = [:]
    var checkup: [Checkup.Item] = []
    var test: SBSoundTestState?
    /// As `SoundNumbers` writes them.
    var sound: [String] = []
    var history: [HistoryEntry] = []
}

/// The text of a problem report. English, for whoever reads it; the user sees it whole before it goes anywhere, and only the user sends it. Every line must pass `ReportGate`.
nonisolated enum ProblemReport {
    static let events = 60

    static func text(_ facts: ReportFacts, timeZone: TimeZone = .current) -> String {
        lines(facts, timeZone).filter(ReportGate.isFine).map { $0 + "\n" }.joined()
    }

    /// The Android phone's own text, behind this one. What does not look like one of its lines is left out.
    static func android(_ text: String) -> String {
        text.split(separator: "\n", omittingEmptySubsequences: false).map(String.init).filter(ReportGate.isAndroids).map { $0 + "\n" }.joined()
    }

    private static func lines(_ facts: ReportFacts, _ timeZone: TimeZone) -> [String] {
        var lines = [ReportGate.title]
        lines.append("app=\(word(facts.app)) build=\(word(facts.build)) ios=\(word(facts.system)) osbuild=\(word(facts.systemBuild)) device=\(word(facts.device))")
        func section(_ name: String) { lines += ["", "[\(name)]"] }
        section("state")
        lines.append("link=\(facts.phase.rawValue) mode=\(facts.mode.rawValue)")
        for item in ReportFacts.Switch.allCases { if let isOn = facts.settings[item] { lines.append("setting=\(item.rawValue) is=\(isOn ? "on" : "off")") } }
        section("checkup")
        for item in facts.checkup { lines.append("check=\(item.check) severity=\(item.severity) reason=\(item.reason) value=\(min(max(item.value, 0), 99_999))") }
        section("silence")
        if let test = facts.test {
            lines.append("phase=\(test.phase) unavailable=\(test.unavailable) playstoo=\(test.playsToo ? "on" : "off") confirmed=\(test.confirmed ? "on" : "off")")
            for result in test.results { lines.append("step=\(result.step) outcome=\(result.outcome)") }
        }
        section("sound of the last calls")
        lines += facts.sound
        section("connection")
        let format = Date.VerbatimFormatStyle(
            format: "\(year: .defaultDigits)-\(month: .twoDigits)-\(day: .twoDigits) \(hour: .twoDigits(clock: .twentyFourHour, hourCycle: .zeroBased)):\(minute: .twoDigits):\(second: .twoDigits)",
            locale: Locale(identifier: "en_US_POSIX"), timeZone: timeZone, calendar: Calendar(identifier: .gregorian)
        )
        lines += facts.history.suffix(events).map { "\($0.date.formatted(format)) \($0.kind.words)" }
        return lines
    }

    private static func word(_ text: String) -> String { text.trimmingCharacters(in: .whitespaces).replacingOccurrences(of: " ", with: "_") }
}

nonisolated extension HistoryEntry.Kind {
    /// For a report: fixed words, and numbers of seconds.
    fileprivate var words: String {
        switch self {
        case .launched(let inBackground): inBackground ? "launched background" : "launched"
        case .foreground: "foreground"
        case .background: "background"
        case .refresh(let connected): connected ? "refresh connected" : "refresh unconnected"
        case .mode(let mode): "mode \(mode)"
        case .bluetoothOn: "bluetoothOn"
        case .bluetoothOff: "bluetoothOff"
        case .connected: "connected"
        case .disconnected(let reason): "disconnected \(reason)"
        case .restored: "restored"
        case .woken(let seconds): "woken \(min(max(seconds, 0), 99_999))"
        case .sessionOpened(let kind): "sessionOpened \(kind)"
        case .sessionClosed(let kind, let reason): "sessionClosed \(kind) \(reason)"
        case .soundOpened(let kind): "soundOpened \(kind)"
        case .soundClosed(let kind): "soundClosed \(kind)"
        case .soundMoved(let kind, let reason): "soundMoved \(kind) \(reason)"
        case .messagesMoved(let kind): "messagesMoved \(kind)"
        case .checked(let kind, let answered): answered ? "checked \(kind) answered" : "checked \(kind) unanswered"
        }
    }
}

/// A line of a report is one of the few forms below, with words that are known and numbers of at most five digits, or it is left out. Not a list of what must not be in it, which nobody could make complete.
nonisolated enum ReportGate {
    static let title = "SimBridge problem report, iPhone"
    static let androidTitle = "SimBridge problem report, Android"

    static func isFine(_ line: String) -> Bool {
        line.isEmpty || line == title || sections.contains(line) || (isPlain(line) && (isEvent(line, words: events) || isSound(line, ["wifi", "bluetooth"], soundNames) || isFields(line, fields)))
    }

    /// The Android phone has looked at it itself; this is the second look, at the shape of it.
    static func isAndroids(_ line: String) -> Bool {
        line.isEmpty || line == androidTitle || sections.contains(line)
            || (isPlain(line) && (isAndroidEvent(line) || isSound(line, ["app", "link", "server", "silence"], nil) || isFields(line, androidFields)))
    }

    private static let sections: Set<String> = Set(["state", "checkup", "silence", "sound of the last calls", "errors", "connection"].map { "[\($0)]" })

    private static func isPlain(_ line: String) -> Bool { line.count <= 1_200 && line.unicodeScalars.allSatisfy { (0x20...0x7e).contains($0.value) } }

    private static func matches(_ text: some StringProtocol, _ pattern: String) -> Bool {
        text.range(of: "^(?:\(pattern))$", options: .regularExpression) != nil
    }

    // --- Events

    private static let date = #"\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}"#

    private static let events: Set<String> = Set(
        [
            "launched", "foreground", "background", "refresh", "connected", "unconnected", "mode", "bluetoothOn", "bluetoothOff", "disconnected", "restored", "woken", "sessionOpened", "sessionClosed",
            "soundOpened", "soundClosed", "soundMoved", "messagesMoved", "checked", "answered", "unanswered", "wifi", "bluetooth",
            // Why it ended.
            "local", "timeout", "remote", "other", "handshakeTimeout", "idleTimeout", "authenticationFailed", "protocolViolation", "transportClosed", "reset", "unresponsive", "replaced", "unpaired", "stopped",
        ] + WayReason.allCases.map(\.rawValue) + ConnectionMode.allCases.map(\.rawValue)
    )

    private static func isEvent(_ line: String, words: Set<String>) -> Bool {
        guard line.count > 20, matches(line.prefix(19), date) else { return false }
        return line.dropFirst(20).split(separator: " ", omittingEmptySubsequences: false).allSatisfy { words.contains(String($0)) || matches($0, #"\d{1,5}"#) }
    }

    private static func isAndroidEvent(_ line: String) -> Bool { matches(line, date + "( [A-Z][A-Z0-9_]{2,30}){1,3}") }

    // --- Sound

    private static let soundNames: Set<String> = ["sent", "dropped", "slowest_ms", "received", "played", "empty", "gaps", "late", "skipped", "undecodable", "buffer_ms"]
    private static let soundValue =
        #"-?\d{1,5}(\.\.-?\d{1,5})?|-?\d{1,5}/-?\d{1,5}/\d{1,5}|(mic|-)/(ear|-)(/taken)?|(downlink|call|uplink|extraction)/(float|16)|\d{1,4}ms/-\d{1,3}|TCP|L2CAP|GATT|-"#

    private static func isSound(_ line: String, _ labels: [String], _ names: Set<String>?) -> Bool {
        let parts = line.split(separator: " ", omittingEmptySubsequences: false)
        guard parts.count > 2, matches(parts[0], "call[123]"), labels.contains(String(parts[1])) else { return false }
        return parts.dropFirst(2).allSatisfy { part in
            guard let at = part.firstIndex(of: "=") else { return false }
            let name = String(part[..<at])
            return (names?.contains(name) ?? matches(name, "[a-z][a-z_]{1,19}")) && matches(part[part.index(after: at)...], soundValue)
        }
    }

    // --- Fields

    private enum Value {
        case shape(String)
        case word(Set<String>)
    }

    private static let number = Value.shape(#"-?\d{1,5}"#)
    private static let version = Value.shape(#"\d{1,4}(\.\d{1,4}){0,2}([-.][a-z]{1,8}\d{0,3})?"#)
    private static let flag = Value.word(["on", "off"])
    /// "\(value)" of every case.
    private static func words<T: CaseIterable>(_: T.Type) -> Value { .word(Set(T.allCases.map { "\($0)" })) }

    private static let fields: [String: Value] = [
        "app": version, "build": number, "ios": version, "osbuild": .shape(#"\d{2}[A-Z]\d{1,5}[a-z]?"#), "device": .shape(#"(iPhone|iPad|iPod|arm)[0-9]{0,2}(,[0-9]{1,2})?|x86_64|arm64"#),
        "link": .word(Set(ReportFacts.Phase.allCases.map(\.rawValue))), "mode": .word(Set(ConnectionMode.allCases.map(\.rawValue))), "setting": .word(Set(ReportFacts.Switch.allCases.map(\.rawValue))), "is": flag,
        "check": words(SBCheckupItem.Check.self), "severity": .word(["ok", "note", "warning", "problem"]), "reason": words(SBCheckupItem.Reason.self), "value": number,
        "phase": words(SBSoundTestState.Phase.self), "unavailable": words(SBSoundTestState.Unavailable.self), "playstoo": flag, "confirmed": flag, "step": words(SBSoundTestState.Step.self),
        "outcome": words(SBSoundTestState.Outcome.self),
    ]

    private static let androidWord = Value.shape("[A-Z][A-Z0-9_]{1,39}|-")
    private static let made = Value.shape(#"(?=.*[A-Za-z])(?!.*\d{9})(?!.*\d{6,}([^A-Za-z0-9]|$))[A-Za-z0-9][A-Za-z0-9_+().-]{0,39}"#)
    private static let androidFields: [String: Value] = [
        "app": version, "android": .shape(#"\d{1,4}(\.\d{1,4}){0,2}|[A-Za-z]{1,12}"#), "sdk": number, "manufacturer": made, "model": made,
        "build": .shape(#"(?!.*\d{9})(?=.*[A-Za-z])[A-Za-z0-9][A-Za-z0-9_.-]{0,59}"#), "type": .shape("[A-Z][A-Za-z]{1,39}(Exception|Error|Throwable|Death)"),
        "value": number, "heard_db": number, "said_db": number, "zeros_ms": number, "count": number,
        "link": androidWord, "bluetooth": androidWord, "helper": androidWord, "block": androidWord, "setting": androidWord, "is": androidWord, "check": androidWord, "severity": androidWord,
        "reason": androidWord, "confirmed": androidWord, "microphone": androidWord, "test": androidWord, "way": androidWord, "known": androidWord, "step": androidWord, "outcome": androidWord, "at": androidWord,
    ]

    private static func isFields(_ line: String, _ known: [String: Value]) -> Bool {
        line.split(separator: " ", omittingEmptySubsequences: false).allSatisfy { part in
            guard let at = part.firstIndex(of: "="), let value = known[String(part[..<at])] else { return false }
            let text = part[part.index(after: at)...]
            return switch value {
            case .shape(let pattern): matches(text, pattern)
            case .word(let words): words.contains(String(text))
            }
        }
    }
}

/// Makes a problem report, with the Android phone's part where its user allows that. Sends nothing: what it asks of the Android phone is that part.
@Observable
final class ReportMaker {
    enum Android: Equatable, Sendable { case notAsked, asking, included, notAllowed, needsUpdate, notReached }

    private(set) var text = ""
    private(set) var android = Android.notAsked

    @ObservationIgnored private let link: any LinkService

    init(link: any LinkService) { self.link = link }

    func make(_ facts: ReportFacts) async {
        let mine = ProblemReport.text(facts)
        text = mine
        android = .asking
        var envelope = SBEnvelope()
        envelope.problemReportRequest = SBProblemReportRequest()
        do {
            guard case .problemReport(let report) = try await link.request(envelope).payload else { return android = .needsUpdate }
            guard report.allowed else { return android = .notAllowed }
            text = mine + "\n" + ProblemReport.android(report.text)
            android = .included
        } catch {
            android = PhoneRequestProblem(error) == .needsUpdate ? .needsUpdate : .notReached
        }
    }
}
