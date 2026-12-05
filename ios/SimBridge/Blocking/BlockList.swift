import Foundation
import Observation
import SimBridgeLink
import SimBridgeProtocol

/// The list lies on the Android phone, so that it works before this iPhone is woken, and here, because the phone may hear of a call before its
/// number. Nothing here logs.
@Observable
final class BlockList {
    enum Screening: String, Codable, Sendable { case unknown, active, notAllowed, notAvailable }
    enum Problem: Error, Equatable, Sendable { case invalid, tooMany, notKept }

    private struct Saved: Codable {
        var rules: [BlockRule] = []
        var rejectsOnPhone = false
        var revision: UInt64 = 0
        /// The phone does not have it like this yet.
        var isDirty = false
        var pausedUntil: Date?
    }

    /// The phone's list is another one than the one that was changed here: the user decides.
    struct Conflict: Equatable, Sendable {
        var rules: [BlockRule]
        var rejectsOnPhone: Bool
        fileprivate var revision: UInt64
    }

    static let maximum = 500

    private var saved = Saved()
    private(set) var screening = Screening.unknown
    private(set) var conflict: Conflict?
    /// The Android app does not know it: only this iPhone filters.
    private(set) var needsUpdate = false
    /// The phone did not take the list.
    private(set) var isRefused = false

    var rules: [BlockRule] { saved.rules }
    var rejectsOnPhone: Bool { saved.rejectsOnPhone }
    var isOnPhone: Bool { !saved.isDirty }
    /// After an emergency call nothing is blocked for a while: it may be the call back.
    var pausedUntil: Date? { saved.pausedUntil.flatMap { $0 > now() ? $0 : nil } }

    @ObservationIgnored private let link: any LinkService
    @ObservationIgnored private let file: URL?
    @ObservationIgnored private let now: () -> Date
    @ObservationIgnored var onChange: () -> Void = {}
    @ObservationIgnored private var isLoaded = false
    @ObservationIgnored private var session: UInt64 = 0
    @ObservationIgnored private var isSending = false

    init(link: any LinkService, file: URL?, now: @escaping () -> Date) {
        self.link = link
        self.file = file
        self.now = now
        load()
    }

    static var standard: URL { URL.applicationSupportDirectory.appending(path: "Blocking", directoryHint: .isDirectory).appending(path: "blocks.json") }

    /// Small, and read at once: a call may be the reason why iOS started the app. Before the first unlock it cannot be read, and the phone filters.
    private func load() {
        guard !isLoaded else { return }
        guard let file else { return isLoaded = true }
        if let data = try? Data(contentsOf: file), let read = try? JSONDecoder().decode(Saved.self, from: data) {
            saved = read
            isLoaded = true
        } else if !FileManager.default.fileExists(atPath: file.path) {
            isLoaded = true
        }
    }

    @discardableResult
    private func save() -> Bool {
        guard let file else { return true }
        var folder = file.deletingLastPathComponent()
        do {
            try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true, attributes: [.protectionKey: FileDisk.protection])
            var values = URLResourceValues()
            values.isExcludedFromBackup = true
            try folder.setResourceValues(values)
            try JSONEncoder().encode(saved).write(to: file, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
            return true
        } catch {
            return false
        }
    }

    // MARK: - Asking

    func blocksCall(from number: String) -> Bool {
        load()
        return pausedUntil == nil && BlockMatcher.call(from: number, saved.rules) != nil
    }

    /// The rule that puts its messages aside.
    func messageRule(for address: String) -> BlockRule? {
        load()
        return BlockMatcher.message(from: address, saved.rules)
    }

    func rule(for address: String) -> BlockRule? {
        let wanted = BlockRule.of(address, calls: true, messages: true)
        return saved.rules.first { $0.kind == wanted.kind && BlockMatcher.matches($0, address) }
    }

    // MARK: - The user

    /// Counts here at once, and on the phone with the next connection.
    func add(_ new: [BlockRule]) -> Problem? {
        guard new.allSatisfy(\.isValid) else { return .invalid }
        var rules = saved.rules
        for rule in new {
            rules.removeAll { $0.kind == rule.kind && ($0.value == rule.value || (rule.kind == .number && BlockMatcher.matches($0, rule.value))) }
            rules.insert(rule, at: 0)
        }
        guard rules.count <= Self.maximum else { return .tooMany }
        return change { $0.rules = rules }
    }

    func remove(_ rule: BlockRule) { _ = change { $0.rules.removeAll { $0.id == rule.id } } }
    func unblock(_ address: String) { if let rule = rule(for: address) { remove(rule) } }
    func replace(_ rule: BlockRule) { _ = change { saved in if let index = saved.rules.firstIndex(where: { $0.id == rule.id }) { saved.rules[index] = rule } } }
    func setRejectsOnPhone(_ rejects: Bool) { _ = change { $0.rejectsOnPhone = rejects } }

    private func change(_ body: (inout Saved) -> Void) -> Problem? {
        let before = saved
        body(&saved)
        saved.isDirty = true
        isRefused = false
        guard save() else {
            saved = before
            return .notKept
        }
        onChange()
        Task { await push() }
        return nil
    }

    /// The user wants what this iPhone has, or what the phone has.
    func settle(keepingMine: Bool) {
        guard let conflict else { return }
        self.conflict = nil
        saved.revision = conflict.revision
        if !keepingMine {
            saved.rules = conflict.rules
            saved.rejectsOnPhone = conflict.rejectsOnPhone
            saved.isDirty = false
        }
        save()
        onChange()
        if keepingMine { Task { await push() } }
    }

    // MARK: - The phone

    func connected() {
        Task {
            load()
            var envelope = SBEnvelope()
            envelope.blockRequest.action = .get
            do {
                guard case .blockState(let state) = try await link.request(envelope).payload else { return }
                needsUpdate = false
                apply(state)
                await push()
            } catch LinkError.remote(.unsupported) {
                needsUpdate = true
            } catch {}
        }
    }

    private func push() async {
        guard saved.isDirty, conflict == nil, !needsUpdate, !isSending else { return }
        isSending = true
        defer { isSending = false }
        while saved.isDirty, conflict == nil {
            let sent = saved
            var envelope = SBEnvelope()
            envelope.blockRequest.action = .set
            envelope.blockRequest.revision = sent.revision
            envelope.blockRequest.rules = sent.rules.map(\.message)
            envelope.blockRequest.rejectOnPhone = sent.rejectsOnPhone
            do {
                guard case .blockState(let state) = try await link.request(envelope).payload else { return }
                // What was changed meanwhile goes after it.
                if state.rules.compactMap(BlockRule.init) == sent.rules, state.rejectOnPhone == sent.rejectsOnPhone {
                    saved.revision = state.revision
                    if saved.rules == sent.rules, saved.rejectsOnPhone == sent.rejectsOnPhone { saved.isDirty = false }
                    note(state)
                    save()
                } else {
                    apply(state)
                }
            } catch LinkError.remote(.unsupported) {
                return needsUpdate = true
            } catch LinkError.remote {
                return isRefused = true
            } catch {
                return
            }
        }
    }

    /// A push: the screening or the pause changed.
    func receive(_ state: SBBlockState, session: UInt64) {
        guard session >= self.session else { return }
        self.session = session
        apply(state)
    }

    private func note(_ state: SBBlockState) {
        screening = switch state.screening {
        case .active: .active
        case .notAllowed: .notAllowed
        case .notAvailable: .notAvailable
        default: .unknown
        }
        saved.pausedUntil = state.pausedUntilMs == 0 ? nil : Date(timeIntervalSince1970: Double(state.pausedUntilMs) / 1000)
    }

    private func apply(_ state: SBBlockState) {
        note(state)
        let rules = state.rules.prefix(Self.maximum).compactMap(BlockRule.init)
        if !saved.isDirty {
            saved.rules = rules
            saved.rejectsOnPhone = state.rejectOnPhone
            saved.revision = state.revision
        } else if state.revision != saved.revision {
            if rules == saved.rules, state.rejectOnPhone == saved.rejectsOnPhone {
                // The answer to this very change got lost.
                saved.revision = state.revision
                saved.isDirty = false
            } else if rules.isEmpty, state.revision == 0 {
                // A phone that has none yet.
                saved.revision = 0
            } else {
                conflict = Conflict(rules: rules, rejectsOnPhone: state.rejectOnPhone, revision: state.revision)
            }
        }
        save()
        onChange()
    }

    /// The pairing is over.
    func reset() {
        saved = Saved()
        screening = .unknown
        conflict = nil
        needsUpdate = false
        isRefused = false
        isLoaded = true
        if let file { try? FileManager.default.removeItem(at: file) }
        onChange()
    }

    #if DEBUG
    func useSample(_ rules: [BlockRule], screening: Screening) {
        saved.rules = rules
        self.screening = screening
    }
    #endif
}
