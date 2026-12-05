import SwiftUI

/// The main call to action of a screen. One per screen.
struct PrimaryButton: View {
    let title: LocalizedStringKey
    var systemImage: String?
    var isLoading = false
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            ButtonLabel(title: title, systemImage: systemImage, isLoading: isLoading)
                .foregroundStyle(Palette.onBrand)
        }
        .buttonStyle(.glassProminent)
        .buttonBorderShape(.capsule)
        .controlSize(.large)
        .tint(Palette.brandFill)
        .disabled(isLoading)
    }
}

/// A quieter companion to `PrimaryButton`.
struct SecondaryButton: View {
    let title: LocalizedStringKey
    var systemImage: String?
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            ButtonLabel(title: title, systemImage: systemImage, isLoading: false)
                .foregroundStyle(Palette.textPrimary)
        }
        .buttonStyle(.glass)
        .buttonBorderShape(.capsule)
        .controlSize(.large)
    }
}

private struct ButtonLabel: View {
    let title: LocalizedStringKey
    let systemImage: String?
    let isLoading: Bool

    var body: some View {
        HStack(spacing: Spacing.s) {
            if isLoading {
                ProgressView().tint(Palette.onBrand)
            } else if let systemImage {
                Image(systemName: systemImage).imageScale(.medium)
            }
            Text(title)
        }
        .font(.headline)
        .lineLimit(2)
        .multilineTextAlignment(.center)
        .frame(maxWidth: .infinity, minHeight: 26)
        .contentShape(Capsule())
        .dynamicTypeSize(...DynamicTypeSize.accessibility2)
    }
}

/// A round button over its caption, as on a contact card.
struct CircleActionButton: View {
    let title: LocalizedStringKey
    let systemImage: String
    let action: () -> Void

    var body: some View {
        Button(action: action) {
            VStack(spacing: Spacing.xs + 2) {
                Image(systemName: systemImage)
                    .font(.system(size: 20, weight: .medium))
                    .contentTransition(.symbolEffect(.replace))
                    .frame(width: 52, height: 52)
                    .glassSurface(in: Circle(), interactive: true)
                Text(title)
                    .font(.caption)
                    .lineLimit(1)
                    .minimumScaleFactor(0.7)
            }
            .foregroundStyle(Palette.textPrimary)
            .frame(minWidth: 72)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .dynamicTypeSize(...DynamicTypeSize.accessibility1)
    }
}

/// Gentle press feedback for custom tappable content.
struct PressScaleStyle: ButtonStyle {
    var scale: CGFloat = 0.96

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed ? scale : 1)
            .opacity(configuration.isPressed ? 0.6 : 1)
            .motion(Motion.snappy, value: configuration.isPressed)
            .hoverEffect()
    }
}
