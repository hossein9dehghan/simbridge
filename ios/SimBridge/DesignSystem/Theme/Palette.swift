import SwiftUI

/// Color tokens. The brand is black and white ("Ink & Paper"): ink is the accent in light
/// mode, paper in dark mode. Hue appears only where it means something (call, success,
/// warning, danger). Values live in `Assets.xcassets/Colors`, each with light, dark and
/// Increase Contrast variants. Documented in docs/design/README.md.
enum Palette {
    // Brand
    static let accent = Color("AccentColor")
    static let brandFill = Color("BrandFill")
    static let brandFillEnd = Color("BrandFillEnd")
    static let brandSoft = Color("BrandSoft")
    static let onBrand = Color("OnBrand")

    // Canvas and surfaces
    static let background = Color("Background")
    static let groupedBackground = Color("GroupedBackground")
    static let surface = Color("Surface")
    static let surfaceMuted = Color("SurfaceMuted")
    static let stroke = Color("Stroke")

    // Text
    static let textPrimary = Color("TextPrimary")
    static let textSecondary = Color("TextSecondary")
    static let textTertiary = Color("TextTertiary")

    // Semantic: the only hues in the app
    static let success = Color("Success")
    static let warning = Color("Warning")
    static let danger = Color("Danger")
    /// Fills that carry a white glyph.
    static let callGreen = Color("CallGreen")
    static let dangerFill = Color("DangerFill")

    static let keypadKey = Color("KeypadKey")
    /// Behind the chosen row of the sidebar, whose words the system makes white.
    static let sidebarChoice = Color("SidebarChoice")
    static let bubbleIncoming = Color("BubbleIncoming")

    /// Ink with a faint top light. Primary buttons, outgoing bubbles and the brand mark.
    static var brandGradient: LinearGradient {
        LinearGradient(colors: [brandFillEnd, brandFill], startPoint: .top, endPoint: .bottom)
    }
}

extension Color {
    /// Only for fixed illustration colors that do not change with appearance.
    init(hex: UInt32, opacity: Double = 1) {
        self.init(
            .sRGB,
            red: Double((hex >> 16) & 0xFF) / 255,
            green: Double((hex >> 8) & 0xFF) / 255,
            blue: Double(hex & 0xFF) / 255,
            opacity: opacity
        )
    }
}
