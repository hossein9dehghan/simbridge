import CoreGraphics
import CryptoKit
import Foundation
import SwiftData
import Testing
import UniformTypeIdentifiers
@testable import SimBridge

/// The encrypted file, and what of it comes back (docs/backup-format.md).
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct BackupTests {
    private static let quick: UInt32 = 100_000
    private static let secret = "راز من ۱۲۳۴ secret"

    private func url() -> URL { URL.temporaryDirectory.appending(path: UUID().uuidString) }

    private func write(_ lines: [Data], passphrase: String = secret) throws -> URL {
        let url = url()
        let writer = try BackupWriter(to: url, passphrase: passphrase, iterations: Self.quick)
        for line in lines { try writer.write(line) }
        try writer.finish()
        return url
    }

    private func read(_ url: URL, passphrase: String = secret) async throws -> [Data] {
        var lines: [Data] = []
        try await BackupReader(url, passphrase: passphrase).lines { lines.append($0) }
        return lines
    }

    // MARK: The file

    @Test(arguments: [0, 1, 3, 4000]) func everyLineComesBack(_ count: Int) async throws {
        let lines = (0..<count).map { Data("\($0) ".utf8) + Data((0..<200).map { UInt8(65 + $0 % 26) }) }
        let file = try write(lines)
        #expect(try await read(file) == lines)
        let raw = try Data(contentsOf: file)
        #expect(raw.prefix(4) == Data("SBBK".utf8) && raw.range(of: Data("ABCDEFGH".utf8)) == nil, "nothing of it can be read")
    }

    @Test func twoFilesOfTheSameAreDifferent() throws {
        let a = try Data(contentsOf: write([Data("x".utf8)])), b = try Data(contentsOf: write([Data("x".utf8)]))
        #expect(a[10..<26] != b[10..<26] && a.suffix(18) != b.suffix(18))
    }

    @Test func theKeyIsTheOneOfTheDocument() throws {
        // RFC 7914's PBKDF2-HMAC-SHA-256 vector, first 32 bytes.
        let key = try BackupFile.key("Password", salt: Data("NaCl".utf8), iterations: 80_000)
        #expect(key.withUnsafeBytes { Data($0) }.map { String(format: "%02x", $0) }.joined() == "4ddcd8f60b98be21830cee5ef22701f9641a4418d04c0414aeff08876b34ab56")
    }

    @Test func wrongPassphraseAndOtherFiles() async throws {
        let file = try write([Data("x".utf8)])
        await #expect(throws: BackupFile.Problem.cannotOpen) { try await read(file, passphrase: "wrong") }
        #expect(try await read(write([Data("y".utf8)], passphrase: "\u{FB01}ne"), passphrase: "fine").count == 1, "the same letters typed differently")
        let other = url()
        try Data("SBBx".utf8 + [UInt8](repeating: 0, count: 100)).write(to: other)
        await #expect(throws: BackupFile.Problem.notOurs) { try await read(other) }
        try Data("SB".utf8).write(to: other)
        await #expect(throws: BackupFile.Problem.notOurs) { try await read(other) }
        var raw = try Data(contentsOf: file)
        raw[4] = 2
        try raw.write(to: other)
        await #expect(throws: BackupFile.Problem.tooNew) { try await read(other) }
        raw[4] = 1
        raw.replaceSubrange(6..<10, with: [0xFF, 0xFF, 0xFF, 0xFF])
        try raw.write(to: other)
        await #expect(throws: BackupFile.Problem.notOurs, "no file makes this iPhone calculate for minutes") { try await read(other) }
    }

    /// Anything changed, cut off, left out, put in another order.
    @Test func changesAreNoticed() async throws {
        let lines = (0..<9000).map { Data("line \($0) ".utf8) + Data(repeating: 0x61, count: 60) }
        let file = try write(lines)
        let raw = try Data(contentsOf: file)
        #expect(raw.count > 2 * BackupFile.pieceBytes)
        func pieces() -> [Data] {
            var all: [Data] = [], at = BackupFile.headerBytes
            while at < raw.count {
                let count = raw[at..<at + 4].reduce(0) { $0 << 8 | Int($1) } + 4
                all.append(Data(raw[at..<at + count]))
                at += count
            }
            return all
        }
        let header = Data(raw.prefix(BackupFile.headerBytes)), all = pieces()
        #expect(all.count >= 3)
        var bad: [Data] = [header + all.dropLast().joined(), header + [all[1], all[0]].joined() + all.dropFirst(2).joined(), header + all.dropFirst().joined(), header + all.joined() + all.last!, header, raw.dropLast(1), raw + [0]]
        for at in [12, 30, 100, raw.count / 2, raw.count - 1] {
            var changed = raw
            changed[at] ^= 1
            bad.append(changed)
        }
        for (number, data) in bad.enumerated() {
            let changed = url()
            try Data(data).write(to: changed)
            await #expect(throws: BackupFile.Problem.self, "\(number)") { try await read(changed) }
        }
        #expect(try await read(file).count == 9000)
    }

    // MARK: There and back

    private func filled(_ identity: String = "phone A") async throws -> MessageStore {
        let store = try await MessageStore.inMemory()
        try await store.setValue(Data(identity.utf8), Backup.identityKey)
        _ = try await store.addHistory([
            phoneSMS(1, "سلام", from: "+989121110001", at: 1_700_000_001_000, thread: 3),
            phoneSMS(2, "Hi", from: "+989121110001", at: 1_700_000_002_000, thread: 3, isOutgoing: true, status: .sent),
            phoneSMS(3, "code 1", from: "MyBank", at: 1_700_000_003_000, thread: 4),
            phoneSMS(4, "on its way", from: "+989121110002", at: 1_700_000_004_000, thread: 5, isOutgoing: true, status: .sending),
        ])
        _ = try await store.addMMS([
            PhoneMMS(id: 9, threadID: 8, dateMs: 1_700_000_005_000, isOutgoing: false, sender: "+989121110001", recipients: ["+989121110002"], isGroup: true, text: "all", parts: [MMSPart(id: 5, type: "image/jpeg", size: 10, name: "a", hasThumbnail: true)]),
        ], isNews: false, reading: nil)
        _ = try await store.receive(phoneSMS(5, "new", from: "+989121110003", at: 1_700_000_006_000, thread: 6), reading: nil)
        let pinned = try #require(try await store.findThread("MyBank"))
        try await store.setPinned(true, pinned)
        _ = try await store.receive(phoneSMS(6, "gone", from: "+989121110004", at: 1_700_000_007_000, thread: 7), reading: nil)
        try await store.deleteThread(try #require(try await store.findThread("+989121110004")))
        _ = try await store.addCalls([
            PhoneCall(id: 1, address: "+989121110001", dateMs: 1_700_000_000_000, duration: 7, kind: .incoming, subscriptionID: 2),
            PhoneCall(id: 2, address: "", dateMs: 1_700_000_100_000, kind: .missed),
        ], newSince: .distantPast)
        return store
    }

    /// Everything as text, for comparing.
    private func content(_ store: MessageStore) async throws -> [String] {
        var result: [String] = []
        for thread in try await store.threads(limit: 100) {
            for m in try await store.all(thread.id) {
                result.append("\(thread.address)|\(thread.members.joined(separator: ","))|\(thread.isPinned)|\(m.text)|\(m.date.timeIntervalSince1970)|\(m.isOutgoing)|\(m.status)|\(m.mms?.parts.count ?? -1)")
            }
        }
        for call in try await store.calls(limit: 100) { result.append("call \(call.address) \(call.date.timeIntervalSince1970) \(call.kind) \(call.duration)") }
        return result.sorted()
    }

    private func backup(_ store: MessageStore) -> Backup { Backup(iterations: Self.quick) { store } }

    private func made(_ store: MessageStore) async throws -> URL {
        let backup = backup(store)
        await backup.make(passphrase: Self.secret)
        #expect(backup.problem == nil && !backup.isWorking)
        let file = try #require(backup.file)
        let kept = url()
        try FileManager.default.copyItem(at: file, to: kept)
        #expect(file.path.hasPrefix(URL.temporaryDirectory.path) && file.pathExtension == BackupFile.fileExtension)
        backup.discard()
        #expect(!FileManager.default.fileExists(atPath: file.path), "nothing is left behind")
        return kept
    }

    @Test func intoAFreshAppOfTheSamePhone() async throws {
        let old = try await filled(), file = try await made(old)
        let fresh = try await MessageStore.inMemory()
        try await fresh.setValue(Data("phone A".utf8), Backup.identityKey)
        let backup = backup(fresh)
        var fetched = 0
        backup.onRestored = { fetched += 1 }
        await backup.open(file, passphrase: Self.secret)
        #expect(backup.found == .init(created: try #require(backup.found?.created), messages: 6, calls: 2, isSamePhone: true))
        #expect(try await fresh.threads(limit: 10).isEmpty, "nothing before the yes")
        await backup.restore()
        #expect(backup.restored == BackupEnd(threads: 5, messages: 6, calls: 2) && fetched == 1 && backup.problem == nil)
        // What was on its way cannot be known any more; the rest is the same.
        let restored = try await content(fresh), expected = try await content(old)
        #expect(restored == expected.map { $0.replacingOccurrences(of: "on its way|1700000004.0|true|sending", with: "on its way|1700000004.0|true|failed") }.sorted())
        let unread = try await fresh.unreadCount(), missed = try await fresh.newMissedCount()
        #expect(unread == 0 && missed == 0, "nothing is news")
        #expect(try await fresh.interrupted().isEmpty, "and nothing is sent again")
        #expect(try await fresh.value(Backup.syncedKey) == Data("1700000006000".utf8), "what came since is fetched")
        // The phone's own history and pushes are the same messages.
        _ = try await fresh.addHistory([phoneSMS(1, "سلام", from: "+989121110001", at: 1_700_000_001_000, thread: 3)])
        let place = try await fresh.findThread("+989121110003")
        let received = try await fresh.receive(phoneSMS(5, "new", from: "+989121110003", at: 1_700_000_006_000, thread: 6), reading: nil)
        #expect(received == .known(threadID: place))
        // Twice is once.
        await backup.open(file, passphrase: Self.secret)
        await backup.restore()
        #expect(backup.restored == BackupEnd(threads: 5, messages: 0, calls: 0))
        #expect(try await content(fresh).count == 8)
    }

    @Test func intoTheAppOfAnotherPhone() async throws {
        let file = try await made(try await filled())
        let fresh = try await MessageStore.inMemory()
        try await fresh.setValue(Data("phone B".utf8), Backup.identityKey)
        let backup = backup(fresh)
        await backup.open(file, passphrase: Self.secret)
        #expect(backup.found?.isSamePhone == false)
        await backup.restore()
        #expect(backup.restored == BackupEnd(threads: 5, messages: 6, calls: 2))
        // Its numbers mean nothing here: the new phone's number 1 is another message.
        _ = try await fresh.addHistory([phoneSMS(1, "different", from: "+989121119999", at: 1_700_000_001_000, thread: 3)])
        #expect(try await content(fresh).filter { !$0.hasPrefix("call") }.count == 7)
        for thread in try await fresh.threads(limit: 10) where thread.address.hasPrefix("+98912111000") {
            #expect(try await fresh.historyPosition(thread.id) == nil, "no conversation of the old phone is asked for")
        }
        // Moved to the new phone by Android itself, under new numbers: not twice.
        _ = try await fresh.addHistory([phoneSMS(77, "سلام", from: "+989121110001", at: 1_700_000_001_000, thread: 30), phoneSMS(78, "Hi", from: "+989121110001", at: 1_700_000_002_000, thread: 30, isOutgoing: true, status: .sent)])
        #expect(try await content(fresh).filter { !$0.hasPrefix("call") }.count == 7)
        #expect(try await fresh.value(Backup.syncedKey) == nil)
        let pictures = try await content(fresh).filter { $0.contains("|all|") }
        #expect(pictures.count == 1 && pictures[0].hasSuffix("|0"), "its pictures are on the other phone")
        await backup.open(file, passphrase: Self.secret)
        await backup.restore()
        #expect(backup.restored?.messages == 0 && backup.restored?.calls == 0)
    }

    @Test func problemsAreSaid() async throws {
        let store = try await filled(), file = try await made(store), backup = backup(store)
        await backup.open(file, passphrase: "wrong")
        #expect(backup.problem == .cannotOpen && backup.found == nil)
        await backup.restore()
        #expect(backup.restored == nil)
        let other = url()
        try Data("hello".utf8).write(to: other)
        await backup.open(other, passphrase: Self.secret)
        #expect(backup.problem == .notOurs)
        let encoder = BackupJSON.encoder()
        func line(_ line: BackupLine) throws -> Data { try encoder.encode(line) }
        let head = BackupLine(head: BackupHead(created: .now)), end = BackupLine(end: BackupEnd())
        for lines in [[], [try line(head)], [try line(end)], [try line(head), try line(BackupLine(end: BackupEnd(threads: 1)))], [try line(head), try line(end), try line(end)], [Data("{".utf8)]] {
            await backup.open(try write(lines), passphrase: Self.secret)
            #expect(backup.problem == .damaged)
        }
        await backup.open(try write([try line(head), Data(#"{"later":{"x":1}}"#.utf8), try line(end)]), passphrase: Self.secret)
        #expect(backup.problem == nil && backup.found?.messages == 0, "what a later version adds is left out")
        await backup.open(try write([try line(BackupLine(head: BackupHead(version: 2, created: .now))), try line(end)]), passphrase: Self.secret)
        #expect(backup.problem == .tooNew)
    }

    @Test func manyMessages() async throws {
        let store = try await MessageStore.inMemory()
        _ = try await store.addHistory((1...1700).map { phoneSMS($0, "text \($0)", from: "+98912\(1_000_000 + $0 % 7)", at: 1_700_000_000_000 + $0 * 1000, thread: 1 + $0 % 7) })
        let file = try await made(store), fresh = try await MessageStore.inMemory(), backup = backup(fresh)
        await backup.open(file, passphrase: Self.secret)
        await backup.restore()
        #expect(backup.restored == BackupEnd(threads: 7, messages: 1700, calls: 0))
        let restored = try await content(fresh), expected = try await content(store)
        #expect(restored == expected)
    }

    // MARK: One conversation

    @Test func asTextAndPDF() async throws {
        let world = World()
        world.controller.launch()
        let store = await world.store()
        let base = 1_700_000_000_000
        _ = try await store.addHistory((1...1200).map { phoneSMS($0, $0 % 2 == 0 ? "پیام \($0)" : "Text \($0)", at: base + $0 * 3_600_000, isOutgoing: $0 % 3 == 0, status: .sent) })
        let model = world.model()
        world.link.set(.searching)
        await eventually("listed") { !model.threads.isEmpty }
        let export = try await model.export(model.threads[0])
        #expect(export.lines.count == 1200 && export.lines.first?.text == "Text 1" && export.lines.last?.text == "پیام 1200", "all, oldest first")
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .gmt
        let text = export.text(calendar: calendar)
        #expect(text.components(separatedBy: "\n").count { $0.contains("Text ") || $0.contains("پیام ") } == 1200)
        #expect(text.contains(String(localized: "Me") + ": پیام 6"))
        let pdf = export.pdf()
        #expect(pdf.prefix(5) == Data("%PDF-".utf8))
        let document = try #require(CGPDFDocument(CGDataProvider(data: pdf as CFData)!))
        #expect(document.numberOfPages > 20)
        #expect(ConversationExport(title: "\u{2066}+98 912/1\u{2069}", lines: []).fileName == "+98 9121")
        #expect(ConversationExport(title: "", lines: []).pdf().prefix(5) == Data("%PDF-".utf8))
    }
}
