import SwiftUI

/// Identifies which SIM a message or call used: its number in a small square. SIM 1 is solid, SIM 2 outlined.
struct SimBadge: View {
    let slot: SimSlot
    var tint: Color = Palette.textSecondary
    /// The color of the number on the solid square.
    var knockout: Color = Palette.background

    @ScaledMetric(relativeTo: .caption2) private var scaled: CGFloat = 15

    var body: some View {
        let side = min(scaled, 24)
        Text(slot.rawValue, format: .number)
            .font(.system(size: side * 0.72, weight: .semibold))
            .foregroundStyle(slot == .one ? knockout : tint)
            .frame(width: side, height: side)
            .background {
                let shape = RoundedRectangle(cornerRadius: side * 0.26, style: .continuous)
                if slot == .one { shape.fill(tint) } else { shape.strokeBorder(tint, lineWidth: max(1, side * 0.075)) }
            }
            .accessibilityElement()
            .accessibilityLabel(Text("SIM \(slot.rawValue)"))
    }
}
