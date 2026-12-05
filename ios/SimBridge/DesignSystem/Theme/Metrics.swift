import SwiftUI

/// 4-point spacing scale.
nonisolated enum Spacing {
    static let xxs: CGFloat = 2
    static let xs: CGFloat = 4
    static let s: CGFloat = 8
    static let m: CGFloat = 12
    static let l: CGFloat = 16
    static let xl: CGFloat = 20
    static let xxl: CGFloat = 24
    static let xxxl: CGFloat = 32
    static let huge: CGFloat = 48

    /// Side margin for screen content.
    static let screen: CGFloat = 16
}

/// Corner radii. Always used with `.continuous` corners.
nonisolated enum Radius {
    static let s: CGFloat = 8
    static let m: CGFloat = 12
    static let l: CGFloat = 16
    static let xl: CGFloat = 22
    static let xxl: CGFloat = 28
    static let bubble: CGFloat = 18
}

/// Fixed sizes that should not change with Dynamic Type.
nonisolated enum Size {
    /// Minimum hit target (U-12).
    static let minTouch: CGFloat = 44
    static let avatarRow: CGFloat = 46
    static let avatarSmall: CGFloat = 40
}

extension RoundedRectangle {
    static func card(_ radius: CGFloat = 22) -> RoundedRectangle {
        RoundedRectangle(cornerRadius: radius, style: .continuous)
    }
}
