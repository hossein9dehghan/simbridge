import Foundation
import UserNotifications

nonisolated enum NotificationAccess: Sendable, Equatable {
    case notAsked, allowed, denied
}

/// The system's notifications. `SystemNotifier` is the real one; tests use a fake.
nonisolated protocol Notifier: Sendable {
    func access() async -> NotificationAccess
    func requestAccess() async -> NotificationAccess
    func post(_ content: NotificationContent) async
    /// Later, also when the app does not run then.
    func schedule(_ content: NotificationContent, after delay: TimeInterval) async
    /// Whether it waits or is shown.
    func unschedule(_ identifier: String) async
    /// Removes what is shown for a conversation.
    func clear(thread: String) async
    func clear(identifier: String) async
    func clearAll() async
    func setBadge(_ count: Int) async
    /// The buttons of a ringing call's notification.
    func offer(rejectTexts: [String])
}

nonisolated enum NotificationAction {
    static let reply = "reply"
    static let markRead = "read"
    static let copyCode = "copyCode"
    static let callBack = "callBack"
    static let message = "message"
    static let accept = "accept"
    static let decline = "decline"
    static let answer = "answer"
    /// With the place in the list of texts behind it.
    static let reject = "reject-"
    static let rejectTyped = "rejectTyped"
}

nonisolated final class SystemNotifier: Notifier {
    private var center: UNUserNotificationCenter { .current() }

    /// - Parameter rejectTexts: What can be sent to a caller; they are the buttons of a ringing call's notification.
    func registerCategories(rejectTexts: [String] = RejectTexts.load(.standard)) {
        let reply = UNTextInputNotificationAction(
            identifier: NotificationAction.reply, title: String(localized: "Reply"),
            // Answering sends a text from the owner's number: not without Face ID or the passcode.
            options: [.authenticationRequired],
            textInputButtonTitle: String(localized: "Send"), textInputPlaceholder: String(localized: "Text message")
        )
        let read = UNNotificationAction(identifier: NotificationAction.markRead, title: String(localized: "Mark as Read"), options: [.authenticationRequired])
        // The code is looked up by the message's id: it is in no notification data. An unlocked iPhone, because the pasteboard is everybody's.
        let copy = UNNotificationAction(identifier: NotificationAction.copyCode, title: String(localized: "Copy Code"), options: [.authenticationRequired])
        // Both open the app: a call needs its screen and its microphone.
        let callBack = UNNotificationAction(identifier: NotificationAction.callBack, title: String(localized: "Call Back"), options: [.foreground])
        let message = UNNotificationAction(identifier: NotificationAction.message, title: String(localized: "Message"), options: [.foreground])
        let accept = UNNotificationAction(identifier: NotificationAction.accept, title: String(localized: "Accept"), options: [.authenticationRequired])
        let decline = UNNotificationAction(identifier: NotificationAction.decline, title: String(localized: "Decline"), options: [.authenticationRequired])
        // As on CallKit's screen: no passcode to answer. The microphone needs the app on the screen.
        let answer = UNNotificationAction(identifier: NotificationAction.answer, title: String(localized: "Answer"), options: [.foreground])
        let rejectCall = UNNotificationAction(identifier: NotificationAction.decline, title: String(localized: "Decline"), options: [.destructive])
        // They send a text from the owner's number: not without Face ID or the passcode.
        let rejects = rejectTexts.prefix(3).enumerated().map { index, text in
            UNNotificationAction(identifier: NotificationAction.reject + String(index), title: text, options: [.authenticationRequired, .destructive])
        } + [UNTextInputNotificationAction(
            identifier: NotificationAction.rejectTyped, title: String(localized: "Write…"), options: [.authenticationRequired],
            textInputButtonTitle: String(localized: "Send"), textInputPlaceholder: String(localized: "Text message")
        )]
        // Shown instead of the text while iOS hides previews; the sender stays hidden too.
        let placeholder = String(localized: "New message")
        func category(_ category: NotificationContent.Category, _ actions: [UNNotificationAction]) -> UNNotificationCategory {
            UNNotificationCategory(
                identifier: category.rawValue, actions: actions, intentIdentifiers: [],
                hiddenPreviewsBodyPlaceholder: category == .device || category == .file || category == .ringing || category == .call ? "" : category == .mirrored ? String(localized: "Notification on the Android phone") : category == .missedCall || category == .missedCalls ? String(localized: "Missed call") : placeholder, options: []
            )
        }
        center.setNotificationCategories([
            category(.message, [reply, read]), category(.announcement, [read]),
            category(.messageCode, [copy, reply, read]), category(.announcementCode, [copy, read]), category(.device, []),
            category(.missedCall, [callBack, message]), category(.missedCalls, []),
            category(.file, [accept, decline]), category(.ringing, rejects), category(.mirrored, []), category(.call, [answer, rejectCall]),
        ])
    }

    func access() async -> NotificationAccess {
        switch await center.notificationSettings().authorizationStatus {
        case .notDetermined: .notAsked
        case .denied: .denied
        default: .allowed
        }
    }

    func requestAccess() async -> NotificationAccess {
        _ = try? await center.requestAuthorization(options: [.alert, .sound, .badge])
        return await access()
    }

    func post(_ content: NotificationContent) async { await add(content, nil) }

    func schedule(_ content: NotificationContent, after delay: TimeInterval) async {
        await add(content, UNTimeIntervalNotificationTrigger(timeInterval: max(delay, 1), repeats: false))
    }

    func unschedule(_ identifier: String) async {
        center.removePendingNotificationRequests(withIdentifiers: [identifier])
        center.removeDeliveredNotifications(withIdentifiers: [identifier])
    }

    private func add(_ content: NotificationContent, _ trigger: UNNotificationTrigger?) async {
        let system = UNMutableNotificationContent()
        system.title = content.title
        system.body = content.body
        system.sound = content.isSilent ? nil : content.category == .call ? .defaultRingtone : .default
        system.threadIdentifier = content.thread
        system.categoryIdentifier = content.category.rawValue
        if content.isPassive { system.interruptionLevel = .passive }
        // A code is worth nothing in an hour. Without the entitlement iOS treats it as any other.
        if !content.isPassive, content.category == .messageCode || content.category == .announcementCode || content.category == .call { system.interruptionLevel = .timeSensitive }
        try? await center.add(UNNotificationRequest(identifier: content.identifier, content: system, trigger: trigger))
    }

    func clear(thread: String) async {
        let shown = await center.deliveredNotifications()
            .filter { $0.request.content.threadIdentifier == thread }
            .map(\.request.identifier)
        if !shown.isEmpty { center.removeDeliveredNotifications(withIdentifiers: shown) }
    }

    func clear(identifier: String) async { center.removeDeliveredNotifications(withIdentifiers: [identifier]) }

    func clearAll() async {
        center.removeAllDeliveredNotifications()
        center.removeAllPendingNotificationRequests()
        await setBadge(0)
    }

    func setBadge(_ count: Int) async { try? await center.setBadgeCount(count) }
    func offer(rejectTexts: [String]) { registerCategories(rejectTexts: rejectTexts) }
}

/// A tap, a reply or "Mark as Read", taken from the system's type.
nonisolated enum NotificationResponse: Sendable, Equatable {
    case open(UUID)
    case reply(UUID, String)
    case markRead(UUID)
    /// The message's id here; its text is in no notification data.
    case copyCode(UUID)
    case openCalls
    /// The missed call's id here; its number is in no notification.
    case callBack(UUID)
    case messageCaller(UUID)
    /// A call that rings here without CallKit, by its id here.
    case answer(UUID)
    case decline(UUID)
    case openFiles
    case openMirror
    /// The ringing call's id here, and the place of the text in the user's list.
    case rejectCall(UUID, Int)
    case rejectCallTyped(UUID, String)
    /// By the transfer's id; nothing else is in the notification.
    case acceptFile(String)
    case declineFile(String)

    init?(action: String, thread: String, identifier: String, text: String?) {
        if thread == NotificationBuilder.callsThread {
            let call = identifier.hasPrefix("missed-") ? UUID(uuidString: String(identifier.dropFirst("missed-".count))) : nil
            switch (action, call) {
            case (NotificationAction.callBack, let call?): self = .callBack(call)
            case (NotificationAction.message, let call?): self = .messageCaller(call)
            case (UNNotificationDefaultActionIdentifier, _): self = .openCalls
            default: return nil
            }
            return
        }
        if thread == NotificationBuilder.inAppThread {
            guard identifier.hasPrefix("call-"), let call = UUID(uuidString: String(identifier.dropFirst("call-".count))) else { return nil }
            switch action {
            case NotificationAction.answer: self = .answer(call)
            case NotificationAction.decline: self = .decline(call)
            // The app opens, and shows it.
            default: return nil
            }
            return
        }
        if thread == NotificationBuilder.ringingThread {
            guard identifier.hasPrefix("ringing-"), let call = UUID(uuidString: String(identifier.dropFirst("ringing-".count))) else { return nil }
            if action == NotificationAction.rejectTyped {
                guard let text = text?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else { return nil }
                self = .rejectCallTyped(call, text)
            } else if action.hasPrefix(NotificationAction.reject), let index = Int(action.dropFirst(NotificationAction.reject.count)), index >= 0 {
                self = .rejectCall(call, index)
            } else {
                return nil
            }
            return
        }
        if thread.hasPrefix(NotificationBuilder.mirrorThread) {
            guard action == UNNotificationDefaultActionIdentifier else { return nil }
            self = .openMirror
            return
        }
        if thread == NotificationBuilder.filesThread {
            let file = identifier.hasPrefix("file-") ? String(identifier.dropFirst("file-".count)) : nil
            switch (action, file) {
            case (NotificationAction.accept, let file?): self = .acceptFile(file)
            case (NotificationAction.decline, let file?): self = .declineFile(file)
            case (UNNotificationDefaultActionIdentifier, _): self = .openFiles
            default: return nil
            }
            return
        }
        guard let id = UUID(uuidString: thread) else { return nil }
        switch action {
        case UNNotificationDefaultActionIdentifier: self = .open(id)
        case NotificationAction.markRead: self = .markRead(id)
        case NotificationAction.copyCode:
            guard identifier.hasPrefix("sms-"), let message = UUID(uuidString: String(identifier.dropFirst("sms-".count))) else { return nil }
            self = .copyCode(message)
        case NotificationAction.reply:
            guard let text = text?.trimmingCharacters(in: .whitespacesAndNewlines), !text.isEmpty else { return nil }
            self = .reply(id, text)
        default: return nil
        }
    }
}
