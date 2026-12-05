import SwiftUI

/// The small square with a symbol in front of a settings row.
struct IconTile: View {
    let systemImage: String
    @ScaledMetric(relativeTo: .body) private var scaled: CGFloat = 29

    var body: some View {
        let size = min(scaled, 46)
        Image(systemName: systemImage)
            .font(.system(size: size * 0.54, weight: .medium))
            .foregroundStyle(.white)
            .frame(width: size, height: size)
            .background(Color("IconTile"), in: RoundedRectangle(cornerRadius: size * 0.24, style: .continuous))
            .accessibilityHidden(true)
    }
}

/// A settings row: the square and its title.
struct SettingsLabel: View {
    let systemImage: String
    let title: LocalizedStringKey

    var body: some View {
        Label { Text(title).foregroundStyle(Palette.textPrimary) } icon: { IconTile(systemImage: systemImage) }
    }
}
