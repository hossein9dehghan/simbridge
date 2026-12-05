import UIKit
import UniformTypeIdentifiers

/// For what should not stay: on this iPhone only, and gone after a while.
enum Pasteboard {
    static func copy(_ text: String, for seconds: TimeInterval) {
        UIPasteboard.general.setItems([[UTType.utf8PlainText.identifier: text]], options: [.localOnly: true, .expirationDate: Date.now.addingTimeInterval(seconds)])
    }
}
