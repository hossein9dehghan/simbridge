import Foundation
import Testing
import UserNotifications
@testable import SimBridge

@Suite(.timeLimit(.minutes(2)))
struct NotificationTests {
    /// UIKit aborts the app when a notification callback finishes on another thread.
    @Test(arguments: [false, true]) func callbacksFinishOnTheMainThread(afterWorkElsewhere: Bool) async {
        let onMain = await withCheckedContinuation { continuation in
            Task.detached {
                MainCompletion.run({ if afterWorkElsewhere { await Task.detached { usleep(1000) }.value } }, then: { continuation.resume(returning: Thread.isMainThread) })
            }
        }
        #expect(onMain)
    }

    private let notice = IncomingNotice(messageID: UUID(), threadID: UUID(), address: "+15550100", text: "The code is 482913")

    @Test func withPreviews() throws {
        let content = try #require(NotificationBuilder.incoming(notice, name: nil, settings: .init()))
        #expect(content.title.contains("+15550100") && content.body == notice.text)
        #expect(content.thread == notice.threadID.uuidString && content.category == .messageCode)
        #expect(content.identifier == "sms-\(notice.messageID.uuidString)")
        #expect(NotificationBuilder.incoming(notice, name: "Maya", settings: .init())?.title == "Maya")
    }

    @Test func withoutPreviewsNeitherSenderNorText() throws {
        let content = try #require(NotificationBuilder.incoming(notice, name: "Maya", settings: .init(showsPreviews: false)))
        for text in [content.title, content.body, content.thread, content.identifier] {
            #expect(!text.contains("Maya") && !text.contains("5550100") && !text.contains("482913"))
        }
        #expect(!content.body.isEmpty)
        let failure = NotificationBuilder.notSent(messageID: UUID(), threadID: UUID(), address: "+15550100", name: "Maya", isUnconfirmed: true, settings: .init(showsPreviews: false))
        #expect(!failure.body.contains("Maya") && !failure.body.contains("5550100"))
    }

    @Test func turnedOff() {
        #expect(NotificationBuilder.incoming(notice, name: nil, settings: .init(notifiesMessages: false)) == nil)
    }

    @Test func sendersThatCannotBeAnsweredHaveNoReplyAction() {
        var bank = notice
        bank.address = "MyBank"
        #expect(NotificationBuilder.incoming(bank, name: nil, settings: .init())?.category == .announcementCode)
        #expect(NotificationBuilder.incoming(bank, name: nil, settings: .init())?.title == "MyBank")
    }

    @Test func settingsAreOnUntilTurnedOff() throws {
        let defaults = try #require(UserDefaults(suiteName: UUID().uuidString))
        #expect(NotificationSettings(defaults) == NotificationSettings())
        defaults.set(false, forKey: NotificationSettings.previewsKey)
        #expect(NotificationSettings(defaults) == NotificationSettings(showsPreviews: false))
    }

    @Test func responses() {
        let thread = UUID()
        func response(_ action: String, _ text: String? = nil, thread id: String? = nil) -> NotificationResponse? {
            NotificationResponse(action: action, thread: id ?? thread.uuidString, identifier: "sms", text: text)
        }
        #expect(response(UNNotificationDefaultActionIdentifier) == .open(thread))
        #expect(response(NotificationAction.markRead) == .markRead(thread))
        #expect(response(NotificationAction.reply, " ok \n") == .reply(thread, "ok"))
        #expect(response(NotificationAction.reply, "  ") == nil)
        #expect(response(UNNotificationDismissActionIdentifier) == nil)
        #expect(response(UNNotificationDefaultActionIdentifier, thread: "device") == nil)
    }

    @Test func lowBattery() {
        #expect(NotificationBuilder.lowBattery(15).body.contains("15"))
    }
}
