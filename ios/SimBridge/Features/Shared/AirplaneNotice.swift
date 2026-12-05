import SwiftUI

/// At the top of the lists while the Android phone is in airplane mode: why nothing comes, and the way out.
struct AirplaneNotice: View {
    @Environment(AppModel.self) private var model
    @Environment(\.dynamicTypeSize) private var typeSize

    private var controls: PhoneControls { model.controls }

    static func isShown(_ model: AppModel) -> Bool { model.connection.isUsable && model.controls.items[.airplaneMode]?.value == 1 }

    var body: some View {
        let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: Spacing.s)) : AnyLayout(HStackLayout(spacing: Spacing.m))
        layout {
            Label { Text("Airplane mode is on at the Android phone: no calls or messages") } icon: { Image(systemName: "airplane") }
                .font(.footnote)
                .foregroundStyle(Palette.textSecondary)
                .frame(maxWidth: .infinity, alignment: .leading)
            if controls.isBusy(.airplaneMode) {
                ProgressView()
            } else if controls.obstacle(.airplaneMode) == nil {
                Button("Turn Off") {
                    Haptics.play(.tap)
                    Task { await controls.set(.airplaneMode, 0) }
                }
                .font(.footnote.weight(.semibold))
                .buttonStyle(.bordered)
                .buttonBorderShape(.capsule)
                .tint(Palette.textPrimary)
                .fixedSize()
                .accessibilityIdentifier("airplaneOff")
            }
        }
        .frame(minHeight: Size.minTouch)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("airplaneNotice")
    }
}

extension View {
    /// As the first row of a list.
    func noticeRow() -> some View {
        listRowSeparator(.hidden)
            .listRowInsets(EdgeInsets(top: Spacing.xs, leading: Spacing.screen, bottom: Spacing.xs, trailing: Spacing.screen))
    }
}
