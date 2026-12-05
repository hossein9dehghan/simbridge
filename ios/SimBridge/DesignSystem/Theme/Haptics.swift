import UIKit

/// Haptic vocabulary (U-05). Use it for moments that matter, not for every tap:
/// sending a message, answering or placing a call, pairing, errors.
@MainActor
enum Haptics {
    enum Event {
        /// Keypad keys and segmented choices.
        case selection
        /// A light tap that confirms a small action (pin, copy).
        case tap
        /// Message handed to the Android phone.
        case send
        /// Call placed or answered.
        case call
        /// Pairing finished, connection restored.
        case success
        /// Something needs attention but nothing failed.
        case warning
        /// An action failed (message not sent).
        case error
    }

    static func play(_ event: Event) {
        switch event {
        case .selection:
            UISelectionFeedbackGenerator().selectionChanged()
        case .tap:
            UIImpactFeedbackGenerator(style: .light).impactOccurred()
        case .send:
            UIImpactFeedbackGenerator(style: .medium).impactOccurred(intensity: 0.8)
        case .call:
            UIImpactFeedbackGenerator(style: .rigid).impactOccurred()
        case .success:
            UINotificationFeedbackGenerator().notificationOccurred(.success)
        case .warning:
            UINotificationFeedbackGenerator().notificationOccurred(.warning)
        case .error:
            UINotificationFeedbackGenerator().notificationOccurred(.error)
        }
    }
}
