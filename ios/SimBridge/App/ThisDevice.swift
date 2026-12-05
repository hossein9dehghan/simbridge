import UIKit

/// An iPad has no earpiece, and other words and symbols for itself. Layouts go by the size of the window, never by this.
enum ThisDevice {
    static let isPad = UIDevice.current.userInterfaceIdiom == .pad
    static let hasEarpiece = !isPad
    static let symbol = isPad ? "ipad" : "iphone"
}
