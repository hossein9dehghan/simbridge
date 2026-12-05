import CoreData
import Foundation
import SQLite3
import SwiftData
import Testing
@testable import SimBridge

/// A store file that was made with the code of 356af57 (before MMS and groups; `make-store.swift.txt` with the models of that commit).
@MainActor
@Suite(.timeLimit(.minutes(2)))
struct MigrationTests {
    private final class Token {}

    private static let tables = ["ZSTOREDTHREAD", "ZSTOREDMESSAGE", "ZSTOREDVALUE", "ZSTOREDCALL", "ZSTOREDCONTACT", "ZSTOREDPHOTO"]

    /// A copy where the app would have it.
    private func oldStore() throws -> StoreLocation {
        let location = StoreLocation(directory: URL.temporaryDirectory.appending(path: UUID().uuidString, directoryHint: .isDirectory))
        try location.prepare()
        let fixture = try #require(Bundle(for: Token.self).url(forResource: "store-356af57", withExtension: "store"))
        try FileManager.default.copyItem(at: fixture, to: location.storeURL)
        return location
    }

    /// Every row as the database has it: column by column, whatever the new code would make of it.
    private func rows(_ url: URL, _ table: String) throws -> [[String: String]] {
        var database: OpaquePointer?
        #expect(sqlite3_open_v2(url.path, &database, SQLITE_OPEN_READWRITE, nil) == SQLITE_OK)
        defer { sqlite3_close(database) }
        var statement: OpaquePointer?
        #expect(sqlite3_prepare_v2(database, "select * from \(table) order by Z_PK", -1, &statement, nil) == SQLITE_OK)
        defer { sqlite3_finalize(statement) }
        var result: [[String: String]] = []
        while sqlite3_step(statement) == SQLITE_ROW {
            var row: [String: String] = [:]
            for column in 0..<sqlite3_column_count(statement) {
                let name = String(cString: sqlite3_column_name(statement, column))
                // Numbers of entities are the store's own business.
                if name == "Z_ENT" { continue }
                let bytes = sqlite3_column_blob(statement, column).map { Data(bytes: $0, count: Int(sqlite3_column_bytes(statement, column))) } ?? Data()
                row[name] = bytes.base64EncodedString()
            }
            result.append(row)
        }
        return result
    }

    private func hashes(_ url: URL) throws -> [String: Data] {
        let metadata = try NSPersistentStoreCoordinator.metadataForPersistentStore(type: .sqlite, at: url)
        return metadata[NSStoreModelVersionHashesKey] as? [String: Data] ?? [:]
    }

    @Test func nothingOfAnOldStoreIsLost() async throws {
        let location = try oldStore()
        let before = try Self.tables.map { try rows(location.storeURL, $0) }
        let oldHashes = try hashes(location.storeURL)
        #expect(before.map(\.count) == [3, 15, 2, 4, 1, 1] && oldHashes.count == 6)
        do {
            let store = try await MessageStore.open { try location.makeContainer() }
            #expect(try await store.threads(limit: 10).count == 3)
        }
        // Opened by the new code: every old row in every column.
        #expect(try Self.tables.map { try rows(location.storeURL, $0) } == before)
        let newHashes = try hashes(location.storeURL)
        #expect(newHashes.count == 9)
        for (entity, hash) in oldHashes { #expect(newHashes[entity] == hash, "\(entity) did not change") }
        // And once more, as at the next launch.
        let store = try await MessageStore.open { try location.makeContainer() }
        #expect(try await store.threads(limit: 10).count == 3)
        #expect(try Self.tables.map { try rows(location.storeURL, $0) } == before)
    }

    @Test func theNewCodeReadsAndGoesOn() async throws {
        let location = try oldStore()
        let store = try await MessageStore.open { try location.makeContainer() }
        let threads = try await store.threads(limit: 10)
        #expect(threads.map(\.address) == ["+15550100", "SampleBank", "+15550101"] && threads[0].isPinned && threads.allSatisfy { $0.members.isEmpty && $0.lastKind == nil })
        for thread in threads { #expect(try await store.texts(thread.id).count == 5) }
        let first = try await store.all(threads[0].id)
        #expect(first.map(\.text) == (0..<5).map { "Text 0.\($0)" } && first[3].status == .failed && first.allSatisfy { $0.mms == nil })
        #expect(try await store.calls(limit: 10).count == 3)
        #expect(try await store.newMissedCount() == 1)
        #expect(try await store.contacts().map(\.name) == ["Anna Sample"])
        #expect(try await store.photo("a") == Data([0xFF, 0xD8, 9]))
        #expect(try await store.value("identity") == Data([1, 2, 3]))
        // A message that was here already, and an MMS in the same conversation.
        _ = try await store.addHistory([PhoneSMS(id: 1, threadID: 10, address: "+15550100", text: "Text 0.0", dateMs: 1_790_000_000_000, isOutgoing: false, status: .delivered, subscriptionID: 2)])
        let mms = PhoneMMS(id: 1, threadID: 10, dateMs: 1_790_000_100_000, isOutgoing: false, sender: "+15550100", text: "", parts: [MMSPart(id: 1, type: "image/jpeg", size: 1, name: "", hasThumbnail: true)])
        _ = try await store.addMMS([mms], isNews: true, reading: nil)
        let group = PhoneMMS(id: 2, threadID: 50, dateMs: 1_790_000_200_000, isOutgoing: false, sender: "+15550100", recipients: ["+15550101"], isGroup: true, text: "All")
        _ = try await store.addMMS([group], isNews: true, reading: nil)
        let again = try await MessageStore.open { try location.makeContainer() }
        #expect(try await again.all(threads[0].id).count == 6)
        #expect(try await again.threads(limit: 10).count == 4)
        #expect(try await again.all(threads[0].id).last?.mms?.attachments.count == 1)
    }
}
