import Intents
import SwiftUI

/// The Phone app's Recents hand a call back to this app with INStartCallIntent.
enum StartCall {
    static let activityType = "INStartCallIntent"

    /// Read and used on the main thread; nothing is called back later.
    static func number(in activity: NSUserActivity) -> String? {
        guard let intent = activity.interaction?.intent as? INStartCallIntent else { return nil }
        return number(in: intent)
    }

    static func number(in intent: INStartCallIntent) -> String? {
        guard let handle = intent.contacts?.first?.personHandle, let value = handle.value, !AddressMatcher.digits(value).isEmpty else { return nil }
        return value
    }
}

extension CallCenter.Problem {
    var message: LocalizedStringKey {
        switch self {
        case .emergency: "Emergency calls can’t go through this app. Dial the number in the Phone app of either phone."
        case .serviceCode: "Codes with * or # can’t go through this app. Dial them on the Android phone."
        case .busy: "Another call is in the way."
        case .invalidNumber: "This number can’t be called."
        case .notConnected: "Your Android phone isn’t connected, so the call wasn’t placed."
        case .notAllowed: "The Android phone needs a permission for this. Open the app there."
        case .refused: "The Android phone didn’t accept this call."
        case .notConfirmed: "The Android phone didn’t confirm the call. Check it there before calling again."
        case .system: "iOS didn’t allow this call now."
        case .answerFailed: "The call couldn’t be answered from this iPhone. Check the Android phone."
        case .holdNotAvailable: "Holding a call needs full call control. Allow it in the app on the Android phone, under Check-up."
        case .holdFailed: "The Android phone didn’t do that. The calls stay as they are."
        case .moveFailed: "The call stayed where it is. Use the Android phone."
        case .otherDevice: "Your other device has this call now."
        case .controlFailed: "The Android phone didn’t do that. Use the Android phone."
        }
    }
}
